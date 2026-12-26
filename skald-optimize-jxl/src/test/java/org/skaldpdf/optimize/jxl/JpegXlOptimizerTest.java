package org.skaldpdf.optimize.jxl;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.skaldpdf.codec.JpegXlOptions;
import org.skaldpdf.codec.NativeImages;
import org.skaldpdf.codec.RasterImages;
import org.skaldpdf.geom.PageSize;
import org.skaldpdf.image.ImageData;
import org.skaldpdf.image.JpegXlCodecs;
import org.skaldpdf.optimize.OptimizeOptions;
import org.skaldpdf.optimize.PdfOptimizer;
import org.skaldpdf.pdf.*;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

class JpegXlOptimizerTest {
    @BeforeAll
    static void requireCodec() {
        if ("1".equals(System.getenv("SKALD_REQUIRE_JXL_TESTS")))
            assertTrue(NativeImages.jpegXlEncodingAvailable());
        assumeTrue(NativeImages.jpegXlEncodingAvailable());
    }

    static ImageData pixels(int width, int height) {
        var rgb = new byte[width * height * 3];
        for (int y = 0; y < height; y++)
            for (int x = 0; x < width; x++) {
                var i = (y * width + x) * 3;
                rgb[i] = (byte) (x * 255 / width);
                rgb[i + 1] = (byte) (y * 255 / height);
                rgb[i + 2] = (byte) ((x + y) % 256);
            }
        return ImageData.fromRgb(width, height, rgb);
    }

    static byte[] pdf(ImageData image, boolean experimental) {
        return pdf(image, experimental, Compression.BALANCED);
    }

    static byte[] pdf(ImageData image, boolean experimental, Compression compression) {
        var output = new ByteArrayOutputStream();
        var writer = new PdfWriter(output, new WriterProperties(compression));
        if (experimental) writer = writer.withExperimentalJpegXl();
        try (var document = new PdfDocument(writer)) {
            var page = document.addNewPage(new PageSize(160, 120));
            image.drawOn(document, page, 0, 0, 160, 120);
        }
        return output.toByteArray();
    }

    static OptimizeOptions options() {
        return OptimizeOptions.builder()
                .experimentalJpegXl(true)
                .minimumSavingsBytes(1)
                .minimumSavingsPercent(0)
                .minimumLosslessBytes(0)
                .removeTrueTypeHinting(false)
                .removeUnusedGlyphs(false)
                .downsampleAbovePixelsPerInch(0)
                .build();
    }

    @Test
    void requiresExplicitOptIn() {
        var encoded = NativeImages.jpegXlEncode(pixels(8, 8), JpegXlOptions.lossless());
        assertThrows(IllegalArgumentException.class, () -> pdf(encoded, false));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        PdfOptimizer.recompress(
                                pdf(pixels(8, 8), false),
                                OptimizeOptions.attachments(),
                                new JpegXlImageRecompressor()));
    }

    @Test
    void rewritesAnUploadedJpegAndKeepsExactReconstruction(@TempDir Path directory)
            throws Exception {
        var jpeg = RasterImages.asJpeg(pixels(256, 192), 0.9f);
        var source = pdf(jpeg, false);
        var output = PdfOptimizer.recompress(source, options(), new JpegXlImageRecompressor());
        assertTrue(output.length < source.length);
        try (var document = new PdfDocument(new PdfReader(output))) {
            var image = document.importedImages().getFirst();
            assertTrue(image.jpegXl());
            assertTrue(image.decode().isPresent());
            var jxl = directory.resolve("image.jxl");
            var reconstructed = directory.resolve("image.jpg");
            Files.write(jxl, image.encodedBytes());
            var process =
                    new ProcessBuilder("djxl", jxl.toString(), reconstructed.toString())
                            .redirectErrorStream(true)
                            .start();
            var log = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertEquals(0, process.waitFor(), log);
            assertArrayEquals(jpeg.samples(), Files.readAllBytes(reconstructed));
        }
        assertArrayEquals(
                output, PdfOptimizer.recompress(output, options(), new JpegXlImageRecompressor()));
    }

    @Test
    void roundTripsLosslessRgbGrayAndExternalSoftMask() {
        for (var image :
                new ImageData[] {
                    pixels(128, 128), ImageData.fromGray(128, 128, new byte[128 * 128])
                }) {
            var encoded = NativeImages.jpegXlEncode(image, JpegXlOptions.lossless());
            var output = pdf(encoded, true);
            try (var document = new PdfDocument(new PdfReader(output))) {
                assertArrayEquals(
                        image.samples(),
                        document.importedImages().getFirst().decode().orElseThrow().samples());
            }
        }
        var rgb = pixels(128, 128);
        var alpha = new byte[128 * 128];
        Arrays.fill(alpha, (byte) 128);
        var source =
                pdf(ImageData.fromRgb(128, 128, rgb.samples(), alpha), false, Compression.NONE);
        var output = PdfOptimizer.recompress(source, options(), new JpegXlImageRecompressor());
        try (var document = new PdfDocument(new PdfReader(output))) {
            var image = document.importedImages().getFirst();
            assertTrue(image.jpegXl());
            assertArrayEquals(
                    alpha,
                    image.withResampledSoftMask()
                            .orElseThrow()
                            .decodeSoftMask()
                            .orElseThrow()
                            .samples());
        }
    }

    @Test
    void resizesRawSamplesAndTheirMaskTogether() {
        var rgb = pixels(512, 512);
        var alpha = new byte[512 * 512];
        Arrays.fill(alpha, (byte) 128);
        var source =
                pdf(ImageData.fromRgb(512, 512, rgb.samples(), alpha), false, Compression.NONE);
        var options =
                OptimizeOptions.builder()
                        .experimentalJpegXl(true)
                        .maxEdge(128)
                        .downsampleAbovePixelsPerInch(100)
                        .downsampleToPixelsPerInch(72)
                        .minimumLosslessBytes(0)
                        .minimumSavingsBytes(1)
                        .minimumSavingsPercent(0)
                        .build();
        var output = PdfOptimizer.recompress(source, options, new JpegXlImageRecompressor());
        try (var document = new PdfDocument(new PdfReader(output))) {
            var image = document.importedImages().getFirst();
            assertTrue(image.jpegXl());
            assertEquals(128, image.width());
            assertEquals(128, image.height());
            var mask = image.withResampledSoftMask().orElseThrow().decodeSoftMask().orElseThrow();
            assertEquals(128, mask.width());
            assertEquals(128, mask.height());
            for (var value : mask.samples()) assertEquals((byte) 128, value);
        }
    }

    @Test
    void independentlyRendersLosslessJxlAndPreservedMask(@TempDir Path directory) throws Exception {
        var source = pixels(128, 128);
        var control = pdf(source, false);
        var encoded = NativeImages.jpegXlEncode(source, JpegXlOptions.lossless());
        var input = directory.resolve("input.pdf");
        var normalized = directory.resolve("normalized.pdf");
        Files.write(input, pdf(encoded, true));
        var process =
                new ProcessBuilder(
                                "python3",
                                "scripts/verify-jxl.py",
                                input.toString(),
                                normalized.toString())
                        .redirectErrorStream(true)
                        .start();
        var log = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, process.waitFor(), log);
        try (var actual = org.apache.pdfbox.Loader.loadPDF(normalized.toFile());
                var expected = org.apache.pdfbox.Loader.loadPDF(control)) {
            var a = new org.apache.pdfbox.rendering.PDFRenderer(actual).renderImage(0);
            var b = new org.apache.pdfbox.rendering.PDFRenderer(expected).renderImage(0);
            assertArrayEquals(
                    b.getRGB(0, 0, 160, 120, null, 0, 160), a.getRGB(0, 0, 160, 120, null, 0, 160));
        }
    }

    @Test
    void combinesBrotliAndJxlWithoutChangingLosslessPixels(@TempDir Path directory)
            throws Exception {
        assumeTrue(Compression.BROTLI_BALANCED.available());
        var source = pixels(128, 128);
        var encoded = NativeImages.jpegXlEncode(source, JpegXlOptions.lossless());
        var output = new ByteArrayOutputStream();
        try (var document =
                new PdfDocument(
                        new PdfWriter(output, new WriterProperties(Compression.BROTLI_BALANCED))
                                .withExperimentalJpegXl())) {
            encoded.drawOn(document, document.addNewPage(new PageSize(160, 120)), 0, 0, 160, 120);
        }
        var input = directory.resolve("combined.pdf");
        var normalized = directory.resolve("normalized.pdf");
        Files.write(input, output.toByteArray());
        var process =
                new ProcessBuilder(
                                "python3",
                                "scripts/verify-jxl.py",
                                input.toString(),
                                normalized.toString())
                        .redirectErrorStream(true)
                        .start();
        var log = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, process.waitFor(), log);
        try (var actual = org.apache.pdfbox.Loader.loadPDF(normalized.toFile());
                var expected = org.apache.pdfbox.Loader.loadPDF(pdf(source, false))) {
            var a = new org.apache.pdfbox.rendering.PDFRenderer(actual).renderImage(0);
            var b = new org.apache.pdfbox.rendering.PDFRenderer(expected).renderImage(0);
            assertArrayEquals(
                    b.getRGB(0, 0, 160, 120, null, 0, 160), a.getRGB(0, 0, 160, 120, null, 0, 160));
        }
    }

    @Test
    void rejectsLowLevelIccReplacementInsteadOfEmittingAnUnsupportedColorContract()
            throws Exception {
        var pixels = pixels(128, 128);
        var source = new ByteArrayOutputStream();
        try (var document = org.apache.pdfbox.Loader.loadPDF(pdf(pixels, false))) {
            var resources = document.getPage(0).getResources();
            var image =
                    (org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject)
                            resources.getXObject(resources.getXObjectNames().iterator().next());
            var profile = new org.apache.pdfbox.pdmodel.graphics.color.PDICCBased(document);
            profile.getPDStream().getCOSObject().setInt(org.apache.pdfbox.cos.COSName.N, 3);
            try (var output = profile.getPDStream().createOutputStream()) {
                output.write(
                        java.awt.color.ICC_Profile.getInstance(java.awt.color.ColorSpace.CS_sRGB)
                                .getData());
            }
            image.setColorSpace(profile);
            document.save(source);
        }
        var encoded = NativeImages.jpegXlEncode(pixels, JpegXlOptions.lossless());
        assertThrows(
                IllegalArgumentException.class,
                () -> {
                    try (var document =
                            new PdfDocument(
                                    new PdfReader(source.toByteArray()),
                                    new PdfWriter(
                                                    new ByteArrayOutputStream(),
                                                    WriterProperties.defaults())
                                            .withExperimentalJpegXl())) {
                        document.replaceImportedImage(
                                document.importedImages().getFirst(), encoded);
                    }
                });
    }

    @Test
    void optimizesUploadedRastersWithExplicitLossyQuality() {
        var pixels = pixels(256, 192);
        var source = pdf(pixels, false, Compression.NONE);
        for (var quality : new JpegXlOptions[] {JpegXlOptions.photos(), JpegXlOptions.compact()}) {
            var output = PdfOptimizer.recompress(source, options(),
                new JpegXlImageRecompressor(JpegXlOptions.lossless(), quality));
            assertTrue(output.length < source.length);
            try (var document = new PdfDocument(new PdfReader(output))) {
                var image = document.importedImages().getFirst();
                assertTrue(image.jpegXl());
                var decoded = image.decode().orElseThrow();
                assertEquals(pixels.width(), decoded.width());
                assertEquals(pixels.height(), decoded.height());
                assertFalse(Arrays.equals(pixels.samples(), decoded.samples()),
                    "Positive perceptual distance must exercise lossy encoding on this fixture");
            }
        }
    }

    @Test
    void preservesJpegsWithEmbeddedIccProfilesEvenWhenResizing() {
        var rgb = new byte[512 * 512 * 3];
        for (int i = 0; i < rgb.length; i += 3) {
            rgb[i] = (byte) 200;
            rgb[i + 1] = (byte) 100;
            rgb[i + 2] = (byte) 50;
        }
        var jpeg = RasterImages.asJpeg(ImageData.fromRgb(512, 512, rgb), 0.95f).samples();
        var profile = java.awt.color.ICC_Profile.getInstance(java.awt.color.ColorSpace.CS_LINEAR_RGB).getData();
        var iccJpeg = injectIccProfile(jpeg, profile);
        var source = pdf(ImageData.fromJpeg(iccJpeg), false);
        var resizeOptions = OptimizeOptions.builder()
                .experimentalJpegXl(true)
                .maxEdge(256)
                .downsampleAbovePixelsPerInch(0)
                .minimumSavingsBytes(1)
                .minimumSavingsPercent(0)
                .build();

        var output = PdfOptimizer.recompress(source, resizeOptions, new JpegXlImageRecompressor());
        try (var document = new PdfDocument(new PdfReader(output))) {
            var image = document.importedImages().getFirst();
            assertFalse(image.jpegXl(), "JPEG with embedded ICC profile must remain unchanged when resizing");
            assertTrue(image.jpeg());
            assertEquals(512, image.width());
            assertEquals(512, image.height());
        }
    }

    @Test
    void preservesPdfPixelOrientationForExifOrientedJpegs() {
        int width = 512, height = 256;
        var rgb = new byte[width * height * 3];
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                int offset = (y * width + x) * 3;
                if (y < height / 2 && x < width / 2) {
                    rgb[offset] = (byte) 220; rgb[offset + 1] = 20; rgb[offset + 2] = 20;
                } else if (y < height / 2) {
                    rgb[offset] = 20; rgb[offset + 1] = (byte) 220; rgb[offset + 2] = 20;
                } else if (x < width / 2) {
                    rgb[offset] = 20; rgb[offset + 1] = 20; rgb[offset + 2] = (byte) 220;
                } else {
                    rgb[offset] = (byte) 220; rgb[offset + 1] = (byte) 220; rgb[offset + 2] = 20;
                }
            }
        }
        var baseJpeg = RasterImages.asJpeg(ImageData.fromRgb(width, height, rgb), 0.95f).samples();

        // Identity EXIF orientation (1) still encodes reversibly and stays upright.
        for (var littleEndian : new boolean[] {false, true}) {
            var identityPdf = pdf(ImageData.fromJpeg(injectExifOrientation(baseJpeg, 1, littleEndian)), false);
            var out = PdfOptimizer.recompress(identityPdf, options(), new JpegXlImageRecompressor());
            try (var document = new PdfDocument(new PdfReader(out))) {
                var image = document.importedImages().getFirst();
                assertTrue(image.jpegXl());
                var decoded = image.decode().orElseThrow();
                assertEquals(width, decoded.width());
                assertEquals(height, decoded.height());
                assertTrue((decoded.samples()[0] & 0xff) > 150 && (decoded.samples()[1] & 0xff) < 80);
            }
        }

        // Non-identity EXIF orientations (3 = 180°, 6 = 90° CW) must never be rotated or flipped.
        for (var orientation : new int[] {3, 6}) {
            for (var littleEndian : new boolean[] {false, true}) {
                var source = pdf(ImageData.fromJpeg(injectExifOrientation(baseJpeg, orientation, littleEndian)), false);
                var reversibleOut = PdfOptimizer.recompress(source, options(), new JpegXlImageRecompressor());
                try (var document = new PdfDocument(new PdfReader(reversibleOut))) {
                    var image = document.importedImages().getFirst();
                    assertFalse(image.jpegXl(), "Reversible JXL must skip EXIF orientation " + orientation);
                    assertEquals(width, image.width());
                    assertEquals(height, image.height());
                }

                var lossyOut = PdfOptimizer.recompress(source, options(),
                        new JpegXlImageRecompressor(JpegXlOptions.photos(), JpegXlOptions.lossless()));
                try (var document = new PdfDocument(new PdfReader(lossyOut))) {
                    var image = document.importedImages().getFirst();
                    assertTrue(image.jpegXl(), "Lossy JXL should encode upright samples for orientation " + orientation);
                    assertEquals(width, image.width());
                    assertEquals(height, image.height());
                    var decoded = image.decode().orElseThrow();
                    assertEquals(width, decoded.width());
                    assertEquals(height, decoded.height());
                    var samples = decoded.samples();
                    assertTrue((samples[0] & 0xff) > 150 && (samples[1] & 0xff) < 80 && (samples[2] & 0xff) < 80,
                            "Top-left quadrant must stay red for orientation " + orientation);
                }
            }
        }
    }

    private static byte[] injectIccProfile(byte[] jpeg, byte[] profile) {
        var prefix = "ICC_PROFILE\0".getBytes(StandardCharsets.US_ASCII);
        var segmentLength = prefix.length + 2 + profile.length + 2;
        var out = new ByteArrayOutputStream(jpeg.length + segmentLength + 2);
        out.write(jpeg, 0, 2);
        out.write(0xff);
        out.write(0xe2);
        out.write((segmentLength >>> 8) & 0xff);
        out.write(segmentLength & 0xff);
        out.writeBytes(prefix);
        out.write(1);
        out.write(1);
        out.writeBytes(profile);
        out.write(jpeg, 2, jpeg.length - 2);
        return out.toByteArray();
    }

    private static byte[] injectExifOrientation(byte[] jpeg, int orientation, boolean littleEndian) {
        byte[] app1 = littleEndian ? new byte[] {
            (byte) 0xff, (byte) 0xe1, 0x00, 0x22,
            'E', 'x', 'i', 'f', 0x00, 0x00,
            'I', 'I', 0x2a, 0x00, 0x08, 0x00, 0x00, 0x00, 0x01, 0x00,
            0x12, 0x01, 0x03, 0x00, 0x01, 0x00, 0x00, 0x00, (byte) orientation, 0x00, 0x00, 0x00,
            0x00, 0x00, 0x00, 0x00
        } : new byte[] {
            (byte) 0xff, (byte) 0xe1, 0x00, 0x22,
            'E', 'x', 'i', 'f', 0x00, 0x00,
            'M', 'M', 0x00, 0x2a, 0x00, 0x00, 0x00, 0x08, 0x00, 0x01,
            0x01, 0x12, 0x00, 0x03, 0x00, 0x00, 0x00, 0x01, 0x00, (byte) orientation, 0x00, 0x00,
            0x00, 0x00, 0x00, 0x00
        };
        var result = new byte[jpeg.length + app1.length];
        result[0] = jpeg[0];
        result[1] = jpeg[1];
        System.arraycopy(app1, 0, result, 2, app1.length);
        System.arraycopy(jpeg, 2, result, 2 + app1.length, jpeg.length - 2);
        return result;
    }

    @Test
    void qualityDistancesProduceValidatedDifferentBitstreams() {
        var source = pixels(256, 192);
        byte[] previous = new byte[0];
        for (var settings :
                new JpegXlOptions[] {
                    JpegXlOptions.lossless(),
                    JpegXlOptions.highQuality(),
                    JpegXlOptions.photos(),
                    JpegXlOptions.compact()
                }) {
            var encoded = NativeImages.jpegXlEncode(source, settings);
            var decoded = JpegXlCodecs.decode(encoded.samples());
            assertEquals(source.width(), decoded.width());
            assertEquals(source.height(), decoded.height());
            assertFalse(Arrays.equals(previous, encoded.samples()));
            previous = encoded.samples();
            if (settings.distance() == 0) assertArrayEquals(source.samples(), decoded.samples());
            else assertFalse(Arrays.equals(source.samples(), decoded.samples()));
            try {
                Files.createDirectories(Path.of("build/jpeg-xl-pdfs"));
                Files.write(
                        Path.of("build/jpeg-xl-pdfs/distance-" + settings.distance() + ".pdf"),
                        pdf(encoded, true));
            } catch (java.io.IOException failure) {
                throw new java.io.UncheckedIOException(failure);
            }
        }
    }
}
