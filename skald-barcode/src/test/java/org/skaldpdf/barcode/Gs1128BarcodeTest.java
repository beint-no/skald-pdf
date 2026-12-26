package org.skaldpdf.barcode;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class Gs1128BarcodeTest {
    private static final Map<String, Integer> PATTERN_TO_SYMBOL = buildPatternMap();

    @Test
    void encodesApplicationIdentifiersAndSeparators() {
        assertEquals("]C10109501101530003", decodeGs1(new Gs1128Barcode("(01)09501101530003")));
        assertEquals("]C100376123456789012341", decodeGs1(new Gs1128Barcode("(00)376123456789012341")));
        assertEquals(
            "]C1010950110153000317260815" + "10BATCH\u001D" + "2112345",
            decodeGs1(new Gs1128Barcode("(01)09501101530003(17)260815(10)BATCH(21)12345"))
        );
    }

    @Test
    void separatesNonPredefinedFixedLengthAi422() {
        // AI 422 has a 3-digit value but is not in GS1 Figure 7.8.5-2, so FNC1 must follow it before another AI.
        assertEquals("]C1422578\u001D10BATCH", decodeGs1(new Gs1128Barcode("(422)578(10)BATCH")));
        assertEquals("]C1422578", decodeGs1(new Gs1128Barcode("(422)578")));
        assertThrows(IllegalArgumentException.class, () -> new Gs1128Barcode("(422)57"));
    }

    @Test
    void omitsSeparatorForAllPredefinedLengthAiFamilies() {
        // GS1 General Specifications Figure 7.8.5-2: prefixes 00-04, 11-19, 20, 31-36, 41.
        assertEquals("]C1410541234500001310BATCH", decodeGs1(new Gs1128Barcode("(410)5412345000013(10)BATCH")));
        assertEquals("]C1331000123410BATCH", decodeGs1(new Gs1128Barcode("(3310)001234(10)BATCH")));
        assertEquals("]C1030950110153000310BATCH", decodeGs1(new Gs1128Barcode("(03)09501101530003(10)BATCH")));
        assertEquals("]C104012345678901234510BATCH", decodeGs1(new Gs1128Barcode("(04)0123456789012345(10)BATCH")));
        assertThrows(IllegalArgumentException.class, () -> new Gs1128Barcode("(410)123"));
    }

    @Test
    void rejectsGroupSeparatorInsideValuesAndNonAsciiAiDigits() {
        assertThrows(IllegalArgumentException.class, () -> new Gs1128Barcode("(10)A\u001DB"));
        var ex = assertThrows(IllegalArgumentException.class, () -> new Gs1128Barcode("(\u0660\u0661)123"));
        assertTrue(ex.getMessage().contains("AI"), ex.getMessage());
    }

    @Test
    void checksumDoesNotOverflowOnLongPayloads() {
        var value = "A".repeat(12_000);
        var barcode = new Gs1128Barcode("(91)" + value);
        assertEquals("]C191" + value, decodeGs1(barcode));
    }

    /** Independent ISO/IEC 15417 Code 128 decoder verifying check digit and GS1 FNC1 semantics. */
    private static String decodeGs1(Gs1128Barcode barcode) {
        var modules = barcode.encodedModules();
        assertTrue(modules.length >= 13 + 3 * 11, "Symbol too short");
        assertEquals(2, modules.length % 11, "Code 128 total modules must be 11*N + 2");
        var stopBits = slice(modules, modules.length - 13, 13);
        assertEquals("1100011101011", stopBits, "Missing Code 128 STOP pattern");

        var symbolCount = (modules.length - 13) / 11;
        var symbols = new ArrayList<Integer>(symbolCount);
        for (int index = 0; index < symbolCount; index++) {
            var pattern = slice(modules, index * 11, 11);
            var symbol = PATTERN_TO_SYMBOL.get(pattern);
            assertTrue(symbol != null, "Unknown Code 128 pattern at " + index + ": " + pattern);
            symbols.add(symbol);
        }

        var check = symbols.getFirst() % 103;
        for (int index = 1; index < symbols.size() - 1; index++) {
            check = (check + symbols.get(index) * (index % 103)) % 103;
        }
        assertEquals(check, symbols.getLast(), "Invalid Code 128 mod-103 check symbol");

        var start = symbols.getFirst();
        assertTrue(start == Code128Barcode.START_B || start == Code128Barcode.START_C,
            "Unexpected start symbol: " + start);
        var subsetC = start == Code128Barcode.START_C;
        var out = new StringBuilder();
        for (int index = 1; index < symbols.size() - 1; index++) {
            var sym = symbols.get(index);
            if (sym == Code128Barcode.FNC1) {
                out.append(index == 1 ? "]C1" : "\u001D");
            } else if (subsetC) {
                if (sym == Code128Barcode.CODE_B) {
                    subsetC = false;
                } else {
                    assertTrue(sym >= 0 && sym <= 99, "Unexpected Code C symbol: " + sym);
                    out.append((char) ('0' + sym / 10)).append((char) ('0' + sym % 10));
                }
            } else {
                assertTrue(sym >= 0 && sym <= 94, "Unexpected Code B symbol: " + sym);
                out.append((char) (sym + 32));
            }
        }
        return out.toString();
    }

    private static String slice(byte[] modules, int start, int length) {
        var sb = new StringBuilder(length);
        for (int index = 0; index < length; index++) {
            sb.append(modules[start + index] == 1 ? '1' : '0');
        }
        return sb.toString();
    }

    private static Map<String, Integer> buildPatternMap() {
        var map = new HashMap<String, Integer>();
        for (int index = 0; index < Code128Barcode.STOP; index++) {
            map.put(Code128Barcode.PATTERNS[index], index);
        }
        return Map.copyOf(map);
    }
}
