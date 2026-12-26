package org.skaldpdf.font;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

final class TrueTypeFont {
    private final byte[] source;
    private final Map<String, Table> tables;
    private final int unitsPerEm;
    private final int glyphCount;
    private final int numberOfHorizontalMetrics;
    private final int[] pdfWidths;
    private final Cmap cmap;
    private final int[] fastGlyphs;
    private final PdfFont.Metrics metrics;
    private final String postScriptName;

    TrueTypeFont(byte[] source) {
        this.source = Objects.requireNonNull(source, "source").clone();
        require(this.source.length >= 12, "Truncated OpenType font");
        var buffer = buffer(this.source);
        var numberOfTables = unsignedShort(buffer, 4);
        require(numberOfTables > 0 && 12L + numberOfTables * 16L <= this.source.length,
            "Invalid OpenType table directory");
        var directory = new LinkedHashMap<String, Table>();
        for (int index = 0; index < numberOfTables; index++) {
            var offset = 12 + index * 16;
            var tag = new String(this.source, offset, 4, java.nio.charset.StandardCharsets.US_ASCII);
            var tableOffset = unsignedInt(buffer, offset + 8);
            var length = unsignedInt(buffer, offset + 12);
            require(tableOffset <= Integer.MAX_VALUE && length <= Integer.MAX_VALUE
                    && tableOffset + length <= this.source.length,
                "OpenType table is outside the font");
            directory.put(tag, new Table((int) tableOffset, (int) length));
        }
        tables = Map.copyOf(directory);
        var head = table("head");
        var maxp = table("maxp");
        var hhea = table("hhea");
        table("glyf");
        table("loca");
        require(head.length >= 54, "Truncated head table");
        require(maxp.length >= 6, "Truncated maxp table");
        require(hhea.length >= 36, "Truncated hhea table");
        unitsPerEm = unsignedShort(buffer, head.offset + 18);
        glyphCount = unsignedShort(buffer, maxp.offset + 4);
        numberOfHorizontalMetrics = unsignedShort(buffer, hhea.offset + 34);
        require(unitsPerEm > 0 && glyphCount > 0 && numberOfHorizontalMetrics > 0,
            "Invalid OpenType metrics");
        pdfWidths = horizontalPdfWidths();
        cmap = readCmap();
        fastGlyphs = new int[0x800];
        for (int codePoint = 0; codePoint < fastGlyphs.length; codePoint++) {
            fastGlyphs[codePoint] = cmap.glyph(codePoint);
        }
        var os2 = tables.get("OS/2");
        var post = tables.get("post");
        var capHeight = os2 != null && os2.length >= 90
            ? signedShort(buffer, os2.offset + 88) : signedShort(buffer, hhea.offset + 4);
        var italicAngle = post != null && post.length >= 8 ? fixed(buffer, post.offset + 4) : 0f;
        var fixedPitch = post != null && post.length >= 16 && unsignedInt(buffer, post.offset + 12) != 0;
        metrics = new PdfFont.Metrics(unitsPerEm,
            signedShort(buffer, head.offset + 36), signedShort(buffer, head.offset + 38),
            signedShort(buffer, head.offset + 40), signedShort(buffer, head.offset + 42),
            signedShort(buffer, hhea.offset + 4), signedShort(buffer, hhea.offset + 6),
            capHeight, italicAngle, fixedPitch);
        postScriptName = readPostScriptName();
    }

    int glyph(int codePoint) {
        return codePoint >= 0 && codePoint < fastGlyphs.length ? fastGlyphs[codePoint] : cmap.glyph(codePoint);
    }

    int pdfWidth(int glyph) {
        require(glyph >= 0 && glyph < pdfWidths.length, "Glyph index is outside the font");
        return pdfWidths[glyph];
    }

    PdfFont.Metrics metrics() {
        return metrics;
    }

    String postScriptName() {
        return postScriptName;
    }

    byte[] subset(Set<Integer> requestedGlyphs) {
        return new TrueTypeSubsetter(source, tables, glyphCount).subset(requestedGlyphs);
    }

    private int[] horizontalPdfWidths() {
        var hmtx = table("hmtx");
        require(hmtx.length >= numberOfHorizontalMetrics * 4, "Truncated hmtx table");
        var result = new int[glyphCount];
        var buffer = buffer(source);
        var last = 0;
        for (int glyph = 0; glyph < glyphCount; glyph++) {
            if (glyph < numberOfHorizontalMetrics) {
                last = Math.round(unsignedShort(buffer, hmtx.offset + glyph * 4) * 1_000f / unitsPerEm);
            }
            result[glyph] = last;
        }
        return result;
    }

    private Cmap readCmap() {
        var cmapTable = table("cmap");
        var buffer = buffer(source);
        require(cmapTable.length >= 4, "Truncated cmap table");
        var count = unsignedShort(buffer, cmapTable.offset + 2);
        var tableEnd = (long) cmapTable.offset + cmapTable.length;
        Format4 format4 = null;
        Format12 format12 = null;
        for (int index = 0; index < count; index++) {
            var record = cmapTable.offset + 4 + index * 8;
            require(record + 8L <= tableEnd, "Truncated cmap records");
            var platform = unsignedShort(buffer, record);
            var encoding = unsignedShort(buffer, record + 2);
            var subtableOffset = unsignedInt(buffer, record + 4);
            var offsetLong = cmapTable.offset + subtableOffset;
            require(offsetLong + 2L <= tableEnd, "cmap subtable is outside the table");
            var offset = (int) offsetLong;
            var format = unsignedShort(buffer, offset);
            if (format == 12 && (platform == 0 || platform == 3) && format12 == null) {
                format12 = new Format12(source, offset, (int) tableEnd);
            } else if (format == 4 && (platform == 0 || platform == 3)
                && (encoding == 1 || encoding == 10 || platform == 0) && format4 == null) {
                format4 = new Format4(source, offset, (int) tableEnd);
            }
        }
        require(format4 != null || format12 != null, "Font has no supported Unicode cmap");
        var bmp = format4;
        var full = format12;
        return codePoint -> {
            var glyph = full == null ? 0 : full.glyph(codePoint);
            if (glyph == 0 && bmp != null) {
                glyph = bmp.glyph(codePoint);
            }
            return glyph >= 0 && glyph < glyphCount ? glyph : 0;
        };
    }

    private String readPostScriptName() {
        var nameTable = tables.get("name");
        if (nameTable == null || nameTable.length < 6) {
            return "Embedded";
        }
        var buffer = buffer(source);
        var count = unsignedShort(buffer, nameTable.offset + 2);
        var stringOffset = unsignedShort(buffer, nameTable.offset + 4);
        String fallback = null;
        for (int index = 0; index < count; index++) {
            var record = nameTable.offset + 6 + index * 12;
            if (record + 12 > nameTable.offset + nameTable.length) {
                break;
            }
            var nameId = unsignedShort(buffer, record + 6);
            if (nameId != 6) {
                continue;
            }
            var platform = unsignedShort(buffer, record);
            var encoding = unsignedShort(buffer, record + 2);
            var length = unsignedShort(buffer, record + 8);
            var offset = nameTable.offset + stringOffset + unsignedShort(buffer, record + 10);
            if (offset < 0 || offset + length > nameTable.offset + nameTable.length) {
                continue;
            }
            var decoded = decodeName(platform, encoding, offset, length);
            if (decoded.isBlank()) {
                continue;
            }
            if (platform == 3 && encoding == 1) {
                return decoded;
            }
            fallback = decoded;
        }
        return fallback == null ? "Embedded" : fallback;
    }

    private String decodeName(int platform, int encoding, int offset, int length) {
        if (platform == 0 || platform == 3) {
            var characters = new StringBuilder(length / 2);
            for (int index = 0; index + 1 < length; index += 2) {
                var code = ((source[offset + index] & 0xff) << 8) | (source[offset + index + 1] & 0xff);
                if (code != 0) {
                    characters.append((char) code);
                }
            }
            return characters.toString();
        }
        return new String(source, offset, length, java.nio.charset.StandardCharsets.ISO_8859_1);
    }

    private Table table(String name) {
        var result = tables.get(name);
        if (result == null) {
            throw new IllegalArgumentException("Required OpenType table is missing: " + name);
        }
        return result;
    }

    static ByteBuffer buffer(byte[] bytes) {
        return ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN);
    }

    static int unsignedShort(ByteBuffer buffer, int offset) {
        return Short.toUnsignedInt(buffer.getShort(offset));
    }

    static int signedShort(ByteBuffer buffer, int offset) {
        return buffer.getShort(offset);
    }

    static long unsignedInt(ByteBuffer buffer, int offset) {
        return Integer.toUnsignedLong(buffer.getInt(offset));
    }

    private static float fixed(ByteBuffer buffer, int offset) {
        return buffer.getInt(offset) / 65536f;
    }

    static void require(boolean condition, String message) {
        if (!condition) {
            throw new IllegalArgumentException(message);
        }
    }

    record Table(int offset, int length) {
    }

    private interface Cmap {
        int glyph(int codePoint);
    }

    private static final class Format12 implements Cmap {
        private final long[] starts;
        private final long[] ends;
        private final long[] startGlyphs;

        Format12(byte[] bytes, int offset, int tableEnd) {
            require(offset + 16L <= tableEnd, "Invalid cmap format 12");
            var buffer = buffer(bytes);
            var length = unsignedInt(buffer, offset + 4);
            var groups = unsignedInt(buffer, offset + 12);
            require(length <= Integer.MAX_VALUE && groups <= Integer.MAX_VALUE
                && offset + length <= tableEnd && 16L + groups * 12L <= length, "Invalid cmap format 12");
            starts = new long[(int) groups];
            ends = new long[(int) groups];
            startGlyphs = new long[(int) groups];
            for (int index = 0; index < starts.length; index++) {
                var group = offset + 16 + index * 12;
                starts[index] = unsignedInt(buffer, group);
                ends[index] = unsignedInt(buffer, group + 4);
                startGlyphs[index] = unsignedInt(buffer, group + 8);
            }
        }

        @Override
        public int glyph(int codePoint) {
            if (codePoint < 0) {
                return 0;
            }
            var low = 0;
            var high = starts.length - 1;
            while (low <= high) {
                var middle = (low + high) >>> 1;
                if (codePoint < starts[middle]) {
                    high = middle - 1;
                } else if (codePoint > ends[middle]) {
                    low = middle + 1;
                } else {
                    var mapped = startGlyphs[middle] + (codePoint - starts[middle]);
                    return mapped >= 0 && mapped <= Integer.MAX_VALUE ? (int) mapped : 0;
                }
            }
            return 0;
        }
    }

    private static final class Format4 implements Cmap {
        private final byte[] bytes;
        private final int subtableEnd;
        private final int segmentCount;
        private final int endCodes;
        private final int startCodes;
        private final int deltas;
        private final int rangeOffsets;
        private final boolean sortedEndCodes;

        Format4(byte[] bytes, int offset, int tableEnd) {
            require(offset + 16L <= tableEnd, "Invalid cmap format 4");
            this.bytes = bytes;
            var buffer = buffer(bytes);
            var length = unsignedShort(buffer, offset + 2);
            require(offset + length <= tableEnd && length >= 16, "Invalid cmap format 4");
            subtableEnd = offset + length;
            segmentCount = unsignedShort(buffer, offset + 6) / 2;
            endCodes = offset + 14;
            startCodes = endCodes + segmentCount * 2 + 2;
            deltas = startCodes + segmentCount * 2;
            rangeOffsets = deltas + segmentCount * 2;
            require(rangeOffsets + segmentCount * 2 <= subtableEnd, "Truncated cmap format 4");
            var sorted = true;
            var previousEnd = -1;
            for (int segment = 0; segment < segmentCount; segment++) {
                var end = u16(bytes, endCodes + segment * 2);
                if (end < previousEnd) {
                    sorted = false;
                    break;
                }
                previousEnd = end;
            }
            sortedEndCodes = sorted;
        }

        @Override
        public int glyph(int codePoint) {
            if (codePoint < 0 || codePoint > 0xffff) {
                return 0;
            }
            var segment = findSegment(codePoint);
            if (segment < 0) {
                return 0;
            }
            var start = u16(bytes, startCodes + segment * 2);
            if (codePoint < start) {
                return 0;
            }
            var delta = (short) u16(bytes, deltas + segment * 2);
            var range = u16(bytes, rangeOffsets + segment * 2);
            if (range == 0) {
                return (codePoint + delta) & 0xffff;
            }
            var glyphOffset = rangeOffsets + segment * 2 + range + (codePoint - start) * 2;
            if (glyphOffset < rangeOffsets || glyphOffset + 2 > subtableEnd) {
                return 0;
            }
            var glyph = u16(bytes, glyphOffset);
            return glyph == 0 ? 0 : (glyph + delta) & 0xffff;
        }

        private int findSegment(int codePoint) {
            if (sortedEndCodes) {
                var low = 0;
                var high = segmentCount - 1;
                var match = -1;
                while (low <= high) {
                    var middle = (low + high) >>> 1;
                    if (codePoint <= u16(bytes, endCodes + middle * 2)) {
                        match = middle;
                        high = middle - 1;
                    } else {
                        low = middle + 1;
                    }
                }
                return match;
            }
            for (int segment = 0; segment < segmentCount; segment++) {
                if (codePoint <= u16(bytes, endCodes + segment * 2)) {
                    return segment;
                }
            }
            return -1;
        }

        private static int u16(byte[] data, int position) {
            return ((data[position] & 0xff) << 8) | (data[position + 1] & 0xff);
        }
    }
}
