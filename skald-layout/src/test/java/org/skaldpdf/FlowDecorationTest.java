package org.skaldpdf;

import org.apache.pdfbox.text.PDFTextStripper;
import org.skaldpdf.colors.DeviceRgb;
import org.skaldpdf.geom.PageSize;
import org.skaldpdf.layout.borders.SolidBorder;
import org.skaldpdf.layout.element.Div;
import org.skaldpdf.layout.element.Paragraph;
import org.skaldpdf.layout.properties.UnitValue;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FlowDecorationTest {
    @Test
    void rendersDecoratedContentWithoutObscuringItsChildren() {
        var bytes = Pdf.create(document -> document.add(
            new Div()
                .add(new Paragraph("Visible over the background").bold())
                .setBackgroundColor(new DeviceRgb(238, 245, 241))
                .setPadding(12)
        ));

        assertDoesNotThrow(() -> PdfTestSupport.assertVisibleInk(PdfTestSupport.renderFirstPage(bytes)));
    }

    @Test
    void rejectsDecoratedContainersThatCannotBeRepresentedOnOnePage() {
        assertThrows(IllegalArgumentException.class, () -> Pdf.create(PageSize.A4, document -> document.add(
            new Div()
                .add(new Paragraph("Oversized"))
                .setBackgroundColor(new DeviceRgb(238, 245, 241))
                .setHeight(900)
        )));
    }

    @Test
    void decoratedDivWithFixedHeightAndVerticalMarginsMatchesBackgroundToBorder() throws Exception {
        var bytes = Pdf.create(PageSize.A4, document -> document.add(
            new Div()
                .setHeight(100)
                .setMarginTop(60)
                .setMarginBottom(60)
                .setBackgroundColor(new DeviceRgb(238, 245, 241))
                .setBorder(new SolidBorder(1))
                .add(new Paragraph("Boxed"))
        ));
        try (var parsed = PdfTestSupport.load(bytes);
             var contents = parsed.getPage(0).getContents()) {
            var stream = new String(contents.readAllBytes(), StandardCharsets.ISO_8859_1);
            assertTrue(stream.contains(" 100 re\nf\n"),
                "Background fill height must match fixed Div height 100pt, not subtract margins:\n" + stream);
        }
    }

    @Test
    void estimateRespectsExplicitWidthOnNestedDivInsideDecoratedOuterDiv() throws Exception {
        var smallPage = new PageSize(300, 180);
        // Content height = 108pt. Filler takes 60pt, leaving 48pt.
        // Nested Div width 60pt forces paragraph to wrap (~81pt), so outer decorated Div must move to page 2.
        var nested = new Div()
            .setWidth(UnitValue.createPointValue(60))
            .add(new Paragraph("one two three four five six seven eight nine ten").setFontSize(10));
        var bytes = Pdf.create(smallPage, document -> {
            document.setMargins(36);
            document.add(new Paragraph("filler").setFontSize(10).setHeight(60));
            document.add(new Div().setBackgroundColor(new DeviceRgb(240, 240, 240)).add(nested));
        });
        try (var parsed = PdfTestSupport.load(bytes)) {
            assertEquals(2, parsed.getNumberOfPages(),
                "Outer decorated Div containing narrow nested Div should move to page 2");
            var stripper = new PDFTextStripper();
            stripper.setStartPage(1);
            stripper.setEndPage(1);
            var page1 = stripper.getText(parsed);
            assertFalse(page1.contains("one"),
                "Decorated outer Div must move whole to page 2 instead of splitting across pages:\n" + page1);
        }
    }
}
