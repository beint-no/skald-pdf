package org.skaldpdf.reminder.no;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.junit.jupiter.api.Test;
import org.skaldpdf.Pdf;
import org.skaldpdf.invoice.no.Company;
import org.skaldpdf.invoice.no.Party;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NorwegianReminderTest {
    @Test
    void reminderIncludesLateFeeAndInterest() {
        var model = sample().kind(NorwegianReminder.Kind.REMINDER).build();
        assertEquals(new BigDecimal("15777.47"), model.payable());
        var text = Pdf.extractText(NorwegianReminder.pdf(model));
        assertTrue(new String(NorwegianReminder.pdf(model), 0, 8, StandardCharsets.US_ASCII).startsWith("%PDF-2.0"));
        assertTrue(text.contains("Purring"));
        assertTrue(text.contains("Purregebyr"));
        assertTrue(text.contains("Renter 12 %"));
        assertTrue(text.contains("Til betaling"));
        assertTrue(text.contains("NOK 15,777.47"));
    }

    @Test
    void totalSeparatorRuleSpansAllColumns() throws Exception {
        var bytes = NorwegianReminder.pdf(sample().build());
        try (var document = Loader.loadPDF(bytes)) {
            var image = new PDFRenderer(document).renderImageWithDPI(0, 144, ImageType.RGB);
            int marginX = Math.round(40f * 144f / 72f);
            int tableLeft = marginX + 4;
            int tableRight = image.getWidth() - marginX - 4;
            int midX = (tableLeft + tableRight) / 2;
            int foundLeftRules = 0;
            // Below the top letterhead rule (~15% down), any heavy rule spanning the left half must span the right half too.
            for (int y = image.getHeight() / 5; y < image.getHeight() * 4 / 5; y++) {
                double leftDark = darkRatio(image, y, tableLeft, midX);
                if (leftDark > 0.90) {
                    foundLeftRules++;
                    double rightDark = darkRatio(image, y, midX, tableRight);
                    assertTrue(rightDark > 0.90,
                        "Rule at y=" + y + " covers left half (" + leftDark + ") but stops before right half (" + rightDark + ")");
                }
            }
            assertTrue(foundLeftRules > 0, "Expected at least one horizontal separator rule in the reminder table");
        }
    }

    private static double darkRatio(java.awt.image.BufferedImage image, int y, int fromX, int toX) {
        int dark = 0;
        for (int x = fromX; x < toX; x++) {
            int rgb = image.getRGB(x, y);
            int r = (rgb >> 16) & 0xff;
            int g = (rgb >> 8) & 0xff;
            int b = rgb & 0xff;
            if (r < 128 && g < 128 && b < 128) {
                dark++;
            }
        }
        return dark / (double) (toX - fromX);
    }

    @Test
    void collectionNoticeUsesEnforcementActText() {
        var text = Pdf.extractText(NorwegianReminder.pdf(sample()
            .kind(NorwegianReminder.Kind.COLLECTION)
            .build()));
        assertTrue(text.contains("Betalingsoppfordring"));
        assertTrue(text.contains("tvangsfullbyrdelsesloven"));
        assertTrue(text.contains("14 dager"));
    }

    private static NorwegianReminder.Builder sample() {
        return NorwegianReminder.Model.builder()
            .company(new Company("Nordlys Handel AS", "NO", "999888777",
                "Storgata 10, 0184 Oslo, Norge", true))
            .customer(new Party("Fjordbutikken AS", "Kaien 4", "5003 Bergen"))
            .invoiceNumber("1001")
            .invoiceDate(LocalDate.of(2026, 8, 12))
            .dueDate(LocalDate.of(2026, 8, 26))
            .noticeDate(LocalDate.of(2026, 9, 9))
            .originalAmount("15,625.00")
            .lateFee("70.00")
            .interest("82.47", "12", 14);
    }
}
