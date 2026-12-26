package org.skaldpdf.codec;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.skaldpdf.image.ImageData;
import org.skaldpdf.image.JpegXlCodecs;

class JpegXlEncodingTest {
    @BeforeAll
    static void codec() {
        if ("1".equals(System.getenv("SKALD_REQUIRE_JXL_TESTS")))
            assertTrue(NativeImages.jpegXlEncodingAvailable());
        assumeTrue(NativeImages.jpegXlEncodingAvailable());
    }

    @Test
    void preservesExactRgbAndGraySamples() {
        for (var input :
                new ImageData[] {
                    ImageData.fromRgb(2, 2, new byte[] {-1, 0, 0, 0, -1, 0, 0, 0, -1, -1, -1, -1}),
                    ImageData.fromGray(2, 2, new byte[] {0, 32, -128, -1})
                }) {
            var encoded = NativeImages.jpegXlEncode(input, JpegXlOptions.lossless());
            assertTrue(encoded.jpegXl());
            var decoded = JpegXlCodecs.decode(encoded.samples());
            assertEquals(input.components(), decoded.components());
            assertArrayEquals(input.samples(), decoded.samples());
        }
    }

    @Test
    void encodesLossyGrayWithoutConvertingToRgb() {
        var input =
                ImageData.fromGray(
                        4,
                        4,
                        new byte[] {
                            0, 16, 32, 48, 64, 80, 96, 112, -128, -112, -96, -80, -64, -48, -32, -1
                        });
        var encoded = NativeImages.jpegXlEncode(input, JpegXlOptions.photos());
        assertEquals(1, JpegXlCodecs.decode(encoded.samples()).components());
    }

    @Test
    void validatesQualityAndEffort() {
        assertThrows(IllegalArgumentException.class, () -> new JpegXlOptions(Float.NaN, 7));
        assertThrows(IllegalArgumentException.class, () -> new JpegXlOptions(-1, 7));
        assertThrows(IllegalArgumentException.class, () -> new JpegXlOptions(1, 10));
    }

    @Test
    void rejectsOrientationTransformsInExperimentalPdfPath() throws Exception {
        var image = new java.awt.image.BufferedImage(64, 32, java.awt.image.BufferedImage.TYPE_INT_RGB);
        var jpeg = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(image, "jpeg", jpeg);
        var base = jpeg.toByteArray();
        for (int orientation : new int[] {3, 6}) {
            var withExif = insertExifOrientation(base, orientation);
            var source = ImageData.fromJpeg(withExif);
            assertThrows(
                    IllegalArgumentException.class,
                    () -> NativeImages.jpegXlEncode(source, JpegXlOptions.lossless()),
                    "orientation=" + orientation);
        }
    }

    private static byte[] insertExifOrientation(byte[] jpeg, int orientation) {
        var exif =
                new byte[] {
                    'E', 'x', 'i', 'f', 0, 0,
                    'M', 'M', 0, 42, 0, 0, 0, 8,
                    0, 1,
                    0x01, 0x12, 0x00, 0x03, 0, 0, 0, 1, 0, (byte) orientation, 0, 0,
                    0, 0, 0, 0
                };
        var out = new java.io.ByteArrayOutputStream(jpeg.length + exif.length + 4);
        out.write(jpeg, 0, 2);
        out.write(0xff);
        out.write(0xe1);
        var length = exif.length + 2;
        out.write((length >>> 8) & 0xff);
        out.write(length & 0xff);
        out.writeBytes(exif);
        out.write(jpeg, 2, jpeg.length - 2);
        return out.toByteArray();
    }
}
