package org.skaldpdf.font;

import org.junit.jupiter.api.Test;
import org.skaldpdf.fonts.SkaldSans;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TrueTypeSubsetTest {
    @Test
    void dropsLayoutTablesAndKeepsACompactGlyphSet() {
        var font = SkaldSans.regular();
        var run = font.glyphRun("Invoice 2026 NOK 1 250.00");
        var glyphs = new LinkedHashSet<Integer>();
        for (var glyph : run.glyphs()) {
            glyphs.add(glyph);
        }
        var subset = font.subsetProgram(glyphs);
        assertTrue(subset.length < 40_000, "compact subset should be well under the 200KB source face: " + subset.length);
        assertTrue(tableNames(subset).contains("glyf"));
        assertTrue(tableNames(subset).contains("cmap"));
        assertTrue(tableNames(subset).contains("post"));
        assertFalse(tableNames(subset).contains("GPOS"));
        assertFalse(tableNames(subset).contains("GSUB"));
        assertFalse(tableNames(subset).contains("GDEF"));
        assertFalse(tableNames(subset).contains("DSIG"));
        assertFalse(tableNames(subset).contains("meta"));
        assertFalse(tableNames(subset).contains("cvt "));
        assertFalse(tableNames(subset).contains("fpgm"));
        assertFalse(tableNames(subset).contains("prep"));
        assertFalse(tableNames(subset).contains("gasp"));
    }

    @Test
    void rejectsMalformedTrueTypeTablesAndCompositeBoundsWithIllegalArgument() {
        var tables = minimalTables(2);

        // Truncated head table must throw IllegalArgumentException, not IndexOutOfBoundsException.
        var truncatedHead = new LinkedHashMap<>(tables);
        truncatedHead.put("head", new byte[10]);
        assertThrows(IllegalArgumentException.class,
            () -> PdfFontFactory.from(assembleFont(truncatedHead), FontWeight.REGULAR));

        // Cmap subtable offset causing 32-bit signed overflow must fail cleanly.
        var overflowCmap = new LinkedHashMap<>(tables);
        var cmapOverflowBytes = tables.get("cmap").clone();
        ByteBuffer.wrap(cmapOverflowBytes).order(ByteOrder.BIG_ENDIAN).putInt(8, 0x7FFF_FFF0);
        overflowCmap.put("cmap", cmapOverflowBytes);
        assertThrows(IllegalArgumentException.class,
            () -> PdfFontFactory.from(assembleFont(overflowCmap), FontWeight.REGULAR));

        // Truncated format 4 and format 12 headers must fail cleanly.
        for (var format : new int[] {4, 12}) {
            var truncatedCmap = new LinkedHashMap<>(tables);
            var shortCmap = new byte[14];
            ByteBuffer.wrap(shortCmap).order(ByteOrder.BIG_ENDIAN)
                .putShort(2, (short) 1).putShort(4, (short) 3).putShort(6, (short) 1)
                .putInt(8, 12).putShort(12, (short) format);
            truncatedCmap.put("cmap", shortCmap);
            assertThrows(IllegalArgumentException.class,
                () -> PdfFontFactory.from(assembleFont(truncatedCmap), FontWeight.REGULAR));
        }

        // Format 4 rangeOffset past the cmap subtable must not read bytes from subsequent tables.
        var oobRangeTables = new LinkedHashMap<>(tables);
        var nonZeroGlyf = new byte[64];
        java.util.Arrays.fill(nonZeroGlyf, (byte) 0x01);
        oobRangeTables.put("glyf", nonZeroGlyf);
        var oobCmap = new byte[4 + 8 + 32];
        var cb = ByteBuffer.wrap(oobCmap).order(ByteOrder.BIG_ENDIAN);
        cb.putShort(2, (short) 1).putShort(4, (short) 3).putShort(6, (short) 1).putInt(8, 12);
        cb.putShort(12, (short) 4).putShort(14, (short) 32).putShort(18, (short) 4);
        cb.putShort(26, (short) 'A').putShort(28, (short) 0xFFFF);
        cb.putShort(32, (short) 'A').putShort(34, (short) 0xFFFF);
        cb.putShort(36, (short) 0).putShort(38, (short) 1);
        cb.putShort(40, (short) 12); // points 8 bytes past subtableEnd into nonZeroGlyf (bytes 0x01, 0x01 -> glyph 257)
        oobRangeTables.put("cmap", oobCmap);
        var oobFont = PdfFontFactory.from(assembleFont(oobRangeTables), FontWeight.REGULAR);
        assertEquals(0, oobFont.glyph('A'));
        assertEquals(0f, oobFont.getWidth("A", 12f));

        // Composite glyph referencing component index >= glyphCount must fail with IllegalArgumentException.
        var badComposite = new LinkedHashMap<>(tables);
        var glyf = new byte[16];
        ByteBuffer.wrap(glyf).order(ByteOrder.BIG_ENDIAN)
            .putShort(0, (short) -1).putShort(10, (short) 0).putShort(12, (short) 99);
        var loca = new byte[12];
        ByteBuffer.wrap(loca).order(ByteOrder.BIG_ENDIAN).putInt(0, 0).putInt(4, 0).putInt(8, 16);
        badComposite.put("glyf", glyf);
        badComposite.put("loca", loca);
        var compositeFont = PdfFontFactory.from(assembleFont(badComposite), FontWeight.REGULAR);
        assertThrows(IllegalArgumentException.class, () -> compositeFont.subsetProgram(Set.of(1)));

        // Unsupported loca format (e.g. 2) must fail with IllegalArgumentException.
        var badLocaFormat = new LinkedHashMap<>(tables);
        var headBadLoca = tables.get("head").clone();
        ByteBuffer.wrap(headBadLoca).order(ByteOrder.BIG_ENDIAN).putShort(50, (short) 2);
        badLocaFormat.put("head", headBadLoca);
        var badLocaFont = PdfFontFactory.from(assembleFont(badLocaFormat), FontWeight.REGULAR);
        assertThrows(IllegalArgumentException.class, () -> badLocaFont.subsetProgram(Set.of(0)));
    }

    private static Map<String, byte[]> minimalTables(int glyphCount) {
        var head = new byte[54];
        ByteBuffer.wrap(head).order(ByteOrder.BIG_ENDIAN)
            .putInt(0, 0x00010000).putShort(18, (short) 1000).putShort(50, (short) 1);
        var hhea = new byte[36];
        ByteBuffer.wrap(hhea).order(ByteOrder.BIG_ENDIAN)
            .putInt(0, 0x00010000).putShort(4, (short) 800).putShort(6, (short) -200).putShort(34, (short) glyphCount);
        var maxp = new byte[6];
        ByteBuffer.wrap(maxp).order(ByteOrder.BIG_ENDIAN)
            .putInt(0, 0x00005000).putShort(4, (short) glyphCount);
        var hmtx = new byte[glyphCount * 4];
        var glyf = new byte[16];
        var loca = new byte[(glyphCount + 1) * 4];
        var cmap = new byte[4 + 8 + 32];
        var cb = ByteBuffer.wrap(cmap).order(ByteOrder.BIG_ENDIAN);
        cb.putShort(2, (short) 1).putShort(4, (short) 3).putShort(6, (short) 1).putInt(8, 12);
        cb.putShort(12, (short) 4).putShort(14, (short) 32).putShort(18, (short) 4);
        cb.putShort(26, (short) 'A').putShort(28, (short) 0xFFFF);
        cb.putShort(32, (short) 'A').putShort(34, (short) 0xFFFF);
        cb.putShort(36, (short) (1 - 'A')).putShort(38, (short) 1);
        var map = new LinkedHashMap<String, byte[]>();
        map.put("cmap", cmap);
        map.put("glyf", glyf);
        map.put("head", head);
        map.put("hhea", hhea);
        map.put("hmtx", hmtx);
        map.put("loca", loca);
        map.put("maxp", maxp);
        return map;
    }

    private static byte[] assembleFont(Map<String, byte[]> tables) {
        var entries = tables.entrySet().stream().sorted(Map.Entry.comparingByKey()).toList();
        int total = 12 + entries.size() * 16;
        for (var entry : entries) {
            total += (entry.getValue().length + 3) & ~3;
        }
        var out = ByteBuffer.allocate(total).order(ByteOrder.BIG_ENDIAN);
        out.putInt(0x00010000).putShort((short) entries.size()).putShort((short) 0)
            .putShort((short) 0).putShort((short) 0);
        int offset = 12 + entries.size() * 16;
        for (var entry : entries) {
            out.put(entry.getKey().getBytes(StandardCharsets.US_ASCII));
            out.putInt(0).putInt(offset).putInt(entry.getValue().length);
            offset += (entry.getValue().length + 3) & ~3;
        }
        offset = 12 + entries.size() * 16;
        for (var entry : entries) {
            out.position(offset);
            out.put(entry.getValue());
            offset += (entry.getValue().length + 3) & ~3;
        }
        return out.array();
    }

    private static Set<String> tableNames(byte[] font) {
        var buffer = ByteBuffer.wrap(font).order(ByteOrder.BIG_ENDIAN);
        var count = Short.toUnsignedInt(buffer.getShort(4));
        var names = new LinkedHashSet<String>();
        for (int index = 0; index < count; index++) {
            var offset = 12 + index * 16;
            names.add(new String(font, offset, 4, StandardCharsets.US_ASCII));
        }
        return names;
    }
}
