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

    @Test
    void doesNotResurrectObjectsFreedInLaterClassicOrStreamXrefRevisions() {
        var base = pdfWithNoteObject();
        var baseXref = base.indexOf("xref\n");

        // Classic incremental update frees object 4 -> 4 0 R must resolve to CosNull, not (old)
        var classicFreed = new StringBuilder(base);
        var classicXref = classicFreed.length();
        classicFreed.append("xref\n4 1\n0000000000 00001 f \ntrailer\n<< /Size 5 /Root 1 0 R /Prev ")
            .append(baseXref).append(" >>\nstartxref\n").append(classicXref).append("\n%%EOF\n");
        var classicParser = new NativePdfParser(classicFreed.toString().getBytes(StandardCharsets.US_ASCII));
        assertEquals(new CosValue.CosNull(), classicParser.resolve(new CosValue.CosReference(4, 0)));

        // XRef stream incremental update frees object 4 (type 0) -> 4 0 R must resolve to CosNull
        var streamFreed = new ByteArrayOutputStream();
        streamFreed.writeBytes(base.getBytes(StandardCharsets.US_ASCII));
        var xrefStreamOffset = streamFreed.size();
        streamFreed.writeBytes(("5 0 obj\n<< /Type /XRef /Size 6 /Root 1 0 R /Prev " + baseXref
            + " /W [1 2 1] /Index [4 1] /Length 4 >>\nstream\n").getBytes(StandardCharsets.US_ASCII));
        streamFreed.writeBytes(new byte[] {0, 0, 0, 1});
        streamFreed.writeBytes(("\nendstream\nendobj\nstartxref\n" + xrefStreamOffset + "\n%%EOF\n")
            .getBytes(StandardCharsets.US_ASCII));
        var streamParser = new NativePdfParser(streamFreed.toByteArray());
        assertEquals(new CosValue.CosNull(), streamParser.resolve(new CosValue.CosReference(4, 0)));
    }

    @Test
    void returnsNullForStaleGenerationReferencesAndAllowsHybridXrefStreamToUnhideFreeEntries() {
        var base = pdfWithNoteObject();
        var baseXref = base.indexOf("xref\n");

        // Reusing object 4 at generation 1: stale 4 0 R -> CosNull, active 4 1 R -> (reused)
        var reused = new StringBuilder(base);
        var reusedObjOffset = reused.length();
        reused.append("4 1 obj\n(reused)\nendobj\n");
        var reusedXref = reused.length();
        reused.append("xref\n4 1\n").append(String.format("%010d 00001 n \n", reusedObjOffset))
            .append("trailer\n<< /Size 5 /Root 1 0 R /Prev ").append(baseXref)
            .append(" >>\nstartxref\n").append(reusedXref).append("\n%%EOF\n");
        var reusedParser = new NativePdfParser(reused.toString().getBytes(StandardCharsets.US_ASCII));
        assertEquals(new CosValue.CosNull(), reusedParser.resolve(new CosValue.CosReference(4, 0)));
        var active = (CosValue.CosString) reusedParser.resolve(new CosValue.CosReference(4, 1));
        assertEquals("reused", new String(active.bytes(), StandardCharsets.US_ASCII));

        // Hybrid PDF: classic xref marks object 4 as free to hide it, while /XRefStm defines object 4 as compressed
        var hybrid = new ByteArrayOutputStream();
        hybrid.writeBytes("%PDF-1.7\n".getBytes(StandardCharsets.US_ASCII));
        var hOffsets = new int[7];
        hOffsets[1] = hybrid.size();
        hybrid.writeBytes("1 0 obj\n<< /Type /Catalog /Pages 2 0 R /Note 4 0 R >>\nendobj\n".getBytes(StandardCharsets.US_ASCII));
        hOffsets[2] = hybrid.size();
        hybrid.writeBytes("2 0 obj\n<< /Type /Pages /Count 1 /Kids [3 0 R] >>\nendobj\n".getBytes(StandardCharsets.US_ASCII));
        hOffsets[3] = hybrid.size();
        hybrid.writeBytes("3 0 obj\n<< /Type /Page /Parent 2 0 R /MediaBox [0 0 200 200] >>\nendobj\n".getBytes(StandardCharsets.US_ASCII));
        hOffsets[5] = hybrid.size();
        var objStmData = "4 0 (hidden)";
        hybrid.writeBytes(("5 0 obj\n<< /Type /ObjStm /N 1 /First 4 /Length " + objStmData.length()
            + " >>\nstream\n" + objStmData + "\nendstream\nendobj\n").getBytes(StandardCharsets.US_ASCII));
        hOffsets[6] = hybrid.size();
        hybrid.writeBytes("6 0 obj\n<< /Type /XRef /Size 7 /W [1 2 1] /Index [4 1] /Length 4 >>\nstream\n"
            .getBytes(StandardCharsets.US_ASCII));
        hybrid.writeBytes(new byte[] {2, 0, 5, 0});
        hybrid.writeBytes("\nendstream\nendobj\n".getBytes(StandardCharsets.US_ASCII));
        var hybridXref = hybrid.size();
        hybrid.writeBytes(("xref\n0 6\n0000000000 65535 f \n"
            + String.format("%010d 00000 n \n", hOffsets[1])
            + String.format("%010d 00000 n \n", hOffsets[2])
            + String.format("%010d 00000 n \n", hOffsets[3])
            + "0000000000 65535 f \n"
            + String.format("%010d 00000 n \n", hOffsets[5])
            + "trailer\n<< /Size 7 /Root 1 0 R /XRefStm " + hOffsets[6] + " >>\nstartxref\n"
            + hybridXref + "\n%%EOF\n").getBytes(StandardCharsets.US_ASCII));
        var hybridParser = new NativePdfParser(hybrid.toByteArray());
        var hidden = (CosValue.CosString) hybridParser.resolve(new CosValue.CosReference(4, 0));
        assertEquals("hidden", new String(hidden.bytes(), StandardCharsets.US_ASCII));
    }

    @Test
    void selectsExactIndexAndDoesNotResurrectUnindexedObjectsInObjectStreams() {
        // Object stream 4 holds: index 0 -> obj 5 = (stale), index 1 -> obj 5 = (active), index 2 -> obj 6 = (unindexed)
        // XRef stream points obj 5 to (4, 1) and does not index obj 6.
        var body = "5 0 5 8 6 17 (stale) (active) (unindexed)";
        var first = "5 0 5 8 6 17 ".length();
        var out = new ByteArrayOutputStream();
        out.writeBytes("%PDF-1.7\n".getBytes(StandardCharsets.US_ASCII));
        var o1 = out.size();
        out.writeBytes("1 0 obj\n<< /Type /Catalog /Pages 2 0 R >>\nendobj\n".getBytes(StandardCharsets.US_ASCII));
        var o2 = out.size();
        out.writeBytes("2 0 obj\n<< /Type /Pages /Count 1 /Kids [3 0 R] >>\nendobj\n".getBytes(StandardCharsets.US_ASCII));
        var o3 = out.size();
        out.writeBytes("3 0 obj\n<< /Type /Page /Parent 2 0 R /MediaBox [0 0 200 200] >>\nendobj\n".getBytes(StandardCharsets.US_ASCII));
        var o4 = out.size();
        out.writeBytes(("4 0 obj\n<< /Type /ObjStm /N 3 /First " + first + " /Length " + body.length()
            + " >>\nstream\n" + body + "\nendstream\nendobj\n").getBytes(StandardCharsets.US_ASCII));
        var o7 = out.size();
        out.writeBytes("7 0 obj\n<< /Type /XRef /Size 8 /Root 1 0 R /W [1 2 1] /Index [1 5] /Length 20 >>\nstream\n"
            .getBytes(StandardCharsets.US_ASCII));
        out.writeBytes(new byte[] {
            1, (byte) (o1 >> 8), (byte) o1, 0,
            1, (byte) (o2 >> 8), (byte) o2, 0,
            1, (byte) (o3 >> 8), (byte) o3, 0,
            1, (byte) (o4 >> 8), (byte) o4, 0,
            2, 0, 4, 1
        });
        out.writeBytes(("\nendstream\nendobj\nstartxref\n" + o7 + "\n%%EOF\n").getBytes(StandardCharsets.US_ASCII));

        var parser = new NativePdfParser(out.toByteArray());
        var active = (CosValue.CosString) parser.resolve(new CosValue.CosReference(5, 0));
        assertEquals("active", new String(active.bytes(), StandardCharsets.US_ASCII));
        assertEquals(new CosValue.CosNull(), parser.resolve(new CosValue.CosReference(6, 0)));
    }

    @Test
    void preservesTrailingLineFeedByteInStreamLengthRecovery() {
        var out = new ByteArrayOutputStream();
        out.writeBytes("%PDF-1.7\n".getBytes(StandardCharsets.US_ASCII));
        var o1 = out.size();
        out.writeBytes("1 0 obj\n<< /Type /Catalog /Pages 2 0 R >>\nendobj\n".getBytes(StandardCharsets.US_ASCII));
        var o2 = out.size();
        out.writeBytes("2 0 obj\n<< /Type /Pages /Count 1 /Kids [3 10 R] >>\nendobj\n".getBytes(StandardCharsets.US_ASCII));
        var o3 = out.size();
        out.writeBytes("3 10 obj\n<< /Type /Page /Parent 2 0 R /MediaBox [0 0 200 200] >>\nendobj\n".getBytes(StandardCharsets.US_ASCII));
        out.writeBytes("4 0 obj\n16\nendobj\n".getBytes(StandardCharsets.US_ASCII));
        var o5 = out.size();
        out.writeBytes("5 0 obj\n<< /Type /XRef /Size 6 /Root 1 0 R /W [1 2 1] /Index [0 4] /Length 4 0 R >>\nstream\n"
            .getBytes(StandardCharsets.US_ASCII));
        // Object 3 has generation 0x0A so the stream payload ends in byte 0x0A, followed by EOL '\n' + endstream
        out.writeBytes(new byte[] {
            0, 0, 0, (byte) 0xff,
            1, (byte) (o1 >> 8), (byte) o1, 0,
            1, (byte) (o2 >> 8), (byte) o2, 0,
            1, (byte) (o3 >> 8), (byte) o3, 0x0a
        });
        out.writeBytes(("\nendstream\nendobj\nstartxref\n" + o5 + "\n%%EOF\n").getBytes(StandardCharsets.US_ASCII));
        var parser = new NativePdfParser(out.toByteArray());
        assertEquals(1, parser.pages().size());
    }

    @Test
    void rejectsCyclicIndirectStreamLength() {
        var cyclic = new StringBuilder("%PDF-1.7\n");
        var co = new int[5];
        co[1] = cyclic.length();
        cyclic.append("1 0 obj\n<< /Type /Catalog /Pages 2 0 R >>\nendobj\n");
        co[2] = cyclic.length();
        cyclic.append("2 0 obj\n<< /Type /Pages /Count 1 /Kids [3 0 R] >>\nendobj\n");
        co[3] = cyclic.length();
        cyclic.append("3 0 obj\n<< /Type /Page /Parent 2 0 R /MediaBox [0 0 200 200] /Contents 4 0 R >>\nendobj\n");
        co[4] = cyclic.length();
        cyclic.append("4 0 obj\n<< /Length 4 0 R >>\nstream\nq Q\nendstream\nendobj\n");
        var cxref = cyclic.length();
        cyclic.append("xref\n0 5\n0000000000 65535 f \n");
        for (int i = 1; i <= 4; i++) {
            cyclic.append(String.format("%010d 00000 n \n", co[i]));
        }
        cyclic.append("trailer\n<< /Size 5 /Root 1 0 R >>\nstartxref\n").append(cxref).append("\n%%EOF\n");
        var cyclicParser = new NativePdfParser(cyclic.toString().getBytes(StandardCharsets.US_ASCII));
        assertThrows(IllegalArgumentException.class, () -> cyclicParser.contentBytes(cyclicParser.pages().getFirst()));
    }

    @Test
    void normalizesUnescapedCarriageReturnsInLiteralStrings() {
        var pdf = new StringBuilder("%PDF-1.7\n");
        var offsets = new int[5];
        offsets[1] = pdf.length();
        pdf.append("1 0 obj\n<< /Type /Catalog /Pages 2 0 R /Strings 4 0 R >>\nendobj\n");
        offsets[2] = pdf.length();
        pdf.append("2 0 obj\n<< /Type /Pages /Count 1 /Kids [3 0 R] >>\nendobj\n");
        offsets[3] = pdf.length();
        pdf.append("3 0 obj\n<< /Type /Page /Parent 2 0 R /MediaBox [0 0 200 200] >>\nendobj\n");
        offsets[4] = pdf.length();
        pdf.append("4 0 obj\n[(a\r\nb) (a\rb) (a\\r\nb)]\nendobj\n");
        var xref = pdf.length();
        pdf.append("xref\n0 5\n0000000000 65535 f \n");
        for (int i = 1; i <= 4; i++) {
            pdf.append(String.format("%010d 00000 n \n", offsets[i]));
        }
        pdf.append("trailer\n<< /Size 5 /Root 1 0 R >>\nstartxref\n").append(xref).append("\n%%EOF\n");
        var parser = new NativePdfParser(pdf.toString().getBytes(StandardCharsets.ISO_8859_1));
        var array = (CosValue.CosArray) parser.resolve(new CosValue.CosReference(4, 0));
        assertEquals("a\nb", new String(((CosValue.CosString) array.values().get(0)).bytes(), StandardCharsets.ISO_8859_1));
        assertEquals("a\nb", new String(((CosValue.CosString) array.values().get(1)).bytes(), StandardCharsets.ISO_8859_1));
        assertEquals("a\r\nb", new String(((CosValue.CosString) array.values().get(2)).bytes(), StandardCharsets.ISO_8859_1));
    }

    @Test
    void boundsDecodedTotalOfMultiStreamPageContents() throws Exception {
        var rawBlock = new byte[512 * 1024];
        var flateOut = new ByteArrayOutputStream();
        try (var def = new java.util.zip.DeflaterOutputStream(flateOut)) {
            def.write(rawBlock);
        }
        var compressed = flateOut.toByteArray();
        var refs = "4 0 R ".repeat(260); // 260 * 512 KiB = 130 MiB > 128 MiB limit
        var multiOut = new ByteArrayOutputStream();
        multiOut.writeBytes("%PDF-1.7\n".getBytes(StandardCharsets.US_ASCII));
        var mo = new int[5];
        mo[1] = multiOut.size();
        multiOut.writeBytes("1 0 obj\n<< /Type /Catalog /Pages 2 0 R >>\nendobj\n".getBytes(StandardCharsets.US_ASCII));
        mo[2] = multiOut.size();
        multiOut.writeBytes("2 0 obj\n<< /Type /Pages /Count 1 /Kids [3 0 R] >>\nendobj\n".getBytes(StandardCharsets.US_ASCII));
        mo[3] = multiOut.size();
        multiOut.writeBytes(("3 0 obj\n<< /Type /Page /Parent 2 0 R /MediaBox [0 0 200 200] /Contents ["
            + refs + "] >>\nendobj\n").getBytes(StandardCharsets.US_ASCII));
        mo[4] = multiOut.size();
        multiOut.writeBytes(("4 0 obj\n<< /Filter /FlateDecode /Length " + compressed.length + " >>\nstream\n")
            .getBytes(StandardCharsets.US_ASCII));
        multiOut.writeBytes(compressed);
        multiOut.writeBytes("\nendstream\nendobj\n".getBytes(StandardCharsets.US_ASCII));
        var mxref = multiOut.size();
        multiOut.writeBytes("xref\n0 5\n0000000000 65535 f \n".getBytes(StandardCharsets.US_ASCII));
        for (int i = 1; i <= 4; i++) {
            multiOut.writeBytes(String.format("%010d 00000 n \n", mo[i]).getBytes(StandardCharsets.US_ASCII));
        }
        multiOut.writeBytes(("trailer\n<< /Size 5 /Root 1 0 R >>\nstartxref\n" + mxref + "\n%%EOF\n")
            .getBytes(StandardCharsets.US_ASCII));
        var multiParser = new NativePdfParser(multiOut.toByteArray());
        assertThrows(IllegalArgumentException.class, () -> multiParser.contentBytes(multiParser.pages().getFirst()));
    }

    @Test
    void boundsDeepFormXObjectNestingWithoutStackOverflow() {
        var deepForms = 500;
        var deep = new StringBuilder("%PDF-1.7\n");
        var doff = new StringBuilder();
        for (int number = 1; number <= deepForms + 3; number++) {
            doff.append(String.format("%010d 00000 n \n", deep.length()));
            deep.append(number).append(" 0 obj\n").append(switch (number) {
                case 1 -> "<< /Type /Catalog /Pages 2 0 R >>";
                case 2 -> "<< /Type /Pages /Count 1 /Kids [3 0 R] >>";
                case 3 -> "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 9 9] /Resources << /XObject << /F 4 0 R >> >> >>";
                default -> "<< /Subtype /Form /BBox [0 0 1 1] /Resources << "
                    + (number < deepForms + 3 ? "/XObject << /F " + (number + 1) + " 0 R >>" : "")
                    + " >> /Length 0 >>\nstream\n\nendstream";
            }).append("\nendobj\n");
        }
        var dxref = deep.length();
        deep.append("xref\n1 ").append(deepForms + 3).append('\n').append(doff)
            .append("trailer\n<< /Size ").append(deepForms + 4).append(" /Root 1 0 R >>\nstartxref\n")
            .append(dxref).append("\n%%EOF\n");
        try (var doc = new PdfDocument(new PdfReader(deep.toString().getBytes(StandardCharsets.US_ASCII)))) {
            assertThrows(IllegalArgumentException.class, doc::importedImages);
        }
    }

    @Test
    void boundsExponentialFormXObjectDagsAndCyclicAnnotationAppearances() {
        // 10-level Form DAG with branching factor 3 (3^10 = 59,049 > 10,000 cap) plus cyclic annotation /AP
        var levels = 10;
        var dag = new StringBuilder("%PDF-1.7\n");
        var dagOffsets = new ArrayList<Integer>();
        var dagObjects = new ArrayList<String>();
        dagObjects.add("<< /Type /Catalog /Pages 2 0 R >>");
        dagObjects.add("<< /Type /Pages /Count 1 /Kids [3 0 R] >>");
        var imageObjNum = 5 + levels;
        var annotObjNum = imageObjNum + 1;
        var cyclicApObjNum = imageObjNum + 2;
        dagObjects.add("<< /Type /Page /Parent 2 0 R /MediaBox [0 0 200 200] /Resources << /XObject << /F 5 0 R >> >>"
            + " /Contents 4 0 R /Annots [" + annotObjNum + " 0 R] >>");
        dagObjects.add("<< /Length 18 >>\nstream\n/F Do /F Do /F Do \nendstream");
        for (int i = 0; i < levels - 1; i++) {
            var next = 6 + i;
            dagObjects.add("<< /Subtype /Form /BBox [0 0 1 1] /Resources << /XObject << /F " + next
                + " 0 R >> >> /Length 18 >>\nstream\n/F Do /F Do /F Do \nendstream");
        }
        var drawImage = "10 0 0 10 0 0 cm /Im Do";
        dagObjects.add("<< /Subtype /Form /BBox [0 0 1 1] /Resources << /XObject << /Im " + imageObjNum
            + " 0 R >> >> /Length " + drawImage.length() + " >>\nstream\n" + drawImage + "\nendstream");
        dagObjects.add("<< /Type /XObject /Subtype /Image /Width 10 /Height 10 /ColorSpace /DeviceGray /BitsPerComponent 8 /Length 100 >>\nstream\n"
            + "A".repeat(100) + "\nendstream");
        dagObjects.add("<< /Type /Annot /Subtype /Widget /Rect [0 0 10 10] /AP << /N " + cyclicApObjNum + " 0 R >> >>");
        dagObjects.add("<< /State " + cyclicApObjNum + " 0 R >>");
        for (int i = 0; i < dagObjects.size(); i++) {
            dagOffsets.add(dag.length());
            dag.append(i + 1).append(" 0 obj\n").append(dagObjects.get(i)).append("\nendobj\n");
        }
        var dagXref = dag.length();
        dag.append("xref\n1 ").append(dagObjects.size()).append('\n');
        dagOffsets.forEach(o -> dag.append(String.format("%010d 00000 n \n", o)));
        dag.append("trailer\n<< /Size ").append(dagObjects.size() + 1).append(" /Root 1 0 R >>\nstartxref\n")
            .append(dagXref).append("\n%%EOF\n");
        var bytes = dag.toString().getBytes(StandardCharsets.US_ASCII);
        try (var doc = new PdfDocument(new PdfReader(bytes))) {
            var image = doc.importedImages().getFirst();
            assertTrue(image.placedPixelsPerInch().isEmpty());
        }
        var parser = new NativePdfParser(bytes);
        assertTrue(parser.fontUsage().glyphsByProgram().isEmpty());
    }

    @Test
    void excludesExternalImageStreamsFromSafeRecompression() {
        var ext = new StringBuilder("%PDF-1.7\n");
        var eo = new int[5];
        eo[1] = ext.length();
        ext.append("1 0 obj\n<< /Type /Catalog /Pages 2 0 R >>\nendobj\n");
        eo[2] = ext.length();
        ext.append("2 0 obj\n<< /Type /Pages /Count 1 /Kids [3 0 R] >>\nendobj\n");
        eo[3] = ext.length();
        ext.append("3 0 obj\n<< /Type /Page /Parent 2 0 R /MediaBox [0 0 200 200] /Resources << /XObject << /Im1 4 0 R >> >> >>\nendobj\n");
        eo[4] = ext.length();
        ext.append("4 0 obj\n<< /Type /XObject /Subtype /Image /Width 10 /Height 10 /ColorSpace /DeviceGray /BitsPerComponent 8 /Filter /FlateDecode /F (external.dat) /Length 0 >>\nstream\n\nendstream\nendobj\n");
        var exref = ext.length();
        ext.append("xref\n0 5\n0000000000 65535 f \n");
        for (int i = 1; i <= 4; i++) {
            ext.append(String.format("%010d 00000 n \n", eo[i]));
        }
        ext.append("trailer\n<< /Size 5 /Root 1 0 R >>\nstartxref\n").append(exref).append("\n%%EOF\n");
        try (var doc = new PdfDocument(new PdfReader(ext.toString().getBytes(StandardCharsets.US_ASCII)))) {
            assertFalse(doc.importedImages().getFirst().safeToRecompress());
        }
    }

    private static String pdfWithNoteObject() {
        var base = new StringBuilder("%PDF-1.7\n");
        var offsets = new int[5];
        offsets[1] = base.length();
        base.append("1 0 obj\n<< /Type /Catalog /Pages 2 0 R /Note 4 0 R >>\nendobj\n");
        offsets[2] = base.length();
        base.append("2 0 obj\n<< /Type /Pages /Count 1 /Kids [3 0 R] >>\nendobj\n");
        offsets[3] = base.length();
        base.append("3 0 obj\n<< /Type /Page /Parent 2 0 R /MediaBox [0 0 200 200] >>\nendobj\n");
        offsets[4] = base.length();
        base.append("4 0 obj\n(old)\nendobj\n");
        var baseXref = base.length();
        base.append("xref\n0 5\n0000000000 65535 f \n");
        for (int i = 1; i <= 4; i++) {
            base.append(String.format("%010d 00000 n \n", offsets[i]));
        }
        base.append("trailer\n<< /Size 5 /Root 1 0 R >>\nstartxref\n").append(baseXref).append("\n%%EOF\n");
        return base.toString();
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
