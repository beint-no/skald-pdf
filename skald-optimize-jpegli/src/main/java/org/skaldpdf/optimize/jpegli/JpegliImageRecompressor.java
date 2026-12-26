package org.skaldpdf.optimize.jpegli;

import no.beint.glimt.Chroma;
import no.beint.glimt.DecodeLimits;
import no.beint.glimt.FramePolicy;
import no.beint.glimt.ImageFormat;
import no.beint.glimt.JpegOptions;
import no.beint.glimt.ResizeFilter;
import no.beint.glimt.spi.DecodeTarget;
import no.beint.glimt.spi.ImageDecoder;
import no.beint.glimt.spi.ImageResizer;
import no.beint.glimt.spi.JpegEncoder;
import no.beint.glimt.spi.PixelImage;
import org.skaldpdf.image.ImageData;
import org.skaldpdf.optimize.ImageRecompressor;
import org.skaldpdf.optimize.OptimizeOptions;
import org.skaldpdf.pdf.EmbeddedImage;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.Objects;
import java.util.Optional;
import java.util.ServiceLoader;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;

/**
 * Thread-safe JPEGli encoder for {@code skald-optimize}. Create one per
 * application and reuse it across requests and virtual threads.
 */
public final class JpegliImageRecompressor implements ImageRecompressor {
    private static final long MAXIMUM_INPUT_BYTES = 64L << 20;
    private static final long MAXIMUM_OUTPUT_BYTES = 64L << 20;
    private static final long MAXIMUM_METADATA_BYTES = 4L << 20;

    private final ImageDecoder decoder;
    private final JpegEncoder encoder;
    private final ImageResizer resizer;
    private final Executor executor;

    /** Runs codec operations on the calling thread. */
    public JpegliImageRecompressor() {
        this(Runnable::run);
    }

    /**
     * Offloads codec operations from PdfOptimizer to a caller-owned executor. Use a
     * dedicated fixed-size pool shared across documents to bound native memory and CPU.
     * Do not run the calling optimizer on that same pool, as it waits for the results.
     */
    public JpegliImageRecompressor(Executor executor) {
        this.executor = Objects.requireNonNull(executor, "executor");
        var decoders = ServiceLoader.load(ImageDecoder.class).stream()
            .map(ServiceLoader.Provider::get)
            .filter(candidate -> candidate.formats().contains(ImageFormat.JPEG))
            .toList();
        if (decoders.size() != 1) {
            throw new IllegalStateException("Exactly one Glimt JPEG decoder is required");
        }
        decoder = decoders.getFirst();
        var encoders = ServiceLoader.load(JpegEncoder.class).stream().toList();
        if (encoders.size() != 1) {
            throw new IllegalStateException("Exactly one Glimt JPEG encoder is required");
        }
        encoder = encoders.getFirst().get();
        var resizers = ServiceLoader.load(ImageResizer.class).stream().toList();
        if (resizers.size() != 1) {
            throw new IllegalStateException("Exactly one Glimt image resizer is required");
        }
        resizer = resizers.getFirst().get();
    }

    @Override
    public Optional<ImageData> recompress(EmbeddedImage image, OptimizeOptions options) {
        return encode(image.decode(), image.jpeg(), image.requiresOriginalDimensions(), options);
    }

    @Override
    public CompletableFuture<Optional<ImageData>> recompressAsync(EmbeddedImage image, OptimizeOptions options) {
        var decoded = image.decode();
        if (decoded.isEmpty()) return CompletableFuture.completedFuture(Optional.empty());
        var jpeg = image.jpeg();
        var fixedSize = image.requiresOriginalDimensions();
        return CompletableFuture.supplyAsync(() -> encode(decoded, jpeg, fixedSize, options), executor);
    }

    private Optional<ImageData> encode(Optional<ImageData> source, boolean jpeg, boolean fixedSize,
                                       OptimizeOptions options) {
        if (jpeg) {
            return source.filter(ImageData::jpeg).map(decoded -> encodeJpeg(fixedSize, decoded, options));
        }
        return source.map(decoded -> encodeRaster(fixedSize, decoded, options));
    }

    private ImageData encodeJpeg(boolean fixedSize, ImageData source, OptimizeOptions options) {
        var input = source.samples();
        var limits = limits(Math.min(Integer.MAX_VALUE, options.maximumImagePixels()));
        try (var arena = Arena.ofConfined()) {
            var encoded = arena.allocateFrom(ValueLayout.JAVA_BYTE, input);
            var target = decodeTarget(fixedSize, source.width(), source.height(), options);
            // PDF DCTDecode renders coded JPEG samples directly and ignores EXIF orientation,
            // so we decode via the raw SPI without applying Orientation.apply(...).
            var pixels = decoder.decode(encoded, ImageFormat.JPEG, limits, FramePolicy.FIRST_FRAME, target, arena);
            limits.checkDimensions(pixels.width(), pixels.height(), pixels.depth() > 8 ? 8 : 4);
            pixels = resizeIfNeeded(pixels, fixedSize, options, limits, arena);
            var bytes = encoder.encode(pixels, jpegOptions(Math.round(options.jpegQuality() * 100)), arena);
            return ImageData.fromJpeg(bytes);
        }
    }

    private ImageData encodeRaster(boolean fixedSize, ImageData source, OptimizeOptions options) {
        var samples = source.samples();
        var components = source.components();
        var pixelCount = Math.multiplyExact((long) source.width(), source.height());
        var rgbaBytes = Math.multiplyExact(pixelCount, 4L);
        var limits = limits(Math.min(Integer.MAX_VALUE, options.maximumImagePixels()));
        try (var arena = Arena.ofConfined()) {
            var pixels = arena.allocate(rgbaBytes, 1);
            var chunkPixels = (int) Math.min(pixelCount, 16_384L);
            var chunk = new byte[chunkPixels * 4];
            var sourceIndex = 0;
            var remainingPixels = pixelCount;
            var targetOffset = 0L;
            if (components == 1) {
                while (remainingPixels > 0) {
                    var batch = (int) Math.min(remainingPixels, chunkPixels);
                    var chunkIndex = 0;
                    for (int index = 0; index < batch; index++) {
                        var gray = samples[sourceIndex++];
                        chunk[chunkIndex++] = gray;
                        chunk[chunkIndex++] = gray;
                        chunk[chunkIndex++] = gray;
                        chunk[chunkIndex++] = (byte) 0xff;
                    }
                    MemorySegment.copy(chunk, 0, pixels, ValueLayout.JAVA_BYTE, targetOffset, chunkIndex);
                    targetOffset += chunkIndex;
                    remainingPixels -= batch;
                }
            } else {
                while (remainingPixels > 0) {
                    var batch = (int) Math.min(remainingPixels, chunkPixels);
                    var chunkIndex = 0;
                    for (int index = 0; index < batch; index++) {
                        chunk[chunkIndex++] = samples[sourceIndex++];
                        chunk[chunkIndex++] = samples[sourceIndex++];
                        chunk[chunkIndex++] = samples[sourceIndex++];
                        chunk[chunkIndex++] = (byte) 0xff;
                    }
                    MemorySegment.copy(chunk, 0, pixels, ValueLayout.JAVA_BYTE, targetOffset, chunkIndex);
                    targetOffset += chunkIndex;
                    remainingPixels -= batch;
                }
            }
            var image = new PixelImage(source.width(), source.height(), 8, 1, 1,
                1, 13, false, Math.multiplyExact(source.width(), 4L), pixels, MemorySegment.NULL);
            image = resizeIfNeeded(image, fixedSize, options, limits, arena);
            var bytes = encoder.encode(image,
                jpegOptions(Math.round(options.losslessQuality() * 100)), arena);
            return ImageData.fromJpeg(bytes);
        }
    }

    private PixelImage resizeIfNeeded(PixelImage image, boolean fixedSize, OptimizeOptions options,
                                      DecodeLimits limits, Arena arena) {
        if (fixedSize) {
            return image;
        }
        var longest = Math.max(image.width(), image.height());
        if (longest <= options.maxEdge()) {
            return image;
        }
        var scale = options.maxEdge() / (double) longest;
        var width = Math.max(1, (int) Math.round(image.width() * scale));
        var height = Math.max(1, (int) Math.round(image.height() * scale));
        return resizer.resize(image, width, height, ResizeFilter.MITCHELL, limits, arena);
    }

    private static DecodeTarget decodeTarget(boolean fixedSize, int width, int height, OptimizeOptions options) {
        if (fixedSize) {
            return DecodeTarget.NONE;
        }
        var longest = Math.max(width, height);
        if (longest <= options.maxEdge()) {
            return DecodeTarget.NONE;
        }
        var scale = options.maxEdge() / (double) longest;
        return new DecodeTarget(
            Math.max(1, (int) Math.round(width * scale)),
            Math.max(1, (int) Math.round(height * scale)));
    }

    private static JpegOptions jpegOptions(int quality) {
        return new JpegOptions(Math.clamp(quality, 1, 100), Chroma.YUV420, true, true, 0xffffff, MAXIMUM_OUTPUT_BYTES);
    }

    private static DecodeLimits limits(long maximumPixels) {
        var decodedBytes = Math.min(Integer.MAX_VALUE, Math.multiplyExact(maximumPixels, 4L));
        return new DecodeLimits(MAXIMUM_INPUT_BYTES, maximumPixels, decodedBytes,
            MAXIMUM_METADATA_BYTES, 65_536, 1);
    }
}
