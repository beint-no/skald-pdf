package org.skaldpdf.pdf;

import org.jspecify.annotations.Nullable;
import org.skaldpdf.colors.Color;
import org.skaldpdf.font.PdfFont;
import org.skaldpdf.geom.PageSize;
import org.skaldpdf.geom.Rectangle;
import org.skaldpdf.image.ImageData;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** A page owned by one {@link PdfDocument}. */
public final class PdfPage {
    private final PdfDocument document;
    private final StringBuilder content = new StringBuilder(512);
    private final Map<PdfFont, String> fonts = new LinkedHashMap<>();
    private final Map<PdfFont, FontUsage> fontUsage = new LinkedHashMap<>();
    private final IdentityHashMap<ImageData, String> imageNames = new IdentityHashMap<>();
    private final List<ImageResource> images = new ArrayList<>();
    private final Map<Float, String> opacities = new LinkedHashMap<>();
    private final List<LinkAnnotation> links = new ArrayList<>();
    private final List<ShadingResource> shadings = new ArrayList<>();
    private final @Nullable ImportedPage importedPage;
    private PageSize pageSize;
    private Rectangle cropBox;
    private boolean ignorePageRotationForContent;
    private boolean rotationMatrixWritten;
    private boolean generatedTextOpen;
    private boolean generatedTextArrayOpen;
    private String generatedTextColor = "";
    private @Nullable Color generatedTextColorValue;
    private String generatedTextFont = "";
    private @Nullable PdfFont generatedTextPdfFont;
    private float generatedTextFontOperatorSize;
    private float generatedTextEndX;
    private float generatedTextBaseline;
    private float generatedTextFontSize;
    private int nextFontIndex = 1;
    private int nextImageIndex = 1;
    private int nextOpacityIndex = 1;
    private int nextShadingIndex = 1;

    PdfPage(PdfDocument document, PageSize pageSize) {
        this.document = document;
        this.pageSize = pageSize;
        cropBox = new Rectangle(0, 0, pageSize.getWidth(), pageSize.getHeight());
        importedPage = null;
    }

    PdfPage(PdfDocument document, ImportedPage importedPage) {
        this.document = document;
        this.importedPage = importedPage;
        pageSize = importedPage.pageSize();
        cropBox = importedPage.cropBox();
    }

    public PageSize getPageSize() {
        return pageSize;
    }

    public Rectangle getCropBox() {
        return cropBox;
    }

    /**
     * Returns the visible crop box in upright page coordinates after applying {@link #rotation()}.
     * When {@link #rotation()} is 90 or 270, width and height are swapped relative to {@link #getCropBox()}.
     */
    public Rectangle visualCropBox() {
        return switch (rotation()) {
            case 0 -> cropBox;
            case 90 -> new Rectangle(cropBox.getBottom(), pageSize.getWidth() - cropBox.getRight(),
                cropBox.getHeight(), cropBox.getWidth());
            case 180 -> new Rectangle(pageSize.getWidth() - cropBox.getRight(),
                pageSize.getHeight() - cropBox.getTop(), cropBox.getWidth(), cropBox.getHeight());
            case 270 -> new Rectangle(pageSize.getHeight() - cropBox.getTop(), cropBox.getLeft(),
                cropBox.getHeight(), cropBox.getWidth());
            default -> throw new AssertionError("Rotation was normalized by the parser");
        };
    }

    public int rotation() {
        return importedPage == null ? 0 : importedPage.rotation();
    }

    public PdfPage setIgnorePageRotationForContent(boolean value) {
        if (rotationMatrixWritten && !value) {
            throw new IllegalStateException("Page rotation handling cannot change after content is written");
        }
        ignorePageRotationForContent = value;
        return this;
    }

    public PdfResources getResources() {
        return new PdfResources(this);
    }

    public PdfContentStream newContentStreamAfter() {
        return new PdfContentStream(this);
    }

    public PdfDocument document() {
        return document;
    }

    public void append(String operators) {
        document.ensureOpen();
        writeRotationMatrixIfNeeded();
        closeGeneratedText();
        content.append(operators);
    }

    /**
     * Appends one independently positioned generated text run while sharing
     * legal PDF text and graphics state with adjacent runs. General-purpose
     * {@link #append(String)} calls close the batch before writing.
     */
    public void appendGeneratedText(String colorOperator, String fontOperator, String matrixOperator,
                                    String glyphHex, float x, float baseline, float advance,
                                    float fontSize, boolean horizontal) {
        document.ensureOpen();
        writeRotationMatrixIfNeeded();
        if (!generatedTextOpen) {
            content.append(colorOperator).append("BT\n");
            generatedTextOpen = true;
            generatedTextColor = colorOperator;
            generatedTextColorValue = null;
        } else if (!generatedTextColor.equals(colorOperator)) {
            closeGeneratedText();
            content.append(colorOperator).append("BT\n");
            generatedTextOpen = true;
            generatedTextColor = colorOperator;
            generatedTextColorValue = null;
        }
        if (!generatedTextFont.equals(fontOperator)) {
            closeGeneratedTextArray();
            content.append(fontOperator);
            generatedTextFont = fontOperator;
            generatedTextPdfFont = null;
        }
        if (horizontal && generatedTextArrayOpen
            && Float.floatToIntBits(generatedTextBaseline) == Float.floatToIntBits(baseline)
            && Float.floatToIntBits(generatedTextFontSize) == Float.floatToIntBits(fontSize)) {
            var adjustment = (generatedTextEndX - x) * 1_000f / fontSize;
            if (adjustment != 0f) {
                content.append(' ');
                PdfNumbers.append(content, adjustment);
            }
            content.append(" <").append(glyphHex).append('>');
        } else {
            closeGeneratedTextArray();
            content.append(matrixOperator);
            if (horizontal) {
                content.append("[<").append(glyphHex).append('>');
                generatedTextArrayOpen = true;
            } else {
                content.append('<').append(glyphHex).append("> Tj\n");
            }
        }
        generatedTextEndX = x + advance;
        generatedTextBaseline = baseline;
        generatedTextFontSize = fontSize;
    }

    /**
     * Appends one independently positioned generated text run directly to the
     * content stream, registering font glyph usage and sharing legal PDF text
     * and graphics state with adjacent runs without intermediate array or
     * operator allocations.
     */
    public void appendGeneratedText(PdfFont font, float fontSize, Color color, String text,
                                    float x, float baseline, float advance, float rotation) {
        document.ensureOpen();
        writeRotationMatrixIfNeeded();
        var fontName = fonts.computeIfAbsent(font, ignored -> uniqueFontName());
        var usage = fontUsage.computeIfAbsent(font, ignored -> new FontUsage());
        if (!generatedTextOpen || !color.equals(generatedTextColorValue)) {
            var colorOperator = formatRgbFill(color);
            if (!generatedTextOpen) {
                content.append(colorOperator).append("BT\n");
                generatedTextOpen = true;
                generatedTextColor = colorOperator;
            } else if (!generatedTextColor.equals(colorOperator)) {
                closeGeneratedText();
                content.append(colorOperator).append("BT\n");
                generatedTextOpen = true;
                generatedTextColor = colorOperator;
            }
            generatedTextColorValue = color;
        }
        if (font != generatedTextPdfFont
            || Float.floatToIntBits(fontSize) != Float.floatToIntBits(generatedTextFontOperatorSize)) {
            var fontOperator = formatFontOperator(fontName, fontSize);
            if (!generatedTextFont.equals(fontOperator)) {
                closeGeneratedTextArray();
                content.append(fontOperator);
                generatedTextFont = fontOperator;
            }
            generatedTextPdfFont = font;
            generatedTextFontOperatorSize = fontSize;
        }
        var horizontal = rotation == 0f;
        if (horizontal && generatedTextArrayOpen
            && Float.floatToIntBits(generatedTextBaseline) == Float.floatToIntBits(baseline)
            && Float.floatToIntBits(generatedTextFontSize) == Float.floatToIntBits(fontSize)) {
            var adjustment = (generatedTextEndX - x) * 1_000f / fontSize;
            if (adjustment != 0f) {
                content.append(' ');
                PdfNumbers.append(content, adjustment);
            }
            content.append(" <");
            appendGlyphHex(font, usage, text, content);
            content.append('>');
        } else {
            closeGeneratedTextArray();
            appendTextMatrix(content, x, baseline, rotation);
            if (horizontal) {
                content.append("[<");
                appendGlyphHex(font, usage, text, content);
                content.append('>');
                generatedTextArrayOpen = true;
            } else {
                content.append('<');
                appendGlyphHex(font, usage, text, content);
                content.append("> Tj\n");
            }
        }
        generatedTextEndX = x + advance;
        generatedTextBaseline = baseline;
        generatedTextFontSize = fontSize;
    }

    public String registerFont(PdfFont font, PdfFont.GlyphRun run) {
        var name = fonts.computeIfAbsent(font, ignored -> uniqueFontName());
        var usage = fontUsage.computeIfAbsent(font, ignored -> new FontUsage());
        var glyphs = run.glyphs();
        var codePoints = run.codePoints();
        for (int index = 0; index < glyphs.length; index++) {
            usage.record(glyphs[index], codePoints[index]);
        }
        return name;
    }

    public String registerFont(PdfFont font, String text) {
        var name = fonts.computeIfAbsent(font, ignored -> uniqueFontName());
        var usage = fontUsage.computeIfAbsent(font, ignored -> new FontUsage());
        for (int offset = 0; offset < text.length();) {
            var codePoint = text.codePointAt(offset);
            offset += Character.charCount(codePoint);
            usage.record(font.glyph(codePoint), codePoint);
        }
        return name;
    }

    public String registerImage(ImageData image) {
        var existing = imageNames.get(image);
        if (existing != null) {
            return existing;
        }
        var name = uniqueImageName();
        imageNames.put(image, name);
        images.add(new ImageResource(name, image));
        return name;
    }

    public String registerOpacity(float opacity) {
        return opacities.computeIfAbsent(opacity, ignored -> uniqueOpacityName());
    }

    public String registerAxialShading(float x0, float y0, float x1, float y1, Color start, Color end) {
        document.ensureOpen();
        var name = uniqueShadingName();
        shadings.add(new ShadingResource(name, x0, y0, x1, y1, start, end));
        return name;
    }

    public PdfPage addUriLink(Rectangle bounds, String uri) {
        document.ensureOpen();
        links.add(LinkAnnotation.uri(bounds, uri));
        return this;
    }

    public PdfPage addGoToLink(Rectangle bounds, int pageNumber) {
        document.ensureOpen();
        links.add(LinkAnnotation.goTo(bounds, pageNumber));
        return this;
    }

    public PdfPage addNamedGoToLink(Rectangle bounds, String destinationName) {
        document.ensureOpen();
        links.add(LinkAnnotation.named(bounds, destinationName));
        return this;
    }

    String content() {
        closeGeneratedText();
        return content.toString();
    }

    Map<PdfFont, String> fonts() {
        return Collections.unmodifiableMap(new LinkedHashMap<>(fonts));
    }

    Map<PdfFont, FontUsage> fontUsage() {
        return Collections.unmodifiableMap(new LinkedHashMap<>(fontUsage));
    }

    List<ImageResource> images() {
        return List.copyOf(images);
    }

    Map<Float, String> opacities() {
        return Collections.unmodifiableMap(new LinkedHashMap<>(opacities));
    }

    List<LinkAnnotation> links() {
        return List.copyOf(links);
    }

    List<ShadingResource> shadings() {
        return List.copyOf(shadings);
    }

    @Nullable ImportedPage importedPage() {
        return importedPage;
    }

    boolean isUnmodifiedImportedPage() {
        return importedPage != null && content.isEmpty() && fonts.isEmpty() && images.isEmpty()
            && opacities.isEmpty() && links.isEmpty() && shadings.isEmpty();
    }

    private String uniqueFontName() {
        nextFontIndex = nextFreeResourceIndex("SkF", nextFontIndex);
        return "SkF" + (nextFontIndex++);
    }

    private String uniqueImageName() {
        nextImageIndex = nextFreeResourceIndex("SkIm", nextImageIndex);
        return "SkIm" + (nextImageIndex++);
    }

    private String uniqueOpacityName() {
        nextOpacityIndex = nextFreeResourceIndex("SkGs", nextOpacityIndex);
        return "SkGs" + (nextOpacityIndex++);
    }

    private String uniqueShadingName() {
        nextShadingIndex = nextFreeResourceIndex("SkSh", nextShadingIndex);
        return "SkSh" + (nextShadingIndex++);
    }

    private int nextFreeResourceIndex(String prefix, int start) {
        var candidate = start;
        while (importedPage != null && importedPage.resourceNames().contains(prefix + candidate)) {
            candidate++;
        }
        return candidate;
    }

    private void writeRotationMatrixIfNeeded() {
        var rotation = rotation();
        if (!ignorePageRotationForContent || rotationMatrixWritten || rotation == 0) {
            return;
        }
        content.append(switch (rotation) {
            case 90 -> "0 1 -1 0 " + NativePdfWriter.number(pageSize.getWidth()) + " 0 cm\n";
            case 180 -> "-1 0 0 -1 " + NativePdfWriter.number(pageSize.getWidth()) + ' '
                + NativePdfWriter.number(pageSize.getHeight()) + " cm\n";
            case 270 -> "0 -1 1 0 0 " + NativePdfWriter.number(pageSize.getHeight()) + " cm\n";
            default -> throw new AssertionError("Rotation was normalized by the parser");
        });
        rotationMatrixWritten = true;
    }

    private static String formatRgbFill(Color color) {
        var operators = new StringBuilder(28);
        PdfNumbers.append(operators, color.red());
        operators.append(' ');
        PdfNumbers.append(operators, color.green());
        operators.append(' ');
        PdfNumbers.append(operators, color.blue());
        return operators.append(" rg\n").toString();
    }

    private static String formatFontOperator(String fontName, float fontSize) {
        var operators = new StringBuilder(24).append('/').append(fontName).append(' ');
        PdfNumbers.append(operators, fontSize);
        return operators.append(" Tf\n").toString();
    }

    private static void appendTextMatrix(StringBuilder operators, float x, float baseline, float rotation) {
        if (rotation == 0f) {
            operators.append("1 0 0 1 ");
            PdfNumbers.append(operators, x);
            operators.append(' ');
            PdfNumbers.append(operators, baseline);
            operators.append(" Tm\n");
        } else {
            var cosine = (float) Math.cos(rotation);
            var sine = (float) Math.sin(rotation);
            PdfNumbers.append(operators, cosine);
            operators.append(' ');
            PdfNumbers.append(operators, sine);
            operators.append(' ');
            PdfNumbers.append(operators, -sine);
            operators.append(' ');
            PdfNumbers.append(operators, cosine);
            operators.append(' ');
            PdfNumbers.append(operators, x);
            operators.append(' ');
            PdfNumbers.append(operators, baseline);
            operators.append(" Tm\n");
        }
    }

    private static void appendGlyphHex(PdfFont font, FontUsage usage, String text, StringBuilder target) {
        for (int offset = 0; offset < text.length();) {
            var codePoint = text.codePointAt(offset);
            offset += Character.charCount(codePoint);
            var glyph = font.glyph(codePoint);
            usage.record(glyph, codePoint);
            PdfNumbers.appendHex4(target, glyph);
        }
    }

    private void closeGeneratedText() {
        if (generatedTextOpen) {
            closeGeneratedTextArray();
            content.append("ET\n");
            generatedTextOpen = false;
            generatedTextColor = "";
            generatedTextColorValue = null;
            generatedTextFont = "";
            generatedTextPdfFont = null;
        }
    }

    private void closeGeneratedTextArray() {
        if (generatedTextArrayOpen) {
            content.append("] TJ\n");
            generatedTextArrayOpen = false;
        }
    }

    static final class FontUsage {
        // Every used glyph is a key, so the key set doubles as the glyph set.
        private final Map<Integer, Integer> unicodeByGlyph = new LinkedHashMap<>();
        private final BitSet seenGlyphs = new BitSet();

        void record(int glyph, int codePoint) {
            if (!seenGlyphs.get(glyph)) {
                seenGlyphs.set(glyph);
                unicodeByGlyph.putIfAbsent(glyph, codePoint);
            }
        }

        Map<Integer, Integer> unicodeByGlyph() {
            return Collections.unmodifiableMap(unicodeByGlyph);
        }
    }

    record ImageResource(String name, ImageData image) {
    }

    record ShadingResource(String name, float x0, float y0, float x1, float y1, Color start, Color end) {
    }

    record LinkAnnotation(Rectangle bounds, String uri, int destinationPage, String namedDestination) {
        LinkAnnotation {
            java.util.Objects.requireNonNull(bounds, "bounds");
            var targets = 0;
            if (uri != null) {
                targets++;
            }
            if (destinationPage > 0) {
                targets++;
            }
            if (namedDestination != null) {
                targets++;
            }
            if (targets != 1) {
                throw new IllegalArgumentException("A link must target a URI, page, or named destination");
            }
            if (uri != null && (uri.isBlank() || uri.codePoints().anyMatch(code -> code < 0x20 || code > 0x7e))) {
                throw new IllegalArgumentException("URI links must be printable ASCII");
            }
            if (namedDestination != null && (namedDestination.isBlank()
                || namedDestination.codePoints().anyMatch(code -> code < 0x20 || code > 0x7e))) {
                throw new IllegalArgumentException("Named destinations must be printable ASCII");
            }
        }

        static LinkAnnotation uri(Rectangle bounds, String uri) {
            return new LinkAnnotation(bounds, uri, 0, null);
        }

        static LinkAnnotation goTo(Rectangle bounds, int pageNumber) {
            if (pageNumber < 1) {
                throw new IllegalArgumentException("GoTo links require a 1-based page number");
            }
            return new LinkAnnotation(bounds, null, pageNumber, null);
        }

        static LinkAnnotation named(Rectangle bounds, String destinationName) {
            return new LinkAnnotation(bounds, null, 0, destinationName);
        }
    }
}
