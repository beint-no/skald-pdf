package org.skaldpdf.optimize.jxl;

import org.skaldpdf.codec.JpegXlOptions;
import org.skaldpdf.codec.NativeImages;
import org.skaldpdf.codec.RasterImages;
import org.skaldpdf.image.ImageData;
import org.skaldpdf.image.ImageEncoding;
import org.skaldpdf.optimize.ImageRecompressor;
import org.skaldpdf.optimize.OptimizeOptions;
import org.skaldpdf.pdf.EmbeddedImage;

import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.Optional;

/** Experimental /JXLDecode adapter; requires explicit opt-in and future-compatible viewers. */
public final class JpegXlImageRecompressor implements ImageRecompressor {
    private static final byte[] ICC_PROFILE_PREFIX = "ICC_PROFILE\0".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] EXIF_PREFIX = "Exif\0\0".getBytes(StandardCharsets.US_ASCII);

    private final JpegXlOptions photographs;
    private final JpegXlOptions rasters;

    /** Preserves exact raster samples and uses reversible recompression for unchanged JPEGs. */
    public JpegXlImageRecompressor() {
        this(JpegXlOptions.lossless(), JpegXlOptions.lossless());
    }

    /** Separates existing JPEG/photo quality from originally lossless graphics/scans. */
    public JpegXlImageRecompressor(JpegXlOptions photographs, JpegXlOptions rasters) {
        this.photographs = Objects.requireNonNull(photographs, "photographs");
        this.rasters = Objects.requireNonNull(rasters, "rasters");
    }

    @Override
    public ImageEncoding encoding() {
        return ImageEncoding.EXPERIMENTAL_JPEG_XL;
    }

    @Override
    public Optional<ImageData> recompress(EmbeddedImage image, OptimizeOptions options) {
        // The provisional PDF contract for ICC/CMYK, embedded alpha and high precision
        // is unsettled. Preserve those originals rather than guess their color semantics.
        if (!NativeImages.jpegXlEncodingAvailable()
                || image.jpegXl()
                || !image.safeToRecompress()
                || !image.colorSpace().equals("DeviceRGB")
                        && !image.colorSpace().equals("DeviceGray")) {
            return Optional.empty();
        }
        var settings = image.jpeg() ? photographs : rasters;
        if (image.jpeg() && image.colorSpace().equals("DeviceGray") && settings.distance() != 0) {
            return Optional
                    .empty(); // Avoid implicit gray-to-sRGB conversion during lossy JPEG ingestion.
        }
        var decoded = image.decode().orElse(null);
        if (decoded == null) return Optional.empty();
        var nonIdentityOrientation = false;
        if (decoded.jpeg()) {
            var metadata = inspectJpeg(decoded.samples());
            if (metadata.embeddedIcc()) return Optional.empty();
            nonIdentityOrientation = metadata.nonIdentityOrientation();
        }
        var resize =
                !image.requiresOriginalDimensions()
                        && Math.max(decoded.width(), decoded.height()) > options.maxEdge();
        if (!resize && decoded.jpeg() && nonIdentityOrientation && settings.distance() == 0) {
            return Optional.empty();
        }
        if (resize) decoded = resize(RasterImages.decodeSamples(decoded), options.maxEdge());
        var candidate = NativeImages.jpegXlEncode(decoded, settings);
        if (image.jpeg() && !resize && !nonIdentityOrientation && settings.distance() > 0) {
            var reversible =
                    NativeImages.jpegXlEncode(decoded, new JpegXlOptions(0, settings.effort()));
            if (reversible.samples().length <= candidate.samples().length) candidate = reversible;
        }
        return Optional.of(candidate);
    }

    private record JpegMetadata(boolean embeddedIcc, boolean nonIdentityOrientation) {}

    private static JpegMetadata inspectJpeg(byte[] jpeg) {
        var nonIdentityOrientation = false;
        for (int position = 2; position + 1 < jpeg.length; ) {
            if ((jpeg[position++] & 255) != 255) return new JpegMetadata(true, true);
            while (position < jpeg.length && (jpeg[position] & 255) == 255) position++;
            if (position >= jpeg.length) return new JpegMetadata(true, true);
            var marker = jpeg[position++] & 255;
            if (marker == 0xda || marker == 0xd9) {
                return new JpegMetadata(false, nonIdentityOrientation);
            }
            if (marker == 0x01 || marker >= 0xd0 && marker <= 0xd8) continue;
            if (position + 1 >= jpeg.length) return new JpegMetadata(true, true);
            var length = (jpeg[position] & 255) << 8 | jpeg[position + 1] & 255;
            if (length < 2 || length > jpeg.length - position) return new JpegMetadata(true, true);
            if (marker == 0xe2 && startsWith(jpeg, position + 2, length - 2, ICC_PROFILE_PREFIX)) {
                return new JpegMetadata(true, nonIdentityOrientation);
            }
            if (marker == 0xe1 && startsWith(jpeg, position + 2, length - 2, EXIF_PREFIX)) {
                nonIdentityOrientation |=
                        exifNonIdentityOrientation(
                                jpeg,
                                position + 2 + EXIF_PREFIX.length,
                                length - 2 - EXIF_PREFIX.length);
            }
            position += length;
        }
        return new JpegMetadata(false, nonIdentityOrientation);
    }

    private static boolean exifNonIdentityOrientation(byte[] jpeg, int offset, int length) {
        if (length < 8) return true;
        boolean littleEndian;
        if (jpeg[offset] == 'I' && jpeg[offset + 1] == 'I') {
            littleEndian = true;
        } else if (jpeg[offset] == 'M' && jpeg[offset + 1] == 'M') {
            littleEndian = false;
        } else {
            return true;
        }
        if (u16(jpeg, offset + 2, littleEndian) != 42) return true;
        var ifdOffset = u32(jpeg, offset + 4, littleEndian);
        if (ifdOffset < 8 || ifdOffset > length - 2) return true;
        var ifd = offset + (int) ifdOffset;
        var entries = u16(jpeg, ifd, littleEndian);
        if (ifdOffset + 2L + (long) entries * 12L > length) return true;
        for (int index = 0; index < entries; index++) {
            var entry = ifd + 2 + index * 12;
            if (u16(jpeg, entry, littleEndian) == 0x0112) {
                var type = u16(jpeg, entry + 2, littleEndian);
                var count = u32(jpeg, entry + 4, littleEndian);
                if (type != 3 || count != 1) return true;
                return u16(jpeg, entry + 8, littleEndian) != 1;
            }
        }
        return false;
    }

    private static boolean startsWith(byte[] data, int offset, int available, byte[] prefix) {
        if (available < prefix.length) return false;
        for (int index = 0; index < prefix.length; index++) {
            if (data[offset + index] != prefix[index]) return false;
        }
        return true;
    }

    private static int u16(byte[] data, int offset, boolean littleEndian) {
        return littleEndian
                ? (data[offset] & 255) | (data[offset + 1] & 255) << 8
                : (data[offset] & 255) << 8 | (data[offset + 1] & 255);
    }

    private static long u32(byte[] data, int offset, boolean littleEndian) {
        return littleEndian
                ? (data[offset] & 255L)
                        | (data[offset + 1] & 255L) << 8
                        | (data[offset + 2] & 255L) << 16
                        | (data[offset + 3] & 255L) << 24
                : (data[offset] & 255L) << 24
                        | (data[offset + 1] & 255L) << 16
                        | (data[offset + 2] & 255L) << 8
                        | (data[offset + 3] & 255L);
    }

    private static ImageData resize(ImageData source, int maxEdge) {
        var factor = (double) maxEdge / Math.max(source.width(), source.height());
        var width = Math.max(1, (int) Math.round(source.width() * factor));
        var height = Math.max(1, (int) Math.round(source.height() * factor));
        var components = source.components();
        var input = source.samples();
        var sourceWidth = source.width();
        var sourceHeight = source.height();
        var output = new byte[Math.multiplyExact(Math.multiplyExact(width, height), components)];
        for (int y = 0; y < height; y++) {
            var top = (double) y * sourceHeight / height;
            var bottom = (double) (y + 1) * sourceHeight / height;
            var iyEnd = Math.min(sourceHeight, (int) Math.ceil(bottom));
            for (int x = 0; x < width; x++) {
                var left = (double) x * sourceWidth / width;
                var right = (double) (x + 1) * sourceWidth / width;
                var ixEnd = Math.min(sourceWidth, (int) Math.ceil(right));
                for (int channel = 0; channel < components; channel++) {
                    double sum = 0, area = 0;
                    for (int iy = (int) top; iy < iyEnd; iy++) {
                        var coverY = Math.min(bottom, iy + 1) - Math.max(top, iy);
                        var rowOffset = iy * sourceWidth;
                        for (int ix = (int) left; ix < ixEnd; ix++) {
                            var weight =
                                    (Math.min(right, ix + 1) - Math.max(left, ix)) * coverY;
                            sum +=
                                    (input[(rowOffset + ix) * components + channel] & 255)
                                            * weight;
                            area += weight;
                        }
                    }
                    output[(y * width + x) * components + channel] = (byte) Math.round(sum / area);
                }
            }
        }
        return components == 1
                ? ImageData.fromGray(width, height, output)
                : ImageData.fromRgb(width, height, output);
    }
}
