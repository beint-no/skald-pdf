package org.skaldpdf.pdf;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.skaldpdf.geom.PageSize;
import org.skaldpdf.geom.Rectangle;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SignatureReservationTest {
    @Test
    void writesAnUnpackedSignaturePlaceholder() {
        var output = new ByteArrayOutputStream();
        try (var document = new PdfDocument(new PdfWriter(output))) {
            document.addNewPage(PageSize.A4).append("% Invoice 1001\n");
            document.prepareSignature(SignatureField.invisible("InvoiceSeal")
                .withReason("Issued invoice")
                .withLocation("Oslo")
                .withPdfDate("D:20260813120000Z"));
        }
        var ascii = output.toString(StandardCharsets.ISO_8859_1);
        assertTrue(ascii.startsWith("%PDF-2.0"));
        assertTrue(ascii.contains("/Type /Sig"));
        assertTrue(ascii.contains("/Filter /Adobe.PPKLite"));
        assertTrue(ascii.contains("/SubFilter /adbe.pkcs7.detached"));
        assertTrue(ascii.contains("/ByteRange [0 0000000000 0000000000 0000000000]"));
        assertTrue(ascii.contains("/Contents <"));
        assertTrue(ascii.contains("/Reason (Issued invoice)"));
        assertTrue(ascii.contains("/Location (Oslo)"));
        assertFalse(ascii.contains("/ContactInfo ()"), "Unset optional signature entries must be omitted");
        assertTrue(ascii.contains("/AcroForm"));
        assertTrue(ascii.contains("/SigFlags 3"));
        assertTrue(ascii.contains("/FT /Sig"));
        assertTrue(ascii.contains("/T (InvoiceSeal)"));
        assertFalse(ascii.contains("/DA (/Helv"), "PDF 2.0 output must not reference unembedded Helvetica");
    }

    @Test
    void omitsUnsetOptionalSignatureEntries() {
        var output = new ByteArrayOutputStream();
        try (var document = new PdfDocument(new PdfWriter(output))) {
            document.addNewPage(PageSize.A4);
            document.prepareSignature(SignatureField.invisible("PlainSeal"));
        }
        var ascii = output.toString(StandardCharsets.ISO_8859_1);
        assertFalse(ascii.contains("/M ()"));
        assertFalse(ascii.contains("/Reason ()"));
        assertFalse(ascii.contains("/Location ()"));
        assertFalse(ascii.contains("/ContactInfo ()"));
    }

    @Test
    void reservesAVisibleWidgetAppearanceWithValidTranslucentFill() throws Exception {
        var output = new ByteArrayOutputStream();
        try (var document = new PdfDocument(new PdfWriter(output))) {
            document.addNewPage(PageSize.A4);
            document.prepareSignature(new SignatureField(
                "VisibleSeal", 1, new Rectangle(72, 72, 180, 48),
                "Reviewed", null, null, null,
                SignatureField.DEFAULT_RESERVED_BYTES, SignatureField.PADES_B_B));
        }
        var pdf = output.toByteArray();
        var ascii = new String(pdf, StandardCharsets.ISO_8859_1);
        assertTrue(ascii.contains("/SubFilter /ETSI.CAdES.detached"));
        assertTrue(ascii.contains("/Subtype /Form"));
        assertTrue(ascii.contains("/AP << /N "));
        assertFalse(ascii.contains("0.09 0.33 0.25 0.08 rg"), "rg must take three RGB operands");
        assertTrue(ascii.contains("/ca 0.08"));
        try (var parsed = Loader.loadPDF(pdf)) {
            var rendered = new PDFRenderer(parsed).renderImage(0, 1, ImageType.RGB);
            var interior = rendered.getRGB(160, rendered.getHeight() - 96);
            var red = (interior >> 16) & 0xff;
            var green = (interior >> 8) & 0xff;
            var blue = interior & 0xff;
            // 8% opacity (0.09, 0.33, 0.25) over white blends to roughly (236, 241, 240), not opaque (23, 84, 64).
            assertTrue(red > 220 && green > 230 && blue > 225,
                "Expected subtle translucent tint, got RGB(" + red + "," + green + "," + blue + ")");
        }
    }
}
