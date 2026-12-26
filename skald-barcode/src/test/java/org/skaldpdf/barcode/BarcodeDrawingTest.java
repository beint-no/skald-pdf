package org.skaldpdf.barcode;

import org.junit.jupiter.api.Test;
import org.skaldpdf.geom.PageSize;
import org.skaldpdf.image.ImageSource;
import org.skaldpdf.pdf.Compression;
import org.skaldpdf.pdf.PdfDocument;
import org.skaldpdf.pdf.PdfWriter;
import org.skaldpdf.pdf.WriterProperties;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BarcodeDrawingTest {
    private static final Pattern RECT_OPERATOR = Pattern.compile(
        "(-?\\d+(?:\\.\\d+)?)\\s+(-?\\d+(?:\\.\\d+)?)\\s+(-?\\d+(?:\\.\\d+)?)\\s+(-?\\d+(?:\\.\\d+)?)\\s+re\\b"
    );

    @Test
    void ean13AndUpcAPreserveCallerGraphicsState() {
        assertPreservesGraphicsState(new Ean13Barcode("5901234123457"));
        assertPreservesGraphicsState(new UpcABarcode("03600029145"));
        assertPreservesGraphicsState(new Code128Barcode("SKALD-128"));
        assertPreservesGraphicsState(new Gs1128Barcode("(01)09501101530003"));
        assertPreservesGraphicsState(new QrCode("https://skaldpdf.org"));
    }

    @Test
    void scaledBarcodesStayWithinRequestedVerticalBounds() {
        var sources = new ImageSource[] {
            new Ean13Barcode("5901234123457"),
            new Code128Barcode("SKALD-128"),
            new Gs1128Barcode("(01)09501101530003"),
        };
        for (var source : sources) {
            assertBarsWithinBounds(source, 10f, 20f, 120f, 12f);
            assertBarsWithinBounds(source, 10f, 20f, 120f, source.intrinsicHeight());
            assertBarsWithinBounds(source, 10f, 20f, 120f, source.intrinsicHeight() * 1.5f);
        }
    }

    private static void assertPreservesGraphicsState(ImageSource source) {
        var stream = contentStream(source, 10f, 20f, source.intrinsicWidth(), source.intrinsicHeight());
        var depth = 0;
        for (var line : stream.split("\\R")) {
            var trimmed = line.strip();
            if ("q".equals(trimmed)) {
                depth++;
            } else if ("Q".equals(trimmed)) {
                depth--;
                assertTrue(depth >= 0, "Unbalanced Q in " + source.getClass().getSimpleName());
            } else if (trimmed.endsWith(" rg") || trimmed.endsWith(" RG")) {
                assertTrue(depth > 0,
                    source.getClass().getSimpleName() + " mutated color outside q/Q: " + trimmed);
            }
        }
        assertEquals(0, depth, "Unclosed q in " + source.getClass().getSimpleName());
    }

    private static void assertBarsWithinBounds(ImageSource source, float x, float y, float width, float height) {
        var stream = contentStream(source, x, y, width, height);
        var matcher = RECT_OPERATOR.matcher(stream);
        var rects = 0;
        var maxTop = Float.NEGATIVE_INFINITY;
        while (matcher.find()) {
            var rx = Float.parseFloat(matcher.group(1));
            var ry = Float.parseFloat(matcher.group(2));
            var rw = Float.parseFloat(matcher.group(3));
            var rh = Float.parseFloat(matcher.group(4));
            assertTrue(rx >= x - 0.01f && rx + rw <= x + width + 0.01f,
                source.getClass().getSimpleName() + " horizontal overflow: [" + rx + ", " + (rx + rw) + "]");
            assertTrue(ry >= y - 0.01f && ry + rh <= y + height + 0.01f,
                source.getClass().getSimpleName() + " vertical overflow for height=" + height
                    + ": bar=[" + ry + ", " + (ry + rh) + "] box=[" + y + ", " + (y + height) + "]");
            maxTop = Math.max(maxTop, ry + rh);
            rects++;
        }
        assertTrue(rects > 0, "Expected bar rectangles for " + source.getClass().getSimpleName());
        assertEquals(y + height, maxTop, 0.02f,
            source.getClass().getSimpleName() + " bar top should align with box top");
    }

    private static String contentStream(ImageSource source, float x, float y, float width, float height) {
        var out = new ByteArrayOutputStream();
        try (var doc = new PdfDocument(new PdfWriter(out, new WriterProperties(Compression.NONE)))) {
            var page = doc.addNewPage(new PageSize(400, 200));
            source.drawOn(doc, page, x, y, width, height);
        }
        var pdf = out.toString(StandardCharsets.ISO_8859_1);
        var marker = "q\n0 0 0 rg\n";
        var start = pdf.indexOf(marker);
        assertTrue(start >= 0, "Could not locate barcode drawing operators");
        var end = pdf.indexOf("\nendstream", start);
        assertTrue(end > start, "Could not locate end of page content stream");
        return pdf.substring(start, end);
    }
}
