package org.skaldpdf.optimize;

import org.skaldpdf.codec.RasterImages;
import org.skaldpdf.image.ImageData;
import org.skaldpdf.pdf.CanonicalRewriteConstraint;
import org.skaldpdf.pdf.EmbeddedImage;
import org.skaldpdf.pdf.PdfDocument;
import org.skaldpdf.pdf.PdfReader;
import org.skaldpdf.pdf.PdfWriter;
import org.skaldpdf.pdf.WriterProperties;

import java.io.ByteArrayOutputStream;
import java.util.ArrayDeque;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

/**
 * Recompresses image XObjects inside a received PDF. Generation-time helpers
 * ({@link RasterImages#scaleToFit}, {@code NativeImages.prepare}) stay on the
 * create path; this module is for files that already arrived as PDF.
 *
 * <p>Default output remains conventional JPEG/Flate. Provisional JPEG XL output
 * requires an explicit experimental policy and a matching encoder adapter.
 *
 * <p>The safe entry points return the original array when parsing, image
 * conversion, post-write verification, or configured savings gates reject a
 * candidate. They also preserve linearized, incrementally updated, signed and
 * malformed documents byte for byte. A declared conformance profile is not
 * protected unless {@link OptimizeOptions#preserveConformanceProfiles()} asks for it:
 * the claim is usually unverified, and the rewrite does not keep it valid.
 */
public final class PdfOptimizer {
    private static final int MAX_PENDING_IMAGES = 4;
    private static final int MINIMUM_EDGE = 32;

    private PdfOptimizer() {
    }

    public static byte[] recompress(byte[] pdf) {
        return recompress(pdf, OptimizeOptions.attachments());
    }

    /**
     * Recompresses with the JDK encoder and returns the original array unless a
     * verified candidate satisfies every configured size gate.
     */
    public static byte[] recompress(byte[] pdf, OptimizeOptions options) {
        return recompress(pdf, options, PdfOptimizer::recompressWithJdk);
    }

    /**
     * Rewrites with an application-supplied image encoder. The PDF parser,
     * graph preservation, size gates, and post-write equivalence proof remain
     * owned by Skald. Exceptions from an individual codec call keep that image
     * unchanged; a document-level failure returns the original array.
     */
    public static byte[] recompress(byte[] pdf, OptimizeOptions options, ImageRecompressor recompressor) {
        Objects.requireNonNull(pdf, "pdf");
        Objects.requireNonNull(options, "options");
        Objects.requireNonNull(recompressor, "recompressor");
        if (recompressor.encoding() == org.skaldpdf.image.ImageEncoding.EXPERIMENTAL_JPEG_XL
            && !options.experimentalJpegXl()) {
            throw new IllegalArgumentException("JPEG XL optimization requires experimentalJpegXl(true)");
        }
        var output = new ByteArrayOutputStream();
        try {
            var writer = new PdfWriter(output, new WriterProperties(options.streamCompression()));
            if (options.experimentalJpegXl()) writer = writer.withExperimentalJpegXl();
            var document = new PdfDocument(new PdfReader(pdf), writer);
            var constraints = document.canonicalRewriteConstraints();
            var extendedOutput = options.experimentalJpegXl() || switch (options.streamCompression()) {
                case BROTLI_FAST, BROTLI_BALANCED, BROTLI_MAXIMUM -> true;
                case NONE, FAST, BALANCED, MAXIMUM -> false;
            };
            if (!(constraints.isEmpty() || !options.preserveConformanceProfiles() && !extendedOutput
                && constraints.equals(Set.of(CanonicalRewriteConstraint.CONFORMANCE_PROFILE)))) {
                return pdf;
            }
            if (options.compressStreamsLosslessly()) {
                document.compressImportedStreamsLosslessly();
            }
            if (options.deduplicateImagesLosslessly()) {
                document.deduplicateImportedImagesLosslessly();
            }
            if (options.deduplicateFontProgramsLosslessly()) {
                document.deduplicateImportedFontProgramsLosslessly();
            }
            if (options.removeTrueTypeHinting()) {
                document.removeImportedTrueTypeHinting();
            }
            if (options.removeUnusedGlyphs()) {
                document.removeImportedUnusedGlyphs();
            }
            replaceImages(document, options, recompressor);
            // Close only when committing output: PdfDocument.close() runs the full canonical
            // write, reparse and graph digest, while PdfReader(byte[]) and in-memory PdfWriter
            // hold no OS resources when aborting early.
            document.close();
        } catch (RuntimeException | StackOverflowError unsupported) {
            // Resources nested thousands of Forms deep exhaust the stack; such a file is kept like any other.
            return pdf;
        }
        var candidate = output.toByteArray();
        return options.worthReplacingFile(pdf.length, candidate.length) ? candidate : pdf;
    }

    private static void replaceImages(PdfDocument document, OptimizeOptions options, ImageRecompressor recompressor) {
        var pending = new ArrayDeque<PendingImage>();
        try {
            for (var image : document.importedImages()) {
                var target = downsampled(image, options);
                if (!eligible(target.image(), options, target.options().maxEdge(), recompressor)) continue;
                CompletableFuture<Optional<ImageData>> result;
                try {
                    result = recompressor.recompressAsync(target.image(), target.options());
                } catch (RuntimeException unsupported) {
                    continue;
                }
                pending.addLast(new PendingImage(image, target, options, result));
                if (pending.size() == MAX_PENDING_IMAGES || pending.getFirst().result().isDone()) {
                    pending.removeFirst().apply(document, recompressor);
                }
            }
            while (!pending.isEmpty()) pending.removeFirst().apply(document, recompressor);
        } finally {
            while (!pending.isEmpty()) pending.removeFirst().result().cancel(true);
        }
    }

    private record PendingImage(EmbeddedImage original, Target target, OptimizeOptions policy,
                                CompletableFuture<Optional<ImageData>> result) {
        void apply(PdfDocument document, ImageRecompressor recompressor) {
            ImageData data;
            try {
                data = result.join().orElse(null);
            } catch (CancellationException cancelled) {
                return;
            } catch (CompletionException failure) {
                if (failure.getCause() instanceof Error error) throw error;
                return;
            }
            if (data == null) return;
            var image = target.image();
            if (data.encoding() != recompressor.encoding() || data.hasAlpha()
                || data.components() != 1 && data.components() != 3
                || image.requiresOriginalDimensions()
                    && (data.width() != image.width() || data.height() != image.height())
            ) {
                return;
            }
            if (data.jpeg()) data = OptimizedJpeg.mark(data, policy,
                image.jpeg() ? policy.jpegQuality() : policy.losslessQuality());
            if (!policy.worthReplacingImage(image.encodedLength(), data.sampleLength())) {
                return;
            }
            var resized = data.width() != image.width() || data.height() != image.height();
            if (image != original && resized) {
                var mask = image.decodeSoftMask().orElse(null);
                if (mask != null) {
                    document.replaceImportedImage(image, data, areaAverage(mask, data.width(), data.height()));
                }
            } else if (!resized || !original.requiresOriginalDimensions()) {
                document.replaceImportedImage(original, data);
            }
        }
    }

    private static boolean eligible(EmbeddedImage image, OptimizeOptions policy, int maxEdge,
                                    ImageRecompressor recompressor) {
        var pixels = (long) image.width() * image.height();
        if (image.jpegXl() || !image.safeToRecompress() || pixels <= 0 || pixels > policy.maximumImagePixels()
            || image.jpeg() && !policy.recompressJpeg()
            || !image.jpeg() && (!policy.convertLosslessRaster()
                || image.encodedLength() < policy.minimumLosslessBytes())) {
            return false;
        }
        return !image.jpeg() || recompressor.encoding() != org.skaldpdf.image.ImageEncoding.JPEG
            || !OptimizedJpeg.alreadySatisfies(image.encodedBytes(), policy, maxEdge,
                image.width(), image.height(), image.requiresOriginalDimensions());
    }

    /**
     * Lowers the longest edge of an image painted above the downsampling threshold so its
     * largest placement keeps the target resolution. A logo of 2400 px painted 3 cm wide is
     * about 2000 ppi; 300 ppi is print quality, so the extra pixels only cost bytes. An image
     * with its own soft mask is returned as a view whose mask is resampled with it.
     */
    private static Target downsampled(EmbeddedImage image, OptimizeOptions options) {
        var unchanged = new Target(image, options);
        if (options.downsampleAbovePixelsPerInch() == 0 || !image.safeToRecompress()) {
            return unchanged;
        }
        var placed = image.placedPixelsPerInch();
        if (placed.isEmpty() || placed.getAsDouble() <= options.downsampleAbovePixelsPerInch()) {
            return unchanged;
        }
        var subject = image;
        if (image.requiresOriginalDimensions()) {
            subject = image.withResampledSoftMask().orElse(null);
            if (subject == null) {
                return unchanged;
            }
        }
        var longest = Math.max(image.width(), image.height());
        var edge = (int) Math.ceil((double) longest * options.downsampleToPixelsPerInch() / placed.getAsDouble());
        return new Target(subject, options.withMaxEdge(Math.max(MINIMUM_EDGE, Math.min(options.maxEdge(), edge))));
    }

    /** Box-filter resampling of 8-bit gray samples; each output pixel averages the area it covers. */
    static ImageData areaAverage(ImageData gray, int width, int height) {
        var source = gray.samples();
        var sourceWidth = gray.width();
        var sourceHeight = gray.height();
        var output = new byte[Math.multiplyExact(width, height)];
        for (int y = 0; y < height; y++) {
            var top = (double) y * sourceHeight / height;
            var bottom = (double) (y + 1) * sourceHeight / height;
            var syEnd = Math.min(sourceHeight, (int) Math.ceil(bottom));
            for (int x = 0; x < width; x++) {
                var left = (double) x * sourceWidth / width;
                var right = (double) (x + 1) * sourceWidth / width;
                var sxEnd = Math.min(sourceWidth, (int) Math.ceil(right));
                double sum = 0;
                double area = 0;
                for (int sy = (int) top; sy < syEnd; sy++) {
                    var coverY = Math.min(bottom, sy + 1) - Math.max(top, sy);
                    var rowOffset = sy * sourceWidth;
                    for (int sx = (int) left; sx < sxEnd; sx++) {
                        var cover = coverY * (Math.min(right, sx + 1) - Math.max(left, sx));
                        sum += cover * (source[rowOffset + sx] & 0xff);
                        area += cover;
                    }
                }
                output[y * width + x] = (byte) Math.round(area > 0 ? sum / area : 0);
            }
        }
        return ImageData.fromGray(width, height, output);
    }

    private record Target(EmbeddedImage image, OptimizeOptions options) {
    }


    private static Optional<ImageData> recompressWithJdk(EmbeddedImage image, OptimizeOptions options) {
        var maxEdge = image.requiresOriginalDimensions()
            ? Math.max(image.width(), image.height()) : options.maxEdge();
        return image.decode().map(data -> RasterImages.asJpeg(
            data, maxEdge, maxEdge,
            image.jpeg() ? options.jpegQuality() : options.losslessQuality()));
    }
}
