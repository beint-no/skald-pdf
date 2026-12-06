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
