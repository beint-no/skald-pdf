package org.skaldpdf.codec;

import org.junit.jupiter.api.Test;
import org.skaldpdf.image.ImageData;

import javax.imageio.ImageIO;
import java.awt.Transparency;
import java.awt.color.ColorSpace;
import java.awt.image.BufferedImage;
import java.awt.image.ComponentColorModel;
import java.awt.image.DataBuffer;
import java.awt.image.Raster;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.zip.CRC32;
import java.util.zip.DeflaterOutputStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class RasterImagesTest {
    @Test
    void acceptsTheEncodedLimitAndReadsOnlyOneExtraByteToDetectOverflow() throws IOException {
        var png = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(1, 1, BufferedImage.TYPE_INT_RGB), "png", png);
        var limit = 32 * 1024 * 1024;
        var padded = Arrays.copyOf(png.toByteArray(), limit + 2);
        var atLimit = new ByteArrayInputStream(padded, 0, limit);
        assertEquals(1, RasterImages.decode(atLimit).width());

        var oversized = new ByteArrayInputStream(padded);
        assertThrows(IllegalArgumentException.class, () -> RasterImages.decode(oversized));
        assertEquals(1, oversized.available());
    }

    @Test
    void packsGrayRgbAndStraightAlphaWithoutChangingSamples() {
        var gray = ImageData.fromGray(2, 1, new byte[]{0, (byte) 0xab});
        assertEquals(0xffababab, RasterImages.toBufferedImage(gray).getRGB(1, 0));
        var rgb = new byte[]{1, 2, 3, (byte) 0xfe, 5, 6, 7, 8, 9, 10, 11, 12};
        var alpha = new byte[]{0, 1, (byte) 128, (byte) 255};
        for (var source : new ImageData[]{ImageData.fromRgb(2, 2, rgb), ImageData.fromRgb(2, 2, rgb, alpha)}) {
            var image = RasterImages.toBufferedImage(source);
            assertEquals(source.alpha() != null, image.getColorModel().hasAlpha());
            var result = RasterImages.fromBufferedImage(image);
            assertArrayEquals(rgb, result.samples());
            assertArrayEquals(source.alpha(), result.alpha());
        }
    }

    @Test
    void preservesTranslucencyWhenScaling() {
        var red = new byte[]{-1, 0, 0, -1, 0, 0};
        var source = ImageData.fromRgb(2, 1, red, new byte[]{64, 64});
        var scaled = RasterImages.scaleToFit(source, 1, 1);
        assertArrayEquals(new byte[]{64}, scaled.alpha());
        assertArrayEquals(new byte[]{-1, 0, 0}, scaled.samples());
    }

    @Test
    void excludesPremultipliedArgbFromFastPathAndUnpremultipliesStraightSamples() {
        var image = new BufferedImage(2, 1, BufferedImage.TYPE_INT_ARGB_PRE);
        // Set straight ARGB via setRGB (BufferedImage stores premultiplied internally):
        // alpha=128 (0x80), straight R=200, G=100, B=50 -> premultiplied ~(100, 50, 25).
        image.setRGB(0, 0, (0x80 << 24) | (200 << 16) | (100 << 8) | 50);
        image.setRGB(1, 0, (0xff << 24) | (20 << 16) | (40 << 8) | 60);

        assertNull(RasterImages.argbPixels(image));

        var data = RasterImages.fromBufferedImage(image);
        var samples = data.samples();
        var alpha = data.alpha();
        assertNotNull(alpha);
        assertEquals(0x80, alpha[0] & 0xff);
        // Straight R must be ~200 (within rounding from 8-bit premultiplication), NOT ~100!
        assertEquals(200, samples[0] & 0xff, 3);
        assertEquals(100, samples[1] & 0xff, 3);
        assertEquals(50, samples[2] & 0xff, 3);
        assertEquals(0xff, alpha[1] & 0xff);
        assertEquals(20, samples[3] & 0xff);
        assertEquals(40, samples[4] & 0xff);
        assertEquals(60, samples[5] & 0xff);
    }

    @Test
    void excludesSubimagesAndStridedRastersFromFastPath() {
        var full = new BufferedImage(10, 10, BufferedImage.TYPE_INT_ARGB);
        assertNotNull(RasterImages.argbPixels(full));
        for (int y = 0; y < 10; y++) {
            for (int x = 0; x < 10; x++) {
                full.setRGB(x, y, (0xff << 24) | (x * 20 << 16) | (y * 20 << 8) | 99);
            }
        }
        var sub = full.getSubimage(3, 4, 4, 3);
        assertNull(RasterImages.argbPixels(sub));

        var data = RasterImages.fromBufferedImage(sub);
        assertEquals(4, data.width());
        assertEquals(3, data.height());
        var samples = data.samples();
        // Top-left pixel of subimage corresponds to (3, 4) in full image -> RGB (60, 80, 99).
        assertEquals(60, samples[0] & 0xff);
        assertEquals(80, samples[1] & 0xff);
        assertEquals(99, samples[2] & 0xff);
    }

    @Test
    void decodesGrayscalePngsWithoutLinearGammaShift() throws IOException {
        var gray8 = png(4, 1, 8, 0, new byte[]{0, 0, 32, 64, (byte) 128});
        var decoded8 = RasterImages.decode(gray8);
        assertEquals(3, decoded8.components());
        assertNull(decoded8.alpha());
        assertArrayEquals(
            new byte[]{0, 0, 0, 32, 32, 32, 64, 64, 64, (byte) 128, (byte) 128, (byte) 128},
            decoded8.samples());

        var gray16 = png(2, 1, 16, 0, new byte[]{0, 0x40, 0x40, (byte) 0x80, (byte) 0x80});
        var decoded16 = RasterImages.decode(gray16);
        assertArrayEquals(
            new byte[]{64, 64, 64, (byte) 128, (byte) 128, (byte) 128},
            decoded16.samples());

        var grayAlpha8 = png(2, 1, 8, 4, new byte[]{0, (byte) 128, (byte) 200, 64, 100});
        var decodedAlpha8 = RasterImages.decode(grayAlpha8);
        assertArrayEquals(
            new byte[]{(byte) 128, (byte) 128, (byte) 128, 64, 64, 64},
            decodedAlpha8.samples());
        assertArrayEquals(new byte[]{(byte) 200, 100}, decodedAlpha8.alpha());

        var grayAlpha16 = png(1, 1, 16, 4, new byte[]{0, (byte) 0x80, (byte) 0x80, (byte) 0xc8, (byte) 0xc8});
        var decodedAlpha16 = RasterImages.decode(grayAlpha16);
        assertArrayEquals(new byte[]{(byte) 128, (byte) 128, (byte) 128}, decodedAlpha16.samples());
        assertArrayEquals(new byte[]{(byte) 200}, decodedAlpha16.alpha());

        var fullGray = new BufferedImage(4, 4, BufferedImage.TYPE_BYTE_GRAY);
        fullGray.getRaster().setSample(2, 1, 0, 128);
        var subGray = RasterImages.fromBufferedImage(fullGray.getSubimage(2, 1, 1, 1));
        assertArrayEquals(new byte[]{(byte) 128, (byte) 128, (byte) 128}, subGray.samples());

        var premulModel = new ComponentColorModel(
            ColorSpace.getInstance(ColorSpace.CS_GRAY), true, true, Transparency.TRANSLUCENT, DataBuffer.TYPE_BYTE);
        var premulRaster = Raster.createInterleavedRaster(DataBuffer.TYPE_BYTE, 2, 1, 2, null);
        premulRaster.setSample(0, 0, 0, 64);
        premulRaster.setSample(0, 0, 1, 128);
        premulRaster.setSample(1, 0, 0, 0);
        premulRaster.setSample(1, 0, 1, 0);
        var premul = RasterImages.fromBufferedImage(new BufferedImage(premulModel, premulRaster, true, null));
        assertNotNull(premul.alpha());
        assertEquals(128, premul.alpha()[0] & 0xff);
        assertEquals(128, premul.samples()[0] & 0xff, 1);
        assertEquals(0, premul.alpha()[1] & 0xff);
        assertEquals(0, premul.samples()[3] & 0xff);
    }

    @Test
    void decodesBitmapCoreHeaderBmp() throws IOException {
        var bmp = new ByteArrayOutputStream();
        bmp.write('B');
        bmp.write('M');
        writeInt32Le(bmp, 42);
        writeInt32Le(bmp, 0);
        writeInt32Le(bmp, 26);
        writeInt32Le(bmp, 12);
        writeU16Le(bmp, 2);
        writeU16Le(bmp, 2);
        writeU16Le(bmp, 1);
        writeU16Le(bmp, 24);
        // Bottom row (y=1): blue (0,0,255), green (0,255,0), plus 2 padding bytes.
        bmp.write(new byte[]{(byte) 255, 0, 0, 0, (byte) 255, 0, 0, 0});
        // Top row (y=0): red (255,0,0), white (255,255,255), plus 2 padding bytes.
        bmp.write(new byte[]{0, 0, (byte) 255, (byte) 255, (byte) 255, (byte) 255, 0, 0});

        var decoded = RasterImages.decode(bmp.toByteArray());
        assertEquals(2, decoded.width());
        assertEquals(2, decoded.height());
        assertArrayEquals(
            new byte[]{
                (byte) 255, 0, 0, (byte) 255, (byte) 255, (byte) 255,
                0, 0, (byte) 255, 0, (byte) 255, 0
            },
            decoded.samples());
    }

    @Test
    void rejectsGifImageDescriptorExceedingSafePixelLimitBeforeAllocating() throws IOException {
        for (int edge : new int[]{46_000, 65_535}) {
            var gif = new ByteArrayOutputStream();
            gif.write("GIF89a".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            writeU16Le(gif, 1);
            writeU16Le(gif, 1);
            gif.write(0x87);
            gif.write(0);
            gif.write(0);
            gif.write(new byte[256 * 3]);
            gif.write(0x2c);
            writeU16Le(gif, 0);
            writeU16Le(gif, 0);
            writeU16Le(gif, edge);
            writeU16Le(gif, edge);
            gif.write(0x00);
            gif.write(0x08);
            gif.write(0x02);
            gif.write(0x00);
            gif.write(0x01);
            gif.write(0x00);
            gif.write(0x3b);
            var bytes = gif.toByteArray();
            assertThrows(IllegalArgumentException.class, () -> RasterImages.decode(bytes), "edge=" + edge);
        }
        var emptyGif = new byte[]{'G', 'I', 'F', '8', '9', 'a', 1, 0, 1, 0, 0, 0, 0, 0x3b};
        assertThrows(IllegalArgumentException.class, () -> RasterImages.decode(emptyGif));
    }

    private static byte[] png(int width, int height, int bitDepth, int colorType, byte[] scanlines) throws IOException {
        var out = new ByteArrayOutputStream();
        out.write(new byte[]{(byte) 0x89, 'P', 'N', 'G', 0x0d, 0x0a, 0x1a, 0x0a});
        var ihdr = new ByteArrayOutputStream();
        var dos = new DataOutputStream(ihdr);
        dos.writeInt(width);
        dos.writeInt(height);
        dos.writeByte(bitDepth);
        dos.writeByte(colorType);
        dos.writeByte(0);
        dos.writeByte(0);
        dos.writeByte(0);
        writePngChunk(out, "IHDR", ihdr.toByteArray());
        var idat = new ByteArrayOutputStream();
        try (var def = new DeflaterOutputStream(idat)) {
            def.write(scanlines);
        }
        writePngChunk(out, "IDAT", idat.toByteArray());
        writePngChunk(out, "IEND", new byte[0]);
        return out.toByteArray();
    }

    private static void writePngChunk(ByteArrayOutputStream out, String type, byte[] data) throws IOException {
        var dos = new DataOutputStream(out);
        dos.writeInt(data.length);
        var typeBytes = type.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        out.write(typeBytes);
        out.write(data);
        var crc = new CRC32();
        crc.update(typeBytes);
        crc.update(data);
        dos.writeInt((int) crc.getValue());
    }

    private static void writeInt32Le(ByteArrayOutputStream out, int value) {
        out.write(value & 0xff);
        out.write((value >>> 8) & 0xff);
        out.write((value >>> 16) & 0xff);
        out.write((value >>> 24) & 0xff);
    }

    private static void writeU16Le(ByteArrayOutputStream out, int value) {
        out.write(value & 0xff);
        out.write((value >>> 8) & 0xff);
    }
}
