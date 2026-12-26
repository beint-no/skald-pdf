package org.skaldpdf.pdf;

import org.apache.pdfbox.pdfwriter.compress.CompressParameters;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.encryption.AccessPermission;
import org.apache.pdfbox.pdmodel.encryption.StandardProtectionPolicy;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.skaldpdf.geom.PageSize;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EncryptedInputTest {
    @ParameterizedTest
    @CsvSource({
        "40, false, true, true", "40, false, false, true", "40, false, true, false",
        "128, false, true, true", "128, false, false, true",
        "128, true, true, true", "128, true, false, true",
        "256, true, true, true", "256, true, false, true",
    })
    void opensFilesThatNeedNoPassword(int keyBits, boolean aes, boolean objectStreams, boolean restricted)
        throws Exception {
        var bytes = pdfBoxFile(keyBits, aes, objectStreams, restricted, "");

        try (var pdf = new PdfDocument(new PdfReader(bytes))) {
            assertTrue(pdf.isEncrypted());
            assertEquals(2, pdf.getNumberOfPages());
        }
        var parser = new NativePdfParser(bytes);
        var language = (CosValue.CosString) parser.resolve(parser.catalog().get("Lang"));
        assertArrayEquals("nb-NO".getBytes(StandardCharsets.US_ASCII), language.bytes());
        var content = new String(parser.contentBytes(parser.pages().getFirst()), StandardCharsets.ISO_8859_1);
        assertTrue(content.contains("(Faktura 1042) Tj"), content);
    }

    @ParameterizedTest
    @CsvSource({"40, false", "128, false", "128, true", "256, true"})
    void refusesFilesThatNeedAPassword(int keyBits, boolean aes) throws Exception {
        var bytes = pdfBoxFile(keyBits, aes, true, true, "pin-4821");

        var exception = assertThrows(IllegalArgumentException.class, () -> new PdfDocument(new PdfReader(bytes)));
        assertEquals("Encrypted PDF requires a password", exception.getMessage());
    }

    @Test
    void refusesItsOwnPasswordProtectedOutput() {
        var output = new ByteArrayOutputStream();
        var properties = WriterProperties.defaults().encrypted(PdfEncryption.userPassword("pin-4821"));
        try (var pdf = new PdfDocument(new PdfWriter(output, properties))) {
            pdf.addNewPage(PageSize.A5).append("BT /F1 12 Tf 72 400 Td (Salary) Tj ET\n");
        }

        assertThrows(IllegalArgumentException.class, () -> new PdfDocument(new PdfReader(output.toByteArray())));
    }

    @Test
    void inspectsButNeverRewritesEncryptedFiles() throws Exception {
        var bytes = pdfBoxFile(128, true, true, true, "");

        assertThrows(IllegalArgumentException.class,
            () -> new PdfDocument(new PdfReader(bytes), new PdfWriter(new ByteArrayOutputStream())));
        assertThrows(IllegalArgumentException.class, () -> PdfText.extract(bytes));
        assertThrows(IllegalArgumentException.class,
            () -> IncrementalUpdate.appendSignaturePlaceholder(bytes, SignatureField.invisible("Seal")));
        try (var source = new PdfDocument(new PdfReader(bytes));
             var target = new PdfDocument(new PdfWriter(new ByteArrayOutputStream()))) {
            assertThrows(IllegalArgumentException.class, () -> target.copyPagesFrom(source, 1, 1));
            target.addNewPage(PageSize.A5);
        }
    }

    @Test
    void reportsUnencryptedFiles() {
        var output = new ByteArrayOutputStream();
        try (var pdf = new PdfDocument(new PdfWriter(output))) {
            pdf.addNewPage(PageSize.A5);
        }

        try (var pdf = new PdfDocument(new PdfReader(output.toByteArray()))) {
            assertFalse(pdf.isEncrypted());
        }
    }

    @Test
    void treatsNullEncryptTrailerEntryAsUnencrypted() {
        var unencrypted = new StringBuilder("%PDF-1.7\n");
        var offsets = new int[4];
        offsets[1] = unencrypted.length();
        unencrypted.append("1 0 obj\n<< /Type /Catalog /Pages 2 0 R >>\nendobj\n");
        offsets[2] = unencrypted.length();
        unencrypted.append("2 0 obj\n<< /Type /Pages /Count 1 /Kids [3 0 R] >>\nendobj\n");
        offsets[3] = unencrypted.length();
        unencrypted.append("3 0 obj\n<< /Type /Page /Parent 2 0 R /MediaBox [0 0 200 200] >>\nendobj\n");
        var xref = unencrypted.length();
        unencrypted.append("xref\n0 4\n0000000000 65535 f \n");
        for (int i = 1; i <= 3; i++) {
            unencrypted.append(String.format("%010d 00000 n \n", offsets[i]));
        }
        unencrypted.append("trailer\n<< /Size 4 /Root 1 0 R /Encrypt null >>\nstartxref\n").append(xref).append("\n%%EOF\n");
        try (var pdf = new PdfDocument(new PdfReader(unencrypted.toString().getBytes(StandardCharsets.US_ASCII)))) {
            assertFalse(pdf.isEncrypted());
            assertEquals(1, pdf.getNumberOfPages());
        }
    }

    @Test
    void readsEncryptAndIdEntriesFromPreviousRevisionTrailer() throws Exception {
        var base = pdfBoxFile(128, true, false, true, "");
        var baseParser = new NativePdfParser(base);
        var updated = new ByteArrayOutputStream();
        updated.writeBytes(base);
        var updateXref = updated.size();
        updated.writeBytes(("xref\n0 1\n0000000000 65535 f \ntrailer\n<< /Size "
            + (baseParser.maximumObjectNumber() + 1)
            + " /Root " + baseParser.catalogReference().objectNumber() + " 0 R"
            + " /Prev " + baseParser.startXref()
            + " >>\nstartxref\n" + updateXref + "\n%%EOF\n").getBytes(StandardCharsets.US_ASCII));
        try (var pdf = new PdfDocument(new PdfReader(updated.toByteArray()))) {
            assertTrue(pdf.isEncrypted());
            assertEquals(2, pdf.getNumberOfPages());
        }
    }

    private static byte[] pdfBoxFile(int keyBits, boolean aes, boolean objectStreams, boolean restricted,
                                     String userPassword) throws Exception {
        try (var document = new PDDocument()) {
            for (int number = 0; number < 2; number++) {
                var page = new PDPage();
                document.addPage(page);
                try (var content = new PDPageContentStream(document, page)) {
                    content.beginText();
                    content.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                    content.newLineAtOffset(72, 700);
                    content.showText("Faktura 1042");
                    content.endText();
                }
            }
            document.getDocumentCatalog().setLanguage("nb-NO");
            var permissions = new AccessPermission();
            if (restricted) {
                permissions.setCanModify(false);
                permissions.setCanExtractContent(false);
            }
            var policy = new StandardProtectionPolicy("owner-secret", userPassword, permissions);
            policy.setEncryptionKeyLength(keyBits);
            policy.setPreferAES(aes);
            document.protect(policy);
            var output = new ByteArrayOutputStream();
            if (objectStreams) {
                document.save(output);
            } else {
                document.save(output, CompressParameters.NO_COMPRESSION);
            }
            return output.toByteArray();
        }
    }
}
