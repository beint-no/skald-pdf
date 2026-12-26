package org.skaldpdf.codec;

import org.jspecify.annotations.Nullable;
import org.skaldpdf.image.ImageData;

import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.stream.MemoryCacheImageInputStream;
import javax.imageio.stream.MemoryCacheImageOutputStream;
import java.awt.Color;
import java.awt.RenderingHints;
import java.awt.color.ColorSpace;
import java.awt.image.BufferedImage;
import java.awt.image.ColorModel;
import java.awt.image.ComponentColorModel;
import java.awt.image.DataBuffer;
import java.awt.image.DataBufferInt;
import java.awt.image.SinglePixelPackedSampleModel;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;

/** Standard JDK decoding and transformation of JPEG, PNG, GIF, and BMP images. */
public final class RasterImages {
    private static final long MAXIMUM_PIXELS = 100_000_000L;
    private static final int MAXIMUM_ENCODED_BYTES = 32 * 1024 * 1024;

    private RasterImages() {
    }

    /** Returns unpacked samples without inserting an intermediate JPEG encoding. */
    public static ImageData decodeSamples(ImageData source) {
        Objects.requireNonNull(source, "source");
        if (source.jpegXl()) return org.skaldpdf.image.JpegXlCodecs.decode(source.samples());
        if (!source.jpeg()) return source;
        var bitmap = toBufferedImage(source);
        if (source.components() == 1 && bitmap.getRaster().getNumBands() == 1) {
            var samples = new byte[source.width() * source.height()];
            for (int y = 0; y < source.height(); y++) for (int x = 0; x < source.width(); x++) {
                samples[y * source.width() + x] = (byte) bitmap.getRaster().getSample(x, y, 0);
            }
            return ImageData.fromGray(source.width(), source.height(), samples);
        }
        return fromBufferedImage(bitmap);
    }

    public static ImageData decode(byte[] bytes) {
        Objects.requireNonNull(bytes, "bytes");
        if (bytes.length == 0) {
            throw new IllegalArgumentException("Image data is empty");
        }
        if (bytes.length > MAXIMUM_ENCODED_BYTES) {
            throw new IllegalArgumentException("Image data exceeds the safe encoded-size limit");
        }
        var header = inspect(bytes);
        requireSafeDimensions(header.width, header.height);
        try {
            var image = readInMemory(bytes);
            if (image == null) {
                throw new IllegalArgumentException("Unsupported or invalid image data");
            }
            requireSafeDimensions(image.getWidth(), image.getHeight());
            if (header.jpeg && !image.getColorModel().hasAlpha()
                && (header.components == 1 || header.components == 3)) {
                return ImageData.fromJpeg(bytes);
            }
            return fromBufferedImage(image);
        } catch (IOException exception) {
            throw new IllegalArgumentException("Unable to decode image data", exception);
        }
    }

    public static ImageData decode(InputStream input) {
        Objects.requireNonNull(input, "input");
        try {
            return decode(input.readNBytes(MAXIMUM_ENCODED_BYTES + 1));
        } catch (IOException exception) {
            throw new IllegalArgumentException("Unable to read image", exception);
        }
    }

    public static ImageData decode(Path path) {
        try (var input = Files.newInputStream(Objects.requireNonNull(path, "path"))) {
            return decode(input);
        } catch (IOException exception) {
            throw new IllegalArgumentException("Unable to read image", exception);
        }
    }

    /** Downscales an image so both edges fit within the requested dimensions. */
    public static ImageData scaleToFit(ImageData source, int maxWidth, int maxHeight) {
        Objects.requireNonNull(source, "source");
        if (maxWidth < 1 || maxHeight < 1) {
            throw new IllegalArgumentException("Maximum image size must be at least 1×1");
        }
        if (source.width() <= maxWidth && source.height() <= maxHeight) {
            return source;
        }
        var scale = Math.min(maxWidth / (double) source.width(), maxHeight / (double) source.height());
        var targetWidth = Math.max(1, (int) Math.round(source.width() * scale));
        var targetHeight = Math.max(1, (int) Math.round(source.height() * scale));
        return rasterize(source, targetWidth, targetHeight, source.jpeg(), 0.82f);
    }

    /** Re-encodes an image as JPEG and composites alpha on white. */
    public static ImageData asJpeg(ImageData source, float quality) {
        Objects.requireNonNull(source, "source");
        return asJpeg(source, source.width(), source.height(), quality);
    }

    /** Downscales and JPEG-encodes in one raster pass, compositing alpha on white. */
    public static ImageData asJpeg(ImageData source, int maxWidth, int maxHeight, float quality) {
        Objects.requireNonNull(source, "source");
        if (maxWidth < 1 || maxHeight < 1) {
            throw new IllegalArgumentException("Maximum image size must be at least 1×1");
        }
        if (!(quality > 0) || quality > 1 || !Float.isFinite(quality)) {
            throw new IllegalArgumentException("JPEG quality must be in (0, 1]");
        }
        var scale = Math.min(1, Math.min(maxWidth / (double) source.width(), maxHeight / (double) source.height()));
        var width = Math.max(1, (int) Math.round(source.width() * scale));
        var height = Math.max(1, (int) Math.round(source.height() * scale));
        return rasterize(source, width, height, true, quality);
    }

    static ImageData prepareJpeg(byte[] bytes, int maxEdge, float quality) {
        Objects.requireNonNull(bytes, "bytes");
        if (bytes.length == 0) {
            throw new IllegalArgumentException("Image data is empty");
        }
        if (bytes.length > MAXIMUM_ENCODED_BYTES) {
            throw new IllegalArgumentException("Image data exceeds the safe encoded-size limit");
        }
        var header = inspect(bytes);
        requireSafeDimensions(header.width, header.height);
        BufferedImage input;
        try {
            input = readInMemory(bytes);
        } catch (IOException exception) {
            throw new IllegalArgumentException("Unable to decode image data", exception);
        }
        if (input == null) {
            throw new IllegalArgumentException("Unsupported or invalid image data");
        }
        requireSafeDimensions(input.getWidth(), input.getHeight());
        var scale = Math.min(1, Math.min(maxEdge / (double) input.getWidth(), maxEdge / (double) input.getHeight()));
        var width = Math.max(1, (int) Math.round(input.getWidth() * scale));
        var height = Math.max(1, (int) Math.round(input.getHeight() * scale));
        return rasterize(input, width, height, true, quality);
    }

    private static ImageData rasterize(ImageData source, int width, int height, boolean jpeg, float quality) {
        return rasterize(toBufferedImage(source), width, height, jpeg, quality);
    }

    private static ImageData rasterize(BufferedImage input, int width, int height, boolean jpeg, float quality) {
        var opaque = jpeg || !input.getColorModel().hasAlpha();
        var output = new BufferedImage(width, height, opaque ? BufferedImage.TYPE_INT_RGB : BufferedImage.TYPE_INT_ARGB);
        var graphics = output.createGraphics();
        try {
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            if (opaque) {
                graphics.setColor(Color.WHITE);
                graphics.fillRect(0, 0, width, height);
            }
            graphics.drawImage(input, 0, 0, width, height, null);
        } finally {
            graphics.dispose();
        }
        if (!jpeg) {
            return fromBufferedImage(output);
        }
        try {
            var bytes = new ByteArrayOutputStream();
            var writers = ImageIO.getImageWritersByFormatName("jpeg");
            if (!writers.hasNext()) {
                throw new IllegalStateException("No JPEG writer is available");
            }
            var writer = writers.next();
            var parameters = writer.getDefaultWriteParam();
            parameters.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
            parameters.setCompressionQuality(quality);
            try (var stream = new MemoryCacheImageOutputStream(bytes)) {
                writer.setOutput(stream);
                writer.write(null, new javax.imageio.IIOImage(output, null, null), parameters);
            } finally {
                writer.dispose();
            }
            return ImageData.fromJpeg(bytes.toByteArray());
        } catch (IOException exception) {
            throw new IllegalStateException("Unable to re-encode image", exception);
        }
    }

    /**
     * ImageIO's default stream cache spools non-file sources through a temp file; keep decoding in
     * memory and validate the image reader's frame dimensions before it allocates a raster.
     */
    private static @Nullable BufferedImage readInMemory(byte[] bytes) throws IOException {
        try (var stream = new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) {
            var readers = ImageIO.getImageReaders(stream);
            if (!readers.hasNext()) {
                return null;
            }
            var reader = readers.next();
            try {
                reader.setInput(stream, true, true);
                requireSafeDimensions(reader.getWidth(0), reader.getHeight(0));
                return reader.read(0, reader.getDefaultReadParam());
            } catch (IndexOutOfBoundsException exception) {
                throw new IOException("Image contains no decodable frame", exception);
            } finally {
                reader.dispose();
            }
        }
    }

    static BufferedImage toBufferedImage(ImageData source) {
        if (source.jpegXl()) return toBufferedImage(org.skaldpdf.image.JpegXlCodecs.decode(source.samples()));
        if (source.jpeg()) {
            try {
                var image = readInMemory(source.samples());
                if (image == null) {
                    throw new IllegalStateException("Unable to decode JPEG samples");
                }
                return image;
            } catch (IOException exception) {
                throw new IllegalStateException("Unable to decode JPEG samples", exception);
            }
        }
        var width = source.width();
        var height = source.height();
        var alpha = source.alphaBuffer();
        var samples = source.sampleBuffer();
        var type = alpha == null ? BufferedImage.TYPE_INT_RGB : BufferedImage.TYPE_INT_ARGB;
        var image = new BufferedImage(width, height, type);
        var dest = argbPixels(image);
        var pixels = dest != null ? dest : new int[Math.multiplyExact(width, height)];
        var gray = source.components() == 1;
        var rowBytes = Math.multiplyExact(width, source.components());
        var sampleRow = new byte[rowBytes];
        var alphaRow = alpha == null ? null : new byte[width];
        var pixelIndex = 0;
        for (int y = 0; y < height; y++) {
            samples.get(y * rowBytes, sampleRow);
            if (alphaRow != null) {
                alpha.get(y * width, alphaRow);
            }
            var sampleOffset = 0;
            for (int x = 0; x < width; x++) {
                int red;
                int green;
                int blue;
                if (gray) {
                    red = green = blue = sampleRow[sampleOffset++] & 0xff;
                } else {
                    red = sampleRow[sampleOffset++] & 0xff;
                    green = sampleRow[sampleOffset++] & 0xff;
                    blue = sampleRow[sampleOffset++] & 0xff;
                }
                var alphaValue = alphaRow == null ? 255 : alphaRow[x] & 0xff;
                pixels[pixelIndex++] = alphaValue << 24 | red << 16 | green << 8 | blue;
            }
        }
        if (dest == null) {
            image.setRGB(0, 0, width, height, pixels, 0, width);
        }
        return image;
    }

    static ImageData fromBufferedImage(BufferedImage image) {
        var colorModel = image.getColorModel();
        if (isStandardGray(colorModel)) {
            return fromGrayBufferedImage(image, colorModel);
        }
        return fromBufferedImageViaRgb(image);
    }

    private static ImageData fromBufferedImageViaRgb(BufferedImage image) {
        var width = image.getWidth();
        var height = image.getHeight();
        var pixels = argbPixels(image);
        var owned = pixels;
        if (owned == null) {
            owned = image.getRGB(0, 0, width, height, null, 0, width);
        }
        var rgb = new byte[Math.multiplyExact(owned.length, 3)];
        var hasAlpha = image.getColorModel().hasAlpha();
        var alpha = hasAlpha ? new byte[owned.length] : null;
        unpackArgb(owned, rgb, alpha);
        return alpha == null
            ? ImageData.fromRgb(width, height, rgb)
            : ImageData.fromRgb(width, height, rgb, alpha);
    }

    /**
     * OpenJDK's ImageIO assigns the built-in linear {@code CS_GRAY} profile to 8/16-bit grayscale
     * PNGs even when the encoded samples are ordinary sRGB/DeviceGray values; calling {@code getRGB}
     * applies linear-to-sRGB gamma conversion and washes out midtones. Read those samples directly.
     */
    private static boolean isStandardGray(ColorModel colorModel) {
        if (!(colorModel instanceof ComponentColorModel)
            || !colorModel.getColorSpace().equals(ColorSpace.getInstance(ColorSpace.CS_GRAY))) {
            return false;
        }
        var transferType = colorModel.getTransferType();
        if (transferType != DataBuffer.TYPE_BYTE && transferType != DataBuffer.TYPE_USHORT) {
            return false;
        }
        var expectedBits = transferType == DataBuffer.TYPE_BYTE ? 8 : 16;
        for (var bits : colorModel.getComponentSize()) {
            if (bits != expectedBits) {
                return false;
            }
        }
        return true;
    }

    private static ImageData fromGrayBufferedImage(BufferedImage image, ColorModel colorModel) {
        var width = image.getWidth();
        var height = image.getHeight();
        var raster = image.getRaster();
        var hasAlpha = colorModel.hasAlpha();
        if (raster.getNumBands() != (hasAlpha ? 2 : 1)) {
            return fromBufferedImageViaRgb(image);
        }
        var sixteenBit = colorModel.getTransferType() == DataBuffer.TYPE_USHORT;
        var premultiplied = hasAlpha && colorModel.isAlphaPremultiplied();
        var pixelCount = Math.multiplyExact(width, height);
        var rgb = new byte[Math.multiplyExact(pixelCount, 3)];
        var alpha = hasAlpha ? new byte[pixelCount] : null;
        var grayRow = new int[width];
        var alphaRow = hasAlpha ? new int[width] : null;
        var rgbOffset = 0;
        var alphaOffset = 0;
        for (int y = 0; y < height; y++) {
            raster.getSamples(0, y, width, 1, 0, grayRow);
            if (alphaRow != null) {
                raster.getSamples(0, y, width, 1, 1, alphaRow);
            }
            for (int x = 0; x < width; x++) {
                var gray = grayRow[x];
                if (alphaRow != null) {
                    var a = alphaRow[x];
                    if (premultiplied) {
                        var max = sixteenBit ? 65535 : 255;
                        gray = a == 0 ? 0 : Math.min(max, (int) (((long) gray * max + (a >>> 1)) / a));
                    }
                    alpha[alphaOffset++] = (byte) (sixteenBit ? (a + 128) / 257 : a);
                }
                var sample = (byte) (sixteenBit ? (gray + 128) / 257 : gray);
                rgb[rgbOffset++] = sample;
                rgb[rgbOffset++] = sample;
                rgb[rgbOffset++] = sample;
            }
        }
        return alpha == null
            ? ImageData.fromRgb(width, height, rgb)
            : ImageData.fromRgb(width, height, rgb, alpha);
    }

    /**
     * Direct straight ARGB/RGB int storage when the image is a tightly packed int raster.
     * Excludes {@code TYPE_INT_ARGB_PRE} (so {@code getRGB} un-premultiplies to straight ARGB)
     * and subimages/strided rasters. Returns {@code null} when a copy via {@code getRGB} is required.
     */
    static int @Nullable [] argbPixels(BufferedImage image) {
        if (image.getType() != BufferedImage.TYPE_INT_ARGB
            && image.getType() != BufferedImage.TYPE_INT_RGB) {
            return null;
        }
        var raster = image.getRaster();
        if (!(raster.getDataBuffer() instanceof DataBufferInt buffer)) {
            return null;
        }
        if (buffer.getNumBanks() != 1 || buffer.getOffset() != 0) {
            return null;
        }
        if (!(raster.getSampleModel() instanceof SinglePixelPackedSampleModel sampleModel)
            || sampleModel.getScanlineStride() != image.getWidth()
            || raster.getSampleModelTranslateX() != 0
            || raster.getSampleModelTranslateY() != 0) {
            return null;
        }
        var data = buffer.getData();
        return data.length == Math.multiplyExact(image.getWidth(), image.getHeight()) ? data : null;
    }

    /** Unpacks packed ARGB ints into DeviceRGB bytes and an optional alpha plane. */
    static void unpackArgb(int[] pixels, byte[] rgb, byte @Nullable [] alpha) {
        var sampleOffset = 0;
        if (alpha == null) {
            for (var pixel : pixels) {
                rgb[sampleOffset++] = (byte) (pixel >>> 16);
                rgb[sampleOffset++] = (byte) (pixel >>> 8);
                rgb[sampleOffset++] = (byte) pixel;
            }
            return;
        }
        for (int index = 0; index < pixels.length; index++) {
            var pixel = pixels[index];
            rgb[sampleOffset++] = (byte) (pixel >>> 16);
            rgb[sampleOffset++] = (byte) (pixel >>> 8);
            rgb[sampleOffset++] = (byte) pixel;
            alpha[index] = (byte) (pixel >>> 24);
        }
    }

    /** Per-pixel ImageIO accessors kept as the measured baseline, not the production path. */
    static ImageData fromBufferedImagePixelAtATime(BufferedImage image) {
        var width = image.getWidth();
        var height = image.getHeight();
        var rgb = new byte[Math.multiplyExact(Math.multiplyExact(width, height), 3)];
        var alpha = image.getColorModel().hasAlpha() ? new byte[Math.multiplyExact(width, height)] : null;
        var sampleOffset = 0;
        var alphaOffset = 0;
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                var pixel = image.getRGB(x, y);
                rgb[sampleOffset++] = (byte) (pixel >>> 16);
                rgb[sampleOffset++] = (byte) (pixel >>> 8);
                rgb[sampleOffset++] = (byte) pixel;
                if (alpha != null) {
                    alpha[alphaOffset++] = (byte) (pixel >>> 24);
                }
            }
        }
        return alpha == null
            ? ImageData.fromRgb(width, height, rgb)
            : ImageData.fromRgb(width, height, rgb, alpha);
    }

    private static Header inspect(byte[] bytes) {
        if (bytes.length >= 3 && (bytes[0] & 0xff) == 0xff && (bytes[1] & 0xff) == 0xd8) {
            return jpegHeader(bytes);
        }
        if (bytes.length >= 24
            && bytes[0] == (byte) 0x89 && bytes[1] == 0x50 && bytes[2] == 0x4e && bytes[3] == 0x47
            && bytes[4] == 0x0d && bytes[5] == 0x0a && bytes[6] == 0x1a && bytes[7] == 0x0a) {
            return new Header(readInt32Be(bytes, 16), readInt32Be(bytes, 20), 0, false);
        }
        if (bytes.length >= 10 && (startsWith(bytes, "GIF87a") || startsWith(bytes, "GIF89a"))) {
            return new Header(readU16Le(bytes, 6), readU16Le(bytes, 8), 0, false);
        }
        if (bytes.length >= 26 && bytes[0] == 'B' && bytes[1] == 'M') {
            var headerSize = readInt32Le(bytes, 14);
            if (headerSize == 12) {
                return new Header(readU16Le(bytes, 18), readU16Le(bytes, 20), 0, false);
            }
            return new Header(readInt32Le(bytes, 18), Math.abs(readInt32Le(bytes, 22)), 0, false);
        }
        throw new IllegalArgumentException("Unsupported or invalid image data");
    }

    private static Header jpegHeader(byte[] bytes) {
        var index = 2;
        while (index + 8 < bytes.length) {
            if ((bytes[index] & 0xff) != 0xff) {
                throw new IllegalArgumentException("Truncated JPEG");
            }
            while (index < bytes.length && (bytes[index] & 0xff) == 0xff) {
                index++;
            }
            if (index >= bytes.length) {
                break;
            }
            var marker = bytes[index++] & 0xff;
            if (marker == 0xd9 || marker == 0xda) {
                break;
            }
            if (marker == 0x01 || marker >= 0xd0 && marker <= 0xd8) {
                continue;
            }
            if (index + 1 >= bytes.length) {
                break;
            }
            var length = (bytes[index] & 0xff) << 8 | bytes[index + 1] & 0xff;
            if (length < 2 || index + length > bytes.length) {
                throw new IllegalArgumentException("Truncated JPEG");
            }
            if (marker >= 0xc0 && marker <= 0xcf && marker != 0xc4 && marker != 0xc8 && marker != 0xcc) {
                if (length < 8) {
                    throw new IllegalArgumentException("Truncated JPEG");
                }
                return new Header(
                    (bytes[index + 5] & 0xff) << 8 | bytes[index + 6] & 0xff,
                    (bytes[index + 3] & 0xff) << 8 | bytes[index + 4] & 0xff,
                    bytes[index + 7] & 0xff,
                    true);
            }
            index += length;
        }
        throw new IllegalArgumentException("JPEG has no frame header");
    }

    private static void requireSafeDimensions(int width, int height) {
        if (width <= 0 || height <= 0 || (long) width * height > MAXIMUM_PIXELS) {
            throw new IllegalArgumentException("Image dimensions exceed the safe decoding limit");
        }
    }

    private static boolean startsWith(byte[] bytes, String prefix) {
        if (bytes.length < prefix.length()) {
            return false;
        }
        for (int index = 0; index < prefix.length(); index++) {
            if (bytes[index] != prefix.charAt(index)) {
                return false;
            }
        }
        return true;
    }

    private static int readInt32Be(byte[] bytes, int offset) {
        return (bytes[offset] & 0xff) << 24
            | (bytes[offset + 1] & 0xff) << 16
            | (bytes[offset + 2] & 0xff) << 8
            | bytes[offset + 3] & 0xff;
    }

    private static int readInt32Le(byte[] bytes, int offset) {
        return bytes[offset] & 0xff
            | (bytes[offset + 1] & 0xff) << 8
            | (bytes[offset + 2] & 0xff) << 16
            | (bytes[offset + 3] & 0xff) << 24;
    }

    private static int readU16Le(byte[] bytes, int offset) {
        return bytes[offset] & 0xff | (bytes[offset + 1] & 0xff) << 8;
    }

    private record Header(int width, int height, int components, boolean jpeg) {
    }
}
