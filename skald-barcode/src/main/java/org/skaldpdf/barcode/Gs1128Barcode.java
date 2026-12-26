package org.skaldpdf.barcode;

import org.skaldpdf.fonts.SkaldSans;
import org.skaldpdf.image.ImageSource;
import org.skaldpdf.pdf.PdfDocument;
import org.skaldpdf.pdf.PdfNumbers;
import org.skaldpdf.pdf.PdfPage;

import java.util.ArrayList;
import java.util.Objects;

/**
 * GS1-128 (UCC/EAN-128): Code 128 with a leading FNC1 and AI-structured payload.
 */
public final class Gs1128Barcode implements ImageSource {
    private final String elementString;
    private final String hri;
    private final byte[] modules;
    private final float moduleWidth;
    private final float barHeight;
    private final float fontSize;

    public Gs1128Barcode(String elementString) {
        this(elementString, 0.8f, 28f, 8f);
    }

    private Gs1128Barcode(String elementString, float moduleWidth, float barHeight, float fontSize) {
        var parsed = parse(Objects.requireNonNull(elementString, "elementString"));
        this.elementString = parsed.raw();
        this.hri = parsed.hri();
        this.modules = encode(parsed.payload());
        this.moduleWidth = positive(moduleWidth, "moduleWidth");
        this.barHeight = positive(barHeight, "barHeight");
        this.fontSize = positive(fontSize, "fontSize");
    }

    private Gs1128Barcode(String elementString, String hri, byte[] modules,
                          float moduleWidth, float barHeight, float fontSize) {
        this.elementString = elementString;
        this.hri = hri;
        this.modules = modules;
        this.moduleWidth = positive(moduleWidth, "moduleWidth");
        this.barHeight = positive(barHeight, "barHeight");
        this.fontSize = positive(fontSize, "fontSize");
    }

    public Gs1128Barcode withModuleWidth(float value) {
        return new Gs1128Barcode(elementString, hri, modules, value, barHeight, fontSize);
    }

    public Gs1128Barcode withBarHeight(float value) {
        return new Gs1128Barcode(elementString, hri, modules, moduleWidth, value, fontSize);
    }

    public Gs1128Barcode withFontSize(float value) {
        return new Gs1128Barcode(elementString, hri, modules, moduleWidth, barHeight, value);
    }

    public String value() {
        return elementString;
    }

    public String humanReadable() {
        return hri;
    }

    public byte[] encodedModules() {
        return modules.clone();
    }

    @Override
    public float intrinsicWidth() {
        return (Code128Barcode.QUIET_MODULES * 2 + modules.length) * moduleWidth;
    }

    @Override
    public float intrinsicHeight() {
        return barHeight + fontSize + 2f;
    }

    @Override
    public void drawOn(PdfDocument document, PdfPage page, float x, float y, float width, float height) {
        Objects.requireNonNull(document, "document").ensureOpen();
        Objects.requireNonNull(page, "page");
        positive(width, "width");
        positive(height, "height");
        var scaleX = width / intrinsicWidth();
        var scaleY = height / intrinsicHeight();
        var textHeight = (fontSize + 2f) * scaleY;
        var barBottom = y + textHeight;
        var scaledModuleWidth = moduleWidth * scaleX;
        var barsX = x + Code128Barcode.QUIET_MODULES * scaledModuleWidth;
        var operators = new StringBuilder("q\n0 0 0 rg\n");
        var runStart = -1;
        for (int index = 0; index <= modules.length; index++) {
            var black = index < modules.length && modules[index] == 1;
            if (black && runStart < 0) {
                runStart = index;
            } else if (!black && runStart >= 0) {
                PdfNumbers.append(operators, barsX + runStart * scaledModuleWidth);
                operators.append(' ');
                PdfNumbers.append(operators, barBottom);
                operators.append(' ');
                PdfNumbers.append(operators, (index - runStart) * scaledModuleWidth);
                operators.append(' ');
                PdfNumbers.append(operators, barHeight * scaleY);
                operators.append(" re\n");
                runStart = -1;
            }
        }
        page.append(operators.append("f\nQ\n").toString());
        drawLabel(page, x, y + scaleY, width, fontSize * scaleY);
    }

    private void drawLabel(PdfPage page, float x, float baseline, float width, float scaledFontSize) {
        var font = SkaldSans.regular();
        var run = font.glyphRun(hri);
        var glyphs = run.glyphs();
        var textWidth = run.advance() * scaledFontSize / 1_000f;
        var fontName = page.registerFont(font, run);
        var operators = new StringBuilder(96 + glyphs.length * 4)
            .append("q\n0 0 0 rg\nBT\n/").append(fontName).append(' ');
        PdfNumbers.append(operators, scaledFontSize);
        operators.append(" Tf\n1 0 0 1 ");
        PdfNumbers.append(operators, x + Math.max(0f, (width - textWidth) / 2f));
        operators.append(' ');
        PdfNumbers.append(operators, baseline);
        operators.append(" Tm\n<");
        for (var glyph : glyphs) {
            PdfNumbers.appendHex4(operators, glyph);
        }
        page.append(operators.append("> Tj\nET\nQ\n").toString());
    }

    private static Parsed parse(String source) {
        var stripped = source.strip();
        if (stripped.isEmpty()) {
            throw new IllegalArgumentException("GS1-128 payload must not be empty");
        }
        if (stripped.charAt(0) != '(') {
            throw new IllegalArgumentException("GS1-128 requires an element string such as (01)09501101530003");
        }
        var elements = new ArrayList<Ai>();
        var cursor = 0;
        while (cursor < stripped.length()) {
            if (stripped.charAt(cursor) != '(') {
                throw new IllegalArgumentException("GS1-128 AIs must be written as (AI)value");
            }
            var close = stripped.indexOf(')', cursor);
            if (close < 0 || close == cursor + 1) {
                throw new IllegalArgumentException("GS1-128 AI is missing a closing parenthesis");
            }
            var ai = stripped.substring(cursor + 1, close);
            if (!Ean13Barcode.isAsciiDigits(ai) || ai.length() < 2 || ai.length() > 4) {
                throw new IllegalArgumentException("GS1-128 AI must be 2 to 4 digits: " + ai);
            }
            cursor = close + 1;
            var next = stripped.indexOf('(', cursor);
            var value = stripped.substring(cursor, next < 0 ? stripped.length() : next);
            if (value.isEmpty()) {
                throw new IllegalArgumentException("GS1-128 AI " + ai + " is missing a value");
            }
            for (int index = 0; index < value.length(); index++) {
                var character = value.charAt(index);
                if (character < 32 || character > 126) {
                    throw new IllegalArgumentException("GS1-128 value contains an unsupported character");
                }
            }
            var predefined = predefinedDataLength(ai);
            var fixed = predefined > 0 ? predefined : ("422".equals(ai) ? 3 : 0);
            if (fixed > 0 && value.length() != fixed) {
                throw new IllegalArgumentException("GS1-128 AI " + ai + " requires " + fixed + " characters");
            }
            elements.add(new Ai(ai, value, predefined == 0));
            cursor = next < 0 ? stripped.length() : next;
        }
        var payload = new StringBuilder();
        var hri = new StringBuilder();
        for (int index = 0; index < elements.size(); index++) {
            var element = elements.get(index);
            hri.append('(').append(element.ai()).append(')').append(element.value());
            payload.append(element.ai()).append(element.value());
            if (element.requiresSeparator() && index + 1 < elements.size()) {
                payload.append('\u001D');
            }
        }
        return new Parsed(stripped, hri.toString(), payload.toString());
    }

    /**
     * Data length for element strings in GS1 General Specifications Figure 7.8.5-2
     * (predefined-length AIs that omit a trailing FNC1 separator).
     */
    private static int predefinedDataLength(String ai) {
        return switch (ai.substring(0, 2)) {
            case "00" -> ai.length() == 2 ? 18 : 0;
            case "01", "02", "03" -> ai.length() == 2 ? 14 : 0;
            case "04" -> ai.length() == 2 ? 16 : 0;
            case "11", "12", "13", "14", "15", "16", "17", "18", "19" -> ai.length() == 2 ? 6 : 0;
            case "20" -> ai.length() == 2 ? 2 : 0;
            case "31", "32", "33", "34", "35", "36" -> ai.length() == 4 ? 6 : 0;
            case "41" -> ai.length() == 3 ? 13 : 0;
            default -> 0;
        };
    }

    private static byte[] encode(String payload) {
        var symbols = new ArrayList<Integer>();
        symbols.add(Code128Barcode.START_C);
        symbols.add(Code128Barcode.FNC1);
        var index = 0;
        var subsetC = true;
        while (index < payload.length()) {
            if (payload.charAt(index) == '\u001D') {
                symbols.add(Code128Barcode.FNC1);
                index++;
                continue;
            }
            if (subsetC && index + 1 < payload.length() && isDigit(payload.charAt(index))
                && isDigit(payload.charAt(index + 1))) {
                var symbol = (payload.charAt(index) - '0') * 10 + (payload.charAt(index + 1) - '0');
                symbols.add(symbol);
                index += 2;
                continue;
            }
            if (subsetC) {
                symbols.add(Code128Barcode.CODE_B);
                subsetC = false;
            }
            var character = payload.charAt(index);
            if (character < 32 || character > 126) {
                throw new IllegalArgumentException("GS1-128 value contains an unsupported character");
            }
            symbols.add(character - 32);
            index++;
        }
        var checksum = symbols.getFirst() % 103;
        for (int position = 1; position < symbols.size(); position++) {
            checksum = (checksum + symbols.get(position) * (position % 103)) % 103;
        }
        symbols.add(checksum);
        symbols.add(Code128Barcode.STOP);
        return Code128Barcode.modulesFor(symbols.stream().mapToInt(Integer::intValue).toArray());
    }

    private static boolean isDigit(char value) {
        return value >= '0' && value <= '9';
    }

    private static float positive(float value, String name) {
        if (!Float.isFinite(value) || value <= 0) {
            throw new IllegalArgumentException(name + " must be finite and positive");
        }
        return value;
    }

    private record Ai(String ai, String value, boolean requiresSeparator) {
    }

    private record Parsed(String raw, String hri, String payload) {
    }
}
