package org.skaldpdf.image;

import org.junit.jupiter.api.Test;
import org.skaldpdf.codec.RasterImages;

import java.io.ByteArrayOutputStream;
import java.nio.ReadOnlyBufferException;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ImageSafetyTest {
    @Test
    void rejectsUnknownBytesBeforeDecoding() {
        var error = assertThrows(IllegalArgumentException.class,
            () -> RasterImages.decode(new byte[] {1, 2, 3, 4, 5, 6, 7, 8}));
        assertTrue(error.getMessage().contains("Unsupported"));
    }

    @Test
    void rejectsDeclaredPixelCountsBeforeImageIoAllocates() {
        var png = new byte[24];
        png[0] = (byte) 0x89;
        png[1] = 0x50;
        png[2] = 0x4e;
        png[3] = 0x47;
        png[4] = 0x0d;
        png[5] = 0x0a;
        png[6] = 0x1a;
        png[7] = 0x0a;
        png[16] = 0x00;
        png[17] = 0x01;
        png[18] = (byte) 0x86;
        png[19] = (byte) 0xa0;
        png[20] = 0x00;
        png[21] = 0x00;
        png[22] = 0x27;
        png[23] = 0x10;
        var error = assertThrows(IllegalArgumentException.class, () -> RasterImages.decode(png));
        assertTrue(error.getMessage().toLowerCase().contains("dimension"));
    }

    @Test
    void rejectsOversizedEncodedPayloads() {
        var bytes = new byte[32 * 1024 * 1024 + 1];
        bytes[0] = (byte) 0xff;
        bytes[1] = (byte) 0xd8;
        assertThrows(IllegalArgumentException.class, () -> RasterImages.decode(bytes));
    }

    @Test
    void readOnlyImageViewsMatchSamplesWithoutExposingMutableBackingArrays() throws Exception {
        var rgb = new byte[] {10, 20, 30, 40, 50, 60};
        var alpha = new byte[] {100, (byte) 200};
        var opaque = ImageData.fromRgb(2, 1, rgb);
        var translucent = ImageData.fromRgb(2, 1, rgb, alpha);

        assertFalse(opaque.hasAlpha());
        assertNull(opaque.alphaBuffer());
        assertEquals(rgb.length, opaque.sampleLength());
        assertTrue(opaque.sampleBuffer().isReadOnly());
        assertThrows(ReadOnlyBufferException.class, () -> opaque.sampleBuffer().put(0, (byte) 99));

        assertTrue(translucent.hasAlpha());
        assertTrue(translucent.alphaBuffer().isReadOnly());
        assertThrows(ReadOnlyBufferException.class, () -> translucent.alphaBuffer().put(0, (byte) 99));
        var written = new ByteArrayOutputStream();
        translucent.writeSamplesTo(written);
        assertArrayEquals(rgb, written.toByteArray());
        assertEquals(100, translucent.alphaBuffer().get(0) & 0xff);
        assertEquals(200, translucent.alphaBuffer().get(1) & 0xff);
    }

    @Test
    void rejectsOverflowingDimensionsWithAlphaAsIllegalArgument() {
        assertThrows(IllegalArgumentException.class,
            () -> ImageData.fromRgb(50_000, 50_000, new byte[0], new byte[0]));
    }
}
