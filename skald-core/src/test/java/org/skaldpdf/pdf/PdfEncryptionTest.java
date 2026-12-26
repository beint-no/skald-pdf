package org.skaldpdf.pdf;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.cos.COSDictionary;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdmodel.interactive.action.PDActionURI;
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotationLink;
import org.skaldpdf.colors.ColorConstants;
import org.skaldpdf.font.FontWeight;
import org.skaldpdf.font.PdfFontFactory;
import org.skaldpdf.geom.PageSize;
import org.skaldpdf.geom.Rectangle;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PdfEncryptionTest {
    @Test
    void encryptsAPayslipSoPdfBoxOpensOnlyWithThePassword() throws Exception {
        var output = new ByteArrayOutputStream();
        var properties = WriterProperties.defaults().encrypted(PdfEncryption.userPassword("pin-4821"));
        try (var pdf = new PdfDocument(new PdfWriter(output, properties))) {
            pdf.addNewPage(PageSize.A5).append("BT /F1 12 Tf 72 400 Td (Salary) Tj ET\n");
        }
        var bytes = output.toByteArray();
        assertTrue(new String(bytes, 0, 8, java.nio.charset.StandardCharsets.US_ASCII).startsWith("%PDF-2.0"));
        var ascii = new String(bytes, java.nio.charset.StandardCharsets.ISO_8859_1);
        assertTrue(ascii.contains("/R 6"));
        assertTrue(ascii.contains("/AESV3"));

        assertThrows(Exception.class, () -> Loader.loadPDF(bytes));
        try (var opened = Loader.loadPDF(bytes, "pin-4821")) {
            assertEquals(1, opened.getNumberOfPages());
        }
    }

    @Test
    void encryptsStringsOnceAcrossOutlinesLinksDestinationsImportsAndLargeCidFonts() throws Exception {
        var source = new ByteArrayOutputStream();
        try (var input = new PdfDocument(new PdfWriter(source))) {
            input.addNewPage(PageSize.A4)
                .addUriLink(new Rectangle(40, 600, 120, 20), "https://imported.example/doc");
        }
        // Build a synthetic font whose CIDFont /W array exceeds the 4 KiB ObjStm threshold.
        var font = PdfFontFactory.from(syntheticTrueTypeFont(1_500), FontWeight.REGULAR);
        var glyphsText = new StringBuilder(1_450);
        for (int index = 0; index < 1_450; index++) {
            glyphsText.appendCodePoint(0x0100 + index);
        }

        var output = new ByteArrayOutputStream();
        var properties = WriterProperties.defaults().encrypted(PdfEncryption.userPassword("pin-4821"));
        try (var reader = new PdfReader(source.toByteArray());
             var imported = new PdfDocument(reader);
             var pdf = new PdfDocument(new PdfWriter(output, properties))) {
            var page = pdf.addNewPage(PageSize.A4);
            page.appendGeneratedText(font, 10f, ColorConstants.BLACK, glyphsText.toString(), 40, 700, 100, 0);
            page.addUriLink(new Rectangle(40, 650, 120, 20), "https://example.com/invoice");
            page.addNamedGoToLink(new Rectangle(40, 620, 120, 20), "sec-summary");
            pdf.addOutline("Chapter 1 — Ålesund", 1);
            pdf.addNamedDestination("sec-summary", 1, 700);
            pdf.copyPagesFrom(imported, 1, 1);
        }

        var bytes = output.toByteArray();
        var raw = new String(bytes, StandardCharsets.ISO_8859_1);
        assertFalse(raw.contains("(Adobe)"), "CIDSystemInfo /Registry must be encrypted when unpacked");
        assertFalse(raw.contains("(Identity)"), "CIDSystemInfo /Ordering must be encrypted when unpacked");

        try (var opened = Loader.loadPDF(bytes, "pin-4821")) {
            assertEquals("Chapter 1 — Ålesund",
                opened.getDocumentCatalog().getDocumentOutline().getFirstChild().getTitle());
            var link = (PDAnnotationLink) opened.getPage(0).getAnnotations().getFirst();
            assertEquals("https://example.com/invoice", ((PDActionURI) link.getAction()).getURI());
            assertNotNull(opened.getDocumentCatalog().getNames().getDests().getValue("sec-summary"));
            var importedLink = (PDAnnotationLink) opened.getPage(1).getAnnotations().getFirst();
            assertEquals("https://imported.example/doc", ((PDActionURI) importedLink.getAction()).getURI());

            var fontDict = opened.getPage(0).getResources().getFont(COSName.getPDFName("SkF1")).getCOSObject();
            var descendant = (COSDictionary) fontDict.getCOSArray(COSName.DESCENDANT_FONTS).getObject(0);
            var cidInfo = descendant.getCOSDictionary(COSName.CIDSYSTEMINFO);
            assertEquals("Adobe", cidInfo.getString(COSName.REGISTRY));
            assertEquals("Identity", cidInfo.getString(COSName.ORDERING));
        }
    }

    @Test
    void rejectsAnEmptyPassword() {
        assertThrows(IllegalArgumentException.class, () -> PdfEncryption.userPassword("  "));
    }

    private static byte[] syntheticTrueTypeFont(int glyphCount) {
        var head = new byte[54];
        ByteBuffer.wrap(head).order(ByteOrder.BIG_ENDIAN)
            .putInt(0, 0x00010000).putShort(18, (short) 1000).putShort(50, (short) 1);
        var hhea = new byte[36];
        ByteBuffer.wrap(hhea).order(ByteOrder.BIG_ENDIAN)
            .putInt(0, 0x00010000).putShort(4, (short) 800).putShort(6, (short) -200).putShort(34, (short) glyphCount);
        var maxp = new byte[6];
        ByteBuffer.wrap(maxp).order(ByteOrder.BIG_ENDIAN)
            .putInt(0, 0x00005000).putShort(4, (short) glyphCount);
        var hmtx = new byte[glyphCount * 4];
        var hmtxBuf = ByteBuffer.wrap(hmtx).order(ByteOrder.BIG_ENDIAN);
        for (int index = 0; index < glyphCount; index++) {
            hmtxBuf.putShort(index * 4, (short) (400 + (index % 7) * 53));
        }
        var glyf = new byte[16];
        var loca = new byte[(glyphCount + 1) * 4];
        var cmap = new byte[4 + 8 + 32];
        var cb = ByteBuffer.wrap(cmap).order(ByteOrder.BIG_ENDIAN);
        cb.putShort(2, (short) 1).putShort(4, (short) 3).putShort(6, (short) 1).putInt(8, 12);
        cb.putShort(12, (short) 4).putShort(14, (short) 32).putShort(18, (short) 4);
        cb.putShort(26, (short) (0x0100 + glyphCount - 2)).putShort(28, (short) 0xFFFF);
        cb.putShort(32, (short) 0x0100).putShort(34, (short) 0xFFFF);
        cb.putShort(36, (short) (1 - 0x0100)).putShort(38, (short) 1);

        var tables = Map.of(
            "cmap", cmap, "glyf", glyf, "head", head, "hhea", hhea, "hmtx", hmtx, "loca", loca, "maxp", maxp);
        var entries = tables.entrySet().stream().sorted(Map.Entry.comparingByKey()).toList();
        int total = 12 + entries.size() * 16;
        for (var entry : entries) {
            total += (entry.getValue().length + 3) & ~3;
        }
        var out = ByteBuffer.allocate(total).order(ByteOrder.BIG_ENDIAN);
        out.putInt(0x00010000).putShort((short) entries.size()).putShort((short) 0)
            .putShort((short) 0).putShort((short) 0);
        int offset = 12 + entries.size() * 16;
        for (var entry : entries) {
            out.put(entry.getKey().getBytes(StandardCharsets.US_ASCII));
            out.putInt(0).putInt(offset).putInt(entry.getValue().length);
            offset += (entry.getValue().length + 3) & ~3;
        }
        offset = 12 + entries.size() * 16;
        for (var entry : entries) {
            out.position(offset);
            out.put(entry.getValue());
            offset += (entry.getValue().length + 3) & ~3;
        }
        return out.array();
    }
}
