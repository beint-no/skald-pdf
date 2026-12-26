package org.skaldpdf.pdf;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.skaldpdf.colors.ColorConstants;
import org.skaldpdf.event.AbstractPdfDocumentEvent;
import org.skaldpdf.event.AbstractPdfDocumentEventHandler;
import org.skaldpdf.event.PdfDocumentEvent;
import org.skaldpdf.fonts.SkaldSans;
import org.skaldpdf.geom.PageSize;
import org.skaldpdf.image.ImageData;
import org.skaldpdf.pdf.extgstate.PdfExtGState;
import org.xml.sax.InputSource;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.ByteArrayOutputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CoreHardeningTest {
    @Test
    void doesNotAllocateOrphanContentStreamWhenImportingUnmodifiedPages() {
        var source = new ByteArrayOutputStream();
        try (var doc = new PdfDocument(new PdfWriter(source))) {
            doc.addNewPage(PageSize.A4).append("0 0 100 100 re f\n");
            doc.addNewPage(PageSize.A4).append("10 10 50 50 re f\n");
        }
        var merged = new ByteArrayOutputStream();
        try (var reader = new PdfReader(source.toByteArray());
             var input = new PdfDocument(reader);
             var output = new PdfDocument(new PdfWriter(merged))) {
            output.copyPagesFrom(input, 1, 2);
        }
        var parser = new NativePdfParser(merged.toByteArray());
        // Collect all indirect object numbers referenced from trailer and verify no extra unreferenced Flate streams exist.
        var referenced = new java.util.HashSet<Integer>();
        var pending = new java.util.ArrayDeque<CosValue>();
        pending.add(parser.trailer());
        while (!pending.isEmpty()) {
            var value = pending.removeLast();
            if (value instanceof CosValue.CosReference ref) {
                if (referenced.add(ref.objectNumber())) {
                    pending.add(parser.resolve(ref));
                }
            } else if (value instanceof CosValue.CosArray array) {
                pending.addAll(array.values());
            } else if (value instanceof CosValue.CosDictionary dict) {
                pending.addAll(dict.values().values());
            } else if (value instanceof CosValue.CosStream stream) {
                pending.addAll(stream.dictionary().values().values());
            }
        }
        // Every object number 1..Size-1 except the xref stream itself and ObjStm containers should be reachable.
        var size = Integer.parseInt(((CosValue.CosNumber) parser.trailer().get("Size")).lexicalValue());
        var orphanStreams = 0;
        for (int obj = 1; obj < size; obj++) {
            if (referenced.contains(obj)) {
                continue;
            }
            var resolved = parser.resolve(new CosValue.CosReference(obj, 0));
            if (resolved instanceof CosValue.CosStream stream) {
                var type = stream.dictionary().get("Type");
                if (!(type instanceof CosValue.CosName name
                    && (name.value().equals("XRef") || name.value().equals("ObjStm")))) {
                    orphanStreams++;
                }
            }
        }
        assertEquals(0, orphanStreams, "Unmodified imported pages must not allocate orphan content streams");
    }

    @Test
    void stripsIllegalXmlControlCharactersFromXmpMetadata() throws Exception {
        var output = new ByteArrayOutputStream();
        try (var doc = new PdfDocument(new PdfWriter(output))) {
            doc.getDocumentInfo()
                .setTitle("Invoice\u0000 #1\u0007\t\n<A & B>")
                .setAuthor("Alice\u000B\u000C\u001F")
                .setSubject("Sub\u0001ject")
                .setKeywords("k1\u0002, k2");
            doc.addNewPage(PageSize.A4);
        }
        var parser = new NativePdfParser(output.toByteArray());
        var catalog = (CosValue.CosDictionary) parser.resolve(parser.catalogReference());
        var metadata = (CosValue.CosStream) parser.resolve(catalog.get("Metadata"));
        var xmp = new String(parser.decodedStream(metadata, "XMP"), StandardCharsets.UTF_8);

        // Must parse cleanly as strict XML 1.0 without throwing SAXParseException.
        var factory = DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(true);
        var xmlDoc = factory.newDocumentBuilder().parse(new InputSource(new StringReader(xmp)));
        assertEquals("xmpmeta", xmlDoc.getDocumentElement().getLocalName());
        assertTrue(xmp.contains("Invoice #1\t\n&lt;A &amp; B&gt;"), xmp);
        assertTrue(xmp.contains(">Alice<"), xmp);
        assertTrue(xmp.contains(">Subject<"), xmp);
        assertTrue(xmp.contains(">k1, k2<"), xmp);
    }

    @Test
    void scansByteRangeDirectlyAndGuardsAgainstOverflowingNumbers() {
        assertTrue(NativePdfParser.containsSealedSignature(
            "prefix /ByteRange [0 100 200 300] suffix".getBytes(StandardCharsets.ISO_8859_1)));
        assertTrue(NativePdfParser.containsSealedSignature(
            "/ByteRange\r\n[\t0\n10\r\n20\t30 ]".getBytes(StandardCharsets.ISO_8859_1)));
        assertFalse(NativePdfParser.containsSealedSignature(
            "/ByteRange [0 0000000000 0000000000 0000000000]".getBytes(StandardCharsets.ISO_8859_1)));
        assertFalse(NativePdfParser.containsSealedSignature(
            "/ByteRange [0 999999999999999999999999999 0 999999999999999999999999999]"
                .getBytes(StandardCharsets.ISO_8859_1)));
    }

    @Test
    void skipsInflateWhenFlateStreamAlreadyDeclaresMaximumDeflateLevelHint() {
        var minimal = minimalPdf(0, "[0 0 600 800]", "[0 0 600 800]");
        var parser = new NativePdfParser(minimal);
        // Header 0x78 0xDA has FLEVEL=3 (valid zlib header checksum: (0x78 << 8 | 0xDA) % 31 == 0)
        // followed by arbitrary bytes that would fail inflate if inflate were mistakenly called first.
        var payload = new byte[300];
        payload[0] = 0x78;
        payload[1] = (byte) 0xDA;
        var stream = new CosValue.CosStream(
            new CosValue.CosDictionary(Map.of("Filter", new CosValue.CosName("FlateDecode"))),
            payload);
        assertSame(stream, parser.compressStreamLosslessly(stream, 9));
    }

    @Test
    void normalizesInvertedMediaAndCropBoxCoordinates() {
        var pdf = minimalPdf(0, "[595 842 0 0]", "[550 720 50 20]");
        try (var doc = new PdfDocument(new PdfReader(pdf))) {
            var page = doc.getPage(1);
            assertEquals(595f, page.getPageSize().getWidth(), 0.01f);
            assertEquals(842f, page.getPageSize().getHeight(), 0.01f);
            var crop = page.getCropBox();
            assertEquals(50f, crop.getLeft(), 0.01f);
            assertEquals(20f, crop.getBottom(), 0.01f);
            assertEquals(500f, crop.getWidth(), 0.01f);
            assertEquals(700f, crop.getHeight(), 0.01f);
        }
    }

    @Test
    void wrapsHugeStartXrefOverflowAsIllegalArgumentException() {
        var malformed = "%PDF-1.7\nstartxref\n999999999999999\n%%EOF\n".getBytes(StandardCharsets.US_ASCII);
        assertThrows(IllegalArgumentException.class, () -> new NativePdfParser(malformed));
    }

    @Test
    void visualCropBoxReflectsPageRotation() {
        // MediaBox [0 0 600 800], CropBox [50 20 550 720] -> left=50, bottom=20, width=500, height=700.
        try (var doc = new PdfDocument(new PdfReader(minimalPdf(0, "[0 0 600 800]", "[50 20 550 720]")))) {
            var box = doc.getPage(1).visualCropBox();
            assertEquals(50f, box.getLeft(), 0.01f);
            assertEquals(20f, box.getBottom(), 0.01f);
            assertEquals(500f, box.getWidth(), 0.01f);
            assertEquals(700f, box.getHeight(), 0.01f);
        }
        try (var doc = new PdfDocument(new PdfReader(minimalPdf(90, "[0 0 600 800]", "[50 20 550 720]")))) {
            var box = doc.getPage(1).visualCropBox();
            assertEquals(20f, box.getLeft(), 0.01f);
            assertEquals(50f, box.getBottom(), 0.01f);
            assertEquals(700f, box.getWidth(), 0.01f);
            assertEquals(500f, box.getHeight(), 0.01f);
        }
        try (var doc = new PdfDocument(new PdfReader(minimalPdf(180, "[0 0 600 800]", "[50 20 550 720]")))) {
            var box = doc.getPage(1).visualCropBox();
            assertEquals(50f, box.getLeft(), 0.01f);
            assertEquals(80f, box.getBottom(), 0.01f);
            assertEquals(500f, box.getWidth(), 0.01f);
            assertEquals(700f, box.getHeight(), 0.01f);
        }
        try (var doc = new PdfDocument(new PdfReader(minimalPdf(270, "[0 0 600 800]", "[50 20 550 720]")))) {
            var box = doc.getPage(1).visualCropBox();
            assertEquals(80f, box.getLeft(), 0.01f);
            assertEquals(50f, box.getBottom(), 0.01f);
            assertEquals(700f, box.getWidth(), 0.01f);
            assertEquals(500f, box.getHeight(), 0.01f);
        }
    }

    @Test
    void pdfReaderDefensivelyCopiesCallerByteArrayOnce() {
        var bytes = minimalPdf(0, "[0 0 600 800]", "[0 0 600 800]");
        try (var reader = new PdfReader(bytes)) {
            bytes[0] = 'X';
            try (var doc = new PdfDocument(reader)) {
                assertEquals(1, doc.getNumberOfPages());
            }
        }
    }

    @Test
    void readsTheCurrentRevisionOfAnObjectSupersededInItsObjectStream() {
        var original = new ByteArrayOutputStream();
        try (var doc = new PdfDocument(new PdfWriter(original))) {
            doc.addNewPage(PageSize.A4);
            doc.addNewPage(PageSize.A4);
        }
        var parser = new NativePdfParser(original.toByteArray());
        var number = parser.pages().get(1).reference().objectNumber();
        // Resolving the first page unpacks the object stream that still holds the old second page.
        var update = number + " 0 obj\n<< /Type /Page /MediaBox [0 0 300 400] /Resources << >> >>\nendobj\n";
        var trailer = "xref\n" + number + " 1\n" + String.format("%010d 00000 n \n", original.size())
            + "trailer\n<< /Size " + (parser.maximumObjectNumber() + 1)
            + " /Root " + parser.catalogReference().objectNumber() + " 0 R /Prev " + parser.startXref()
            + " >>\nstartxref\n" + (original.size() + update.length()) + "\n%%EOF\n";
        original.writeBytes((update + trailer).getBytes(StandardCharsets.US_ASCII));

        var pages = new NativePdfParser(original.toByteArray()).pages();
        assertEquals(PageSize.A4.getWidth(), pages.get(0).pageSize().getWidth(), 0.01f);
        assertEquals(300f, pages.get(1).pageSize().getWidth(), 0.01f);
    }

    @Test
    void importsLongReferenceChainsWithoutExhaustingTheStack() {
        var length = 20_000;
        var pdf = new StringBuilder("%PDF-1.7\n");
        var offsets = new ArrayList<Integer>();
        var bodies = new ArrayList<>(List.of(
            "<< /Type /Catalog /Pages 2 0 R /Outlines 4 0 R >>",
            "<< /Type /Pages /Count 1 /Kids [3 0 R] >>",
            "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 9 9] /Resources << >> /PieceInfo 4 0 R >>"));
        for (int index = 0; index < length; index++) {
            bodies.add("<< /Index " + index + (index + 1 < length ? " /Next " + (5 + index) + " 0 R" : "") + " >>");
        }
        for (int index = 0; index < bodies.size(); index++) {
            offsets.add(pdf.length());
            pdf.append(index + 1).append(" 0 obj\n").append(bodies.get(index)).append("\nendobj\n");
        }
        var xref = pdf.length();
        pdf.append("xref\n1 ").append(bodies.size()).append('\n');
        offsets.forEach(offset -> pdf.append(String.format("%010d 00000 n \n", offset)));
        pdf.append("trailer\n<< /Size ").append(bodies.size() + 1).append(" /Root 1 0 R >>\nstartxref\n")
            .append(xref).append("\n%%EOF\n");
        var source = pdf.toString().getBytes(StandardCharsets.US_ASCII);

        var copied = new ByteArrayOutputStream();
        try (var input = new PdfDocument(new PdfReader(source)); var output = new PdfDocument(new PdfWriter(copied))) {
            output.copyPagesFrom(input, 1, 1);
        }
        var canonical = new ByteArrayOutputStream();
        try (var document = new PdfDocument(new PdfReader(source), new PdfWriter(canonical))) {
            document.compressImportedStreamsLosslessly();
        }
        for (var result : List.of(copied, canonical)) {
            var parser = new NativePdfParser(result.toByteArray());
            var next = parser.pages().getFirst().dictionary().get("PieceInfo");
            for (int index = 0; index < length; index++) {
                var item = (CosValue.CosDictionary) parser.resolve(next);
                assertEquals(new CosValue.CosNumber(Integer.toString(index)), item.get("Index"));
                next = item.get("Next");
            }
            assertNull(next);
        }
    }

    @Test
    void assignsDistinctResourceNamesWhenStampingMultipleResourcesOntoImportedPages() {
        var source = new ByteArrayOutputStream();
        try (var doc = new PdfDocument(new PdfWriter(source))) {
            var page = doc.addNewPage(PageSize.A4);
            page.appendGeneratedText(SkaldSans.regular(), 12f, ColorConstants.BLACK, "Original", 40, 700, 40, 0);
            ImageData.fromGray(1, 1, new byte[] {10}).drawOn(doc, page, 10, 10, 10, 10);
            page.registerOpacity(0.5f);
            page.registerAxialShading(0, 0, 10, 10, ColorConstants.BLACK, ColorConstants.WHITE);
        }
        var stamped = new ByteArrayOutputStream();
        try (var doc = new PdfDocument(new PdfReader(source.toByteArray()), new PdfWriter(stamped))) {
            var page = doc.getPage(1);
            page.appendGeneratedText(SkaldSans.regular(), 12f, ColorConstants.BLACK, "StampRegular", 40, 620, 60, 0);
            page.appendGeneratedText(SkaldSans.bold(), 12f, ColorConstants.BLACK, "StampBold", 40, 600, 60, 0);
            var im1 = page.registerImage(ImageData.fromGray(1, 1, new byte[] {20}));
            var im2 = page.registerImage(ImageData.fromGray(1, 1, new byte[] {30}));
            assertFalse(im1.equals(im2), "Stamped images must not collide: " + im1 + " vs " + im2);
            var gs1 = page.registerOpacity(0.25f);
            var gs2 = page.registerOpacity(0.75f);
            assertFalse(gs1.equals(gs2), "Stamped opacities must not collide: " + gs1 + " vs " + gs2);
            var sh1 = page.registerAxialShading(0, 0, 5, 5, ColorConstants.BLACK, ColorConstants.GRAY);
            var sh2 = page.registerAxialShading(5, 5, 10, 10, ColorConstants.GRAY, ColorConstants.WHITE);
            assertFalse(sh1.equals(sh2), "Stamped shadings must not collide: " + sh1 + " vs " + sh2);
        }
        var extracted = PdfText.extract(stamped.toByteArray());
        assertTrue(extracted.contains("Original"), extracted);
        assertTrue(extracted.contains("StampRegular"), extracted);
        assertTrue(extracted.contains("StampBold"), extracted);
    }

    @Test
    void preservesDeterministicInsertionOrderForPageImageReplacements() {
        var source = new ByteArrayOutputStream();
        try (var doc = new PdfDocument(new PdfWriter(source))) {
            var page = doc.addNewPage(PageSize.A4);
            for (int index = 0; index < 12; index++) {
                ImageData.fromGray(1, 1, new byte[] {(byte) index}).drawOn(doc, page, index * 10, 10, 5, 5);
            }
        }
        try (var doc = new PdfDocument(new PdfReader(source.toByteArray()))) {
            var expectedOrder = List.of(
                "SkIm11", "SkIm2", "SkIm9", "SkIm1", "SkIm12", "SkIm4",
                "SkIm7", "SkIm3", "SkIm10", "SkIm6", "SkIm8", "SkIm5");
            for (var name : expectedOrder) {
                doc.replaceImportedImage(1, name, ImageData.fromGray(1, 1, new byte[] {99}));
            }
            var actualOrder = doc.importedPageImageReplacements().keySet().stream()
                .map(PdfDocument.ImportedImageKey::resourceName)
                .toList();
            assertEquals(expectedOrder, actualOrder);
        }
    }

    @Test
    void closesWriterOnErrorsAndValidatesPathConstructorBeforeOpening(@TempDir Path directory) {
        var path = directory.resolve("never-created.pdf");
        assertThrows(NullPointerException.class, () -> new PdfWriter(path, null));
        assertFalse(Files.exists(path), "Null properties must fail before opening the target file");

        var constructorFlushed = new AtomicBoolean();
        var constructorOut = new FilterOutputStream(new ByteArrayOutputStream()) {
            @Override
            public void flush() throws IOException {
                constructorFlushed.set(true);
                super.flush();
            }
        };
        assertThrows(IllegalArgumentException.class, () -> new PdfDocument(
            new PdfReader("not a pdf".getBytes(StandardCharsets.US_ASCII)),
            new PdfWriter(constructorOut)));
        assertTrue(constructorFlushed.get(), "Writer must be closed if PdfDocument construction fails");

        var eventFlushed = new AtomicBoolean();
        var eventOut = new FilterOutputStream(new ByteArrayOutputStream()) {
            @Override
            public void flush() throws IOException {
                eventFlushed.set(true);
                super.flush();
            }
        };
        assertThrows(IllegalStateException.class, () -> {
            try (var doc = new PdfDocument(new PdfWriter(eventOut))) {
                doc.addNewPage(PageSize.A4);
                doc.addEventHandler(PdfDocumentEvent.END_PAGE, new AbstractPdfDocumentEventHandler() {
                    @Override
                    protected void onAcceptedEvent(AbstractPdfDocumentEvent event) {
                        throw new IllegalStateException("handler failure");
                    }
                });
            }
        });
        assertTrue(eventFlushed.get(), "Writer must be closed even when an END_PAGE handler throws");
    }

    @Test
    void rejectsNonFiniteOpacity() {
        assertThrows(IllegalArgumentException.class, () -> new PdfExtGState().setFillOpacity(Float.NaN));
        assertThrows(IllegalArgumentException.class, () -> new PdfExtGState().setFillOpacity(Float.POSITIVE_INFINITY));
    }

    private static byte[] minimalPdf(int rotate, String mediaBox, String cropBox) {
        var out = new StringBuilder();
        out.append("%PDF-1.7\n");
        var offsets = new int[4];
        offsets[1] = out.length();
        out.append("1 0 obj\n<< /Type /Catalog /Pages 2 0 R >>\nendobj\n");
        offsets[2] = out.length();
        out.append("2 0 obj\n<< /Type /Pages /Count 1 /Kids [3 0 R] >>\nendobj\n");
        offsets[3] = out.length();
        out.append("3 0 obj\n<< /Type /Page /Parent 2 0 R /MediaBox ").append(mediaBox)
            .append(" /CropBox ").append(cropBox)
            .append(" /Rotate ").append(rotate)
            .append(" /Resources << >> >>\nendobj\n");
        var xref = out.length();
        out.append("xref\n0 4\n0000000000 65535 f \n");
        for (int i = 1; i <= 3; i++) {
            out.append(String.format("%010d 00000 n \n", offsets[i]));
        }
        out.append("trailer\n<< /Size 4 /Root 1 0 R >>\nstartxref\n").append(xref).append("\n%%EOF\n");
        return out.toString().getBytes(StandardCharsets.US_ASCII);
    }
}
