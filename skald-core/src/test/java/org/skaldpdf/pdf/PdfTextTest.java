package org.skaldpdf.pdf;

import org.skaldpdf.font.PdfFont;
import org.skaldpdf.fonts.SkaldSans;
import org.skaldpdf.geom.PageSize;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PdfTextTest {
    @Test
    void extractsToUnicodeTextFromAGeneratedPage() {
        var output = new ByteArrayOutputStream();
        try (var pdf = new PdfDocument(new PdfWriter(output))) {
            var page = pdf.addNewPage(PageSize.A5);
            var font = SkaldSans.regular();
            show(page, font, "Invoice 2026-1001", 16, 36, 400);
            show(page, font, "Net 14 days", 11, 36, 380);
        }
        var text = PdfText.extract(output.toByteArray());
        assertTrue(text.contains("Invoice 2026-1001"), text);
        assertTrue(text.contains("Net 14 days"), text);
    }

    @Test
    void boundsArrayNestingAndSkipsRunsOfStrayDelimiters() {
        assertEquals("ok", extract("[".repeat(128) + "]".repeat(128) + " n BT (ok) Tj ET"));
        assertThrows(IllegalArgumentException.class, () -> extract("[".repeat(129) + "]".repeat(129)));
        assertEquals("ok", extract("] ) > { } ".repeat(100_000) + "BT (ok) Tj ET"));
    }

    @Test
    void readsTextAfterAnInlineImageWhoseDataContainsAPercentByte() {
        assertEquals("ok", extract("BI /W 1 /H 1 /BPC 8 /CS /G ID % EI BT (ok) Tj ET"));
    }

    @Test
    void extractsBfrangeArraysWithLigaturesWithoutCorruptingOtherEntries() {
        var cmap = """
            /CIDInit /ProcSet findresource begin
            12 dict begin begincmap
            1 begincodespacerange
            <0000> <FFFF>
            endcodespacerange
            1 beginbfchar
            <0041> <0078>
            endbfchar
            4 beginbfrange
            <0001> <0003> [<0041> <0042> <0043>]
            <0004> <0006> [<00660066> <006600660069> <00660066006C>]
            <0010> <0011> <0030>
            <0020> <00FFFFFF> <0041>
            endbfrange
            endcmap end end
            """;
        var content = "BT /F1 12 Tf <000100020003> Tj <0004> Tj <0005> Tj <0006> Tj <00100011> Tj <0041> Tj ET\n";
        var pdf = pdfWithCustomFont("/F1", cmap, content);
        assertEquals("ABC ff ffi ffl 01 x", PdfText.extract(pdf));
    }

    @Test
    void decodesHexEscapedNamesDictionaryCommentsAndLiteralLineEndingsInContent() {
        var cmap = """
            /CIDInit /ProcSet findresource begin
            12 dict begin begincmap
            1 begincodespacerange
            <0000> <FFFF>
            endcodespacerange
            3 beginbfchar
            <0001> <0048>
            <0002> <0069>
            <000A> <0021>
            endbfchar
            endcmap end end
            """;
        // Resource name uses #20 escape; marked-content dict contains a comment with '<<' and a hex string adjacent to '>>';
        // literal string uses unescaped CRLF which ISO 32000-2 7.3.4.2 normalizes to a single 0x0A byte (CID 0x000A -> '!').
        var content = "/Span << /MCID 0 % <<\n /ActualText <FEFF0048>>> BDC "
            + "BT /F#201 12 Tf <00010002> Tj (\\000\r\n) Tj ET EMC\n";
        var pdf = pdfWithCustomFont("/F#201", cmap, content);
        assertEquals("Hi !", PdfText.extract(pdf));
    }

    private static byte[] pdfWithCustomFont(String fontKey, String cmap, String content) {
        var objects = java.util.List.of(
            "<< /Type /Catalog /Pages 2 0 R >>",
            "<< /Type /Pages /Count 1 /Kids [3 0 R] >>",
            "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 300 200] /Resources << /Font << "
                + fontKey + " 5 0 R >> >> /Contents 4 0 R >>",
            "<< /Length " + content.length() + " >>\nstream\n" + content + "endstream",
            "<< /Type /Font /Subtype /Type0 /BaseFont /Custom /Encoding /Identity-H /ToUnicode 6 0 R >>",
            "<< /Length " + cmap.length() + " >>\nstream\n" + cmap + "endstream"
        );
        var out = new ByteArrayOutputStream();
        out.writeBytes("%PDF-1.7\n".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1));
        var offsets = new int[objects.size()];
        for (int i = 0; i < objects.size(); i++) {
            offsets[i] = out.size();
            out.writeBytes(((i + 1) + " 0 obj\n" + objects.get(i) + "\nendobj\n")
                .getBytes(java.nio.charset.StandardCharsets.ISO_8859_1));
        }
        var xref = out.size();
        out.writeBytes(("xref\n0 " + (objects.size() + 1) + "\n0000000000 65535 f \n")
            .getBytes(java.nio.charset.StandardCharsets.ISO_8859_1));
        for (var offset : offsets) {
            out.writeBytes(String.format(java.util.Locale.ROOT, "%010d 00000 n \n", offset)
                .getBytes(java.nio.charset.StandardCharsets.ISO_8859_1));
        }
        out.writeBytes(("trailer\n<< /Size " + (objects.size() + 1) + " /Root 1 0 R >>\nstartxref\n"
            + xref + "\n%%EOF\n").getBytes(java.nio.charset.StandardCharsets.ISO_8859_1));
        return out.toByteArray();
    }

    private static String extract(String content) {
        var output = new ByteArrayOutputStream();
        try (var pdf = new PdfDocument(new PdfWriter(output))) {
            pdf.addNewPage(PageSize.A5).append(content);
        }
        return PdfText.extract(output.toByteArray()).strip();
    }

    private static void show(PdfPage page, PdfFont font, String value, float size, float x, float y) {
        var run = font.glyphRun(value);
        var fontName = page.registerFont(font, run);
        var operators = new StringBuilder("0 0 0 rg\nBT\n/").append(fontName).append(' ')
            .append(PdfNumbers.format(size)).append(" Tf\n1 0 0 1 ")
            .append(PdfNumbers.format(x)).append(' ').append(PdfNumbers.format(y)).append(" Tm\n<");
        for (var glyph : run.glyphs()) {
            PdfNumbers.appendHex4(operators, glyph);
        }
        page.append(operators.append("> Tj\nET\n").toString());
    }
}
