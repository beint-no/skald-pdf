package org.skaldpdf.pdf;

import static org.skaldpdf.pdf.CosValue.*;

import org.jspecify.annotations.Nullable;
import org.skaldpdf.geom.PageSize;
import org.skaldpdf.geom.Rectangle;
import org.skaldpdf.image.ImageData;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

/**
 * Bounded parser for the structural PDF subset needed by page composition. It
 * accepts classic xref tables, xref streams, object streams, and revision
 * chains, while treating all actions and page content as inert data.
 */
final class NativePdfParser {
    private static final int MAXIMUM_SOURCE_BYTES = 256 * 1024 * 1024;
    private static final int MAXIMUM_OBJECTS = 1_000_000;
    private static final int MAXIMUM_PAGES = 100_000;
    private static final int MAXIMUM_DEPTH = 128;
    private static final int MAXIMUM_DECODED_STRUCTURAL_BYTES = 128 * 1024 * 1024;
    private static final int STARTXREF_SEARCH_BYTES = 1024 * 1024;
    private static final byte[] PDF_HEADER_PREFIX = "%PDF-".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] ENDSTREAM_TOKEN = "endstream".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] STARTXREF_TOKEN = "startxref".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] FOUR_ZEROS = new byte[4];
    private static final Set<String> LOSSLESS_RECOMPRESS_FILTERS = Set.of(
        "FlateDecode", "Fl", "ASCIIHexDecode", "AHx", "ASCII85Decode", "A85"
    );
    private static final Set<String> BROTLI_RECOMPRESS_FILTERS = Set.of(
        "", "FlateDecode", "Fl", "BrotliDecode", "ASCIIHexDecode", "AHx", "ASCII85Decode", "A85"
    );
    private static final Set<String> PREDICTED_FILTERS = Set.of("FlateDecode", "Fl", "BrotliDecode");
    private static final List<String> CONFORMANCE_MARKERS = List.of(
        "pdfaid:", "pdfxid:", "pdfuaid:", "pdfeid:", "pdfvtid:",
        "pdfa/ns/id", "pdfx/ns/id", "pdfua/ns/id", "pdfe/ns/id", "pdfvt/ns/id"
    );
    private static final List<String> FONT_PROGRAM_KEYS = List.of("FontFile", "FontFile2", "FontFile3");

    private final byte[] source;
    private final String headerVersion;
    private final Map<Integer, ObjectLocation> locations = new LinkedHashMap<>();
    private final Map<CosReference, CosValue> objects = new HashMap<>();
    private final Set<CosReference> resolving = new HashSet<>();
    private CosReference root;
    private CosDictionary trailer;
    private @Nullable CosValue encryptEntry;
    private @Nullable CosValue idEntry;
    private boolean encrypted;
    private @Nullable StandardDecryption decryption;
    private boolean hasPreviousRevision;
    private final int startXref;
    private final List<ImportedPage> pages;
    private Set<CosStream> maskStreams;
    private java.util.IdentityHashMap<CosStream, Integer> maskUses;
    private ImagePlacements imagePlacements;
    private FontGlyphUsage.Usage fontUsage;
    private @Nullable DocumentGraph documentGraph;
    private @Nullable Set<CanonicalRewriteConstraint> canonicalRewriteConstraints;

    NativePdfParser(byte[] source) {
        this(source, true);
    }

    static NativePdfParser fromOwned(byte[] source) {
        return new NativePdfParser(source, false);
    }

    private NativePdfParser(byte[] source, boolean copy) {
        if (source == null || source.length < 8 || source.length > MAXIMUM_SOURCE_BYTES) {
            throw new IllegalArgumentException("PDF input size is outside the supported range");
        }
        this.source = copy ? source.clone() : source;
        require(startsWith(this.source, 0, PDF_HEADER_PREFIX), "Input does not have a PDF header");
        headerVersion = new String(this.source, 5, 3, StandardCharsets.US_ASCII);
        require(isSupportedHeaderVersion(headerVersion), "Unsupported PDF header version");
        startXref = intExact(findStartXref(), "startxref offset");
        readCrossReferences(startXref);
        if (encrypted) {
            var encrypt = dictionary(resolve(encryptEntry), "trailer Encrypt");
            var id = resolve(idEntry) instanceof CosArray ids && !ids.values().isEmpty()
                && resolve(ids.values().getFirst()) instanceof CosString first ? first.bytes() : new byte[0];
            decryption = StandardDecryption.withoutPassword(encrypt, id, this::resolve);
        }
        require(root != null, "PDF trailer has no Root reference");
        pages = List.copyOf(readPages());
    }

    private static final byte[] BYTE_RANGE_TOKEN = "/ByteRange".getBytes(StandardCharsets.US_ASCII);

    static boolean containsSealedSignature(byte[] pdf) {
        var limit = pdf.length - BYTE_RANGE_TOKEN.length;
        for (int index = 0; index <= limit; index++) {
            if (pdf[index] != '/' || !matchesAscii(pdf, index, BYTE_RANGE_TOKEN)) {
                continue;
            }
            var cursor = skipByteRangeWhitespace(pdf, index + BYTE_RANGE_TOKEN.length);
            if (cursor >= pdf.length || pdf[cursor] != '[') {
                continue;
            }
            cursor = skipByteRangeWhitespace(pdf, cursor + 1);
            var end1 = scanAsciiDigits(pdf, cursor);
            var n1 = parseUnsignedLongOrNegative(pdf, cursor, end1);
            if (n1 < 0) {
                continue;
            }
            cursor = skipByteRangeWhitespace(pdf, end1);
            if (cursor == end1) {
                continue;
            }
            var end2 = scanAsciiDigits(pdf, cursor);
            var n2 = parseUnsignedLongOrNegative(pdf, cursor, end2);
            if (n2 < 0) {
                continue;
            }
            cursor = skipByteRangeWhitespace(pdf, end2);
            if (cursor == end2) {
                continue;
            }
            var end3 = scanAsciiDigits(pdf, cursor);
            var n3 = parseUnsignedLongOrNegative(pdf, cursor, end3);
            if (n3 < 0) {
                continue;
            }
            cursor = skipByteRangeWhitespace(pdf, end3);
            if (cursor == end3) {
                continue;
            }
            var end4 = scanAsciiDigits(pdf, cursor);
            var n4 = parseUnsignedLongOrNegative(pdf, cursor, end4);
            if (n4 < 0) {
                continue;
            }
            cursor = skipByteRangeWhitespace(pdf, end4);
            if (cursor < pdf.length && pdf[cursor] == ']' && n2 > 0 && n4 > 0) {
                return true;
            }
        }
        return false;
    }

    private static boolean matchesAscii(byte[] data, int offset, byte[] token) {
        for (int index = 0; index < token.length; index++) {
            if (data[offset + index] != token[index]) {
                return false;
            }
        }
        return true;
    }

    private static int skipByteRangeWhitespace(byte[] data, int start) {
        var cursor = start;
        while (cursor < data.length) {
            var value = data[cursor];
            if (value != ' ' && value != '\t' && value != '\n' && value != '\r' && value != '\f'
                && value != 0x0b && value != 0) {
                break;
            }
            cursor++;
        }
        return cursor;
    }

    private static int scanAsciiDigits(byte[] data, int start) {
        var cursor = start;
        while (cursor < data.length && data[cursor] >= '0' && data[cursor] <= '9') {
            cursor++;
        }
        return cursor;
    }

    private static long parseUnsignedLongOrNegative(byte[] data, int start, int end) {
        if (start >= end) {
            return -1;
        }
        long value = 0;
        for (int index = start; index < end; index++) {
            var digit = data[index] - '0';
            if (value > (Long.MAX_VALUE - digit) / 10) {
                return -1;
            }
            value = value * 10 + digit;
        }
        return value;
    }

    /** Whether the file is encrypted; its objects are then read decrypted and must not be rewritten. */
    boolean encrypted() {
        return encrypted;
    }

    int startXref() {
        return startXref;
    }

    CosReference catalogReference() {
        return root;
    }

    CosDictionary trailer() {
        return trailer;
    }

    byte[] canonicalHeader() {
        var version = headerVersion.equals("2.0") || headerVersion.compareTo("1.5") >= 0
            ? headerVersion : "1.5";
        return ("%PDF-" + version + "\n%\u00e2\u00e3\u00cf\u00d3\n").getBytes(StandardCharsets.ISO_8859_1);
    }

    /**
     * Hashes the complete object graph reachable from the final trailer without
     * depending on source object numbers or dictionary ordering. Stream bytes
     * are hashed as encoded data; callers may provide the exact image streams
     * that a canonical rewrite is expected to substitute.
     */
    byte[] semanticDigest(IdentityHashMap<CosStream, CosStream> replacements) {
        return semanticDigest(replacements, Map.of());
    }

    byte[] semanticDigest(IdentityHashMap<CosStream, CosStream> replacements,
                          Map<CosReference, CosReference> referenceAliases) {
        return new SemanticDigest(replacements, referenceAliases).digest();
    }

    byte[] semanticDigest(IdentityHashMap<CosStream, CosStream> replacements,
                          Map<CosReference, CosReference> aliases, CosDictionary catalogOverride) {
        return new SemanticDigest(replacements, aliases, catalogOverride).digest();
    }

    boolean usesBrotli() {
        for (var stream : documentGraph().streams()) {
            if (filterNames(stream.dictionary().get("Filter")).contains("BrotliDecode")) {
                return true;
            }
        }
        return false;
    }

    boolean isSafeForCanonicalOptimization() {
        return canonicalRewriteConstraints().isEmpty();
    }

    Set<CanonicalRewriteConstraint> canonicalRewriteConstraints() {
        if (canonicalRewriteConstraints == null) {
            var constraints = EnumSet.noneOf(CanonicalRewriteConstraint.class);
            if (isLinearized()) {
                constraints.add(CanonicalRewriteConstraint.LINEARIZATION);
            }
            if (hasPreviousRevision) {
                constraints.add(CanonicalRewriteConstraint.INCREMENTAL_HISTORY);
            }
            if (hasConformanceProfile()) {
                constraints.add(CanonicalRewriteConstraint.CONFORMANCE_PROFILE);
            }
            if (hasSignatureDictionary()) {
                constraints.add(CanonicalRewriteConstraint.DIGITAL_SIGNATURE);
            }
            // A declared profile alone may be waived by the optimizer, so it still needs the stream check.
            if ((constraints.isEmpty() || constraints.equals(EnumSet.of(CanonicalRewriteConstraint.CONFORMANCE_PROFILE)))
                && hasMalformedCompressedStream()) {
                constraints.add(CanonicalRewriteConstraint.MALFORMED_STREAM);
            }
            canonicalRewriteConstraints = Set.copyOf(constraints);
        }
        return canonicalRewriteConstraints;
    }

    int maximumObjectNumber() {
        return locations.keySet().stream().mapToInt(Integer::intValue).max().orElse(0);
    }

    List<CosReference> acroFormFields() {
        var catalog = dictionary(resolve(root), "catalog");
        if (catalog.get("AcroForm") == null) {
            return List.of();
        }
        var acroForm = dictionary(resolve(catalog.get("AcroForm")), "AcroForm");
        if (acroForm.get("Fields") == null) {
            return List.of();
        }
        var fields = array(resolve(acroForm.get("Fields")), "AcroForm Fields");
        var result = new ArrayList<CosReference>();
        for (var item : fields.values()) {
            if (item instanceof CosReference reference) {
                result.add(reference);
            }
        }
        return List.copyOf(result);
    }

    List<ImportedPage> pages() {
        return pages;
    }

    CosDictionary catalog() {
        return dictionary(resolve(root), "catalog");
    }

    /** Drawn glyphs and CIDs of every fully followed composite TrueType font ({@link FontGlyphUsage}), computed once. */
    FontGlyphUsage.Usage fontUsage() {
        if (fontUsage == null) {
            try {
                fontUsage = FontGlyphUsage.analyze(this);
            } catch (RuntimeException unfollowable) {
                fontUsage = FontGlyphUsage.Usage.NONE;
            }
        }
        return fontUsage;
    }

    /**
     * The {@code /CIDToGIDMap} with every CID outside {@code usedCids} mapped to glyph 0,
     * Flate-encoded; the original stream when it is not plain Flate or unfiltered, or
     * would not shrink. The map keeps its length: readers differ for CIDs past its end
     * (MuPDF treats them as glyph IDs), and the zeros compress to almost nothing.
     */
    CosStream prunedCidToGidMap(CosStream stream, java.util.BitSet usedCids, int compressionLevel) {
        var dictionary = stream.dictionary();
        if (dictionary.get("F") != null || dictionary.get("FFilter") != null
            || dictionary.get("FDecodeParms") != null || dictionary.get("DecodeParms") != null) {
            return stream;
        }
        var filters = filterNames(dictionary.get("Filter"));
        if (!filters.isEmpty() && (filters.size() != 1 || !losslessCompressionFilter(filters.getFirst()))) {
            return stream;
        }
        byte[] map;
        try {
            map = decoded(stream, "CIDToGIDMap");
        } catch (RuntimeException malformed) {
            return stream;
        }
        var pruned = new byte[map.length];
        for (int cid = usedCids.nextSetBit(0); cid >= 0 && 2 * cid + 1 < map.length; cid = usedCids.nextSetBit(cid + 1)) {
            pruned[2 * cid] = map[2 * cid];
            pruned[2 * cid + 1] = map[2 * cid + 1];
        }
        var encoded = deflate(pruned, compressionLevel);
        if (encoded.length >= stream.encodedLength()) {
            return stream;
        }
        var values = new LinkedHashMap<String, CosValue>(dictionary.values());
        values.remove("Length");
        values.put("Filter", new CosName("FlateDecode"));
        return CosStream.fromOwned(new CosDictionary(values), encoded);
    }

    /** Placement analysis of every page, computed once per parsed document. */
    ImagePlacements imagePlacements() {
        if (imagePlacements == null) {
            imagePlacements = ImagePlacements.analyze(this);
        }
        return imagePlacements;
    }

    List<EmbeddedImage> imageXObjects(ImportedPage page, int pageNumber) {
        var resourcesValue = page.dictionary().get("Resources");
        if (resourcesValue == null) {
            return List.of();
        }
        var result = new ArrayList<EmbeddedImage>();
        imageXObjects(resourcesValue, pageNumber, "", result,
            java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>()), 0);
        return List.copyOf(result);
    }

    private void imageXObjects(CosValue resourcesValue, int pageNumber, String path,
                               List<EmbeddedImage> result, Set<CosStream> visitedForms, int depth) {
        require(depth <= MAXIMUM_DEPTH, "Form XObject nesting is too deep");
        var resources = dictionary(resolve(resourcesValue), "page Resources");
        var xobjects = resources.get("XObject");
        if (xobjects == null) {
            return;
        }
        var dictionary = dictionary(resolve(xobjects), "XObject");
        for (var entry : dictionary.values().entrySet()) {
            var resolved = resolve(entry.getValue());
            if (!(resolved instanceof CosStream stream)) {
                continue;
            }
            var subtype = stream.dictionary().get("Subtype");
            if (!(resolve(subtype) instanceof CosName name)) {
                continue;
            }
            var resourceName = path.isEmpty() ? entry.getKey() : path + "/" + entry.getKey();
            if (name.value().equals("Image")) {
                result.add(embeddedImage(pageNumber, resourceName, stream));
            } else if (name.value().equals("Form") && visitedForms.add(stream)) {
                var nestedResources = stream.dictionary().get("Resources");
                if (nestedResources != null) {
                    imageXObjects(nestedResources, pageNumber, resourceName, result, visitedForms, depth + 1);
                }
            }
        }
    }

    byte[] contentBytes(ImportedPage page) {
        var contents = resolve(page.dictionary().get("Contents"));
        if (contents instanceof CosStream stream) {
            return decoded(stream, "page contents");
        }
        if (contents instanceof CosArray array) {
            if (array.values().size() == 1 && resolve(array.values().getFirst()) instanceof CosStream single) {
                return decoded(single, "page contents");
            }
            var output = new ByteArrayOutputStream();
            for (var item : array.values()) {
                var resolved = resolve(item);
                if (resolved instanceof CosStream stream) {
                    var part = decoded(stream, "page contents");
                    var separator = output.size() > 0 ? 1L : 0L;
                    require(output.size() + separator + part.length <= MAXIMUM_DECODED_STRUCTURAL_BYTES,
                        "page contents exceeds the decoded size limit");
                    if (separator > 0) {
                        output.write('\n');
                    }
                    output.writeBytes(part);
                }
            }
            return output.toByteArray();
        }
        return new byte[0];
    }

    byte[] decodedStream(CosStream stream, String description) {
        return decoded(stream, description);
    }

    /**
     * The TrueType program without hinting and layout tables and, when {@code usedGlyphs}
     * is known, without the outlines and metrics of glyphs no page draws, and, when
     * {@code selectedByGlyphId}, without character tables ({@link TrueTypePrograms}). Flate-encoded with an updated {@code /Length1}; the
     * original stream when it is not a plain unencrypted Flate or unfiltered TrueType
     * program or would not shrink.
     */
    CosStream optimizedTrueTypeProgram(CosStream stream, boolean removeHinting,
                                       java.util.@org.jspecify.annotations.Nullable BitSet usedGlyphs,
                                       boolean selectedByGlyphId, int compressionLevel) {
        var dictionary = stream.dictionary();
        if (dictionary.get("F") != null || dictionary.get("FFilter") != null
            || dictionary.get("FDecodeParms") != null || dictionary.get("DecodeParms") != null) {
            return stream;
        }
        var filters = filterNames(dictionary.get("Filter"));
        if (!filters.isEmpty() && (filters.size() != 1 || !losslessCompressionFilter(filters.getFirst()))) {
            return stream;
        }
        byte[] program;
        try {
            program = decoded(stream, "TrueType program");
        } catch (RuntimeException malformed) {
            return stream;
        }
        var stripped = program;
        if (removeHinting) {
            var withoutHinting = TrueTypePrograms.withoutHinting(stripped);
            stripped = withoutHinting == null ? stripped : withoutHinting;
        }
        if (usedGlyphs != null) {
            var withoutUnused = TrueTypePrograms.withoutUnusedGlyphs(stripped, usedGlyphs);
            stripped = withoutUnused == null ? stripped : withoutUnused;
        }
        if (selectedByGlyphId) {
            var withoutCharacters = TrueTypePrograms.withoutCharacterTables(stripped);
            stripped = withoutCharacters == null ? stripped : withoutCharacters;
        }
        if (stripped == program) {
            return stream;
        }
        var encoded = deflate(stripped, compressionLevel);
        if (encoded.length >= stream.encodedLength()) {
            return stream;
        }
        var values = new LinkedHashMap<String, CosValue>(dictionary.values());
        values.remove("Length");
        values.put("Filter", new CosName("FlateDecode"));
        values.put("Length1", new CosNumber(Integer.toString(stripped.length)));
        return CosStream.fromOwned(new CosDictionary(values), encoded);
    }

    CosStream compressStreamLosslessly(CosStream stream, int compressionLevel) {
        var dictionary = stream.dictionary();
        if (dictionary.get("F") != null || dictionary.get("FFilter") != null
            || dictionary.get("FDecodeParms") != null) {
            return stream;
        }
        var filters = filterNames(dictionary.get("Filter"));
        var unfiltered = filters.isEmpty();
        if (!unfiltered && (filters.size() != 1 || !LOSSLESS_RECOMPRESS_FILTERS.contains(filters.getFirst()))) {
            return stream;
        }
        var flate = !unfiltered && isFlateFilter(filters.getFirst());
        if (!flate && !identityDecodeParameters(dictionary.get("DecodeParms"))) {
            return stream;
        }
        var originalLength = stream.encodedLength();
        if (originalLength < 256) {
            return stream;
        }
        if (flate && stream.deflateLevelHint() == 3) {
            return stream;
        }
        byte[] decoded;
        try {
            decoded = unfiltered ? stream.encodedBytes() : switch (filters.getFirst()) {
                case "FlateDecode", "Fl" -> inflate(stream, "stream recompression");
                case "ASCIIHexDecode", "AHx" -> asciiHex(stream.encodedBytes(), "stream recompression");
                case "ASCII85Decode", "A85" -> ascii85(stream.encodedBytes(), "stream recompression");
                default -> throw new AssertionError("Filtered stream was not screened");
            };
        } catch (RuntimeException malformed) {
            return stream;
        }
        // Every stream, images included, is tried at the writer's level: logos and rendered
        // graphics often shrink a third at level 9 compared with the default producers write,
        // and a sample of the start (often blank margin) does not predict that.
        var compressed = deflate(decoded, compressionLevel);
        if (compressed.length + 64 >= originalLength
            || !Arrays.equals(decoded, inflate(compressed, "stream recompression verification"))) {
            return stream;
        }
        if (flate) {
            return CosStream.fromOwned(dictionary, compressed);
        }
        var values = new LinkedHashMap<String, CosValue>(dictionary.values());
        values.put("Filter", new CosName("FlateDecode"));
        values.remove("DecodeParms");
        return CosStream.fromOwned(new CosDictionary(values), compressed);
    }

    CosStream compressStreamLosslessly(CosStream stream, Compression compression) {
        if (!compression.brotli()) {
            return compressStreamLosslessly(stream, compression.deflateLevel());
        }
        var dictionary = stream.dictionary();
        if (dictionary.get("F") != null || dictionary.get("FFilter") != null || dictionary.get("FDecodeParms") != null) {
            return stream;
        }
        var filters = filterNames(dictionary.get("Filter"));
        var originalLength = stream.encodedLength();
        if (filters.size() > 1 || originalLength < 256) {
            return stream;
        }
        var filter = filters.isEmpty() ? "" : filters.getFirst();
        if (!BROTLI_RECOMPRESS_FILTERS.contains(filter)) {
            return stream;
        }
        var predicted = PREDICTED_FILTERS.contains(filter);
        if (!predicted && !identityDecodeParameters(dictionary.get("DecodeParms"))) {
            return stream;
        }
        byte[] decoded;
        try {
            decoded = switch (filter) {
                case "FlateDecode", "Fl" -> inflate(stream, "Brotli recompression");
                case "BrotliDecode" -> BrotliCodecs.decode(stream.encodedBytes(), MAXIMUM_DECODED_STRUCTURAL_BYTES);
                case "ASCIIHexDecode", "AHx" -> asciiHex(stream.encodedBytes(), "Brotli recompression");
                case "ASCII85Decode", "A85" -> ascii85(stream.encodedBytes(), "Brotli recompression");
                default -> stream.encodedBytes();
            };
        } catch (RuntimeException malformed) {
            return stream;
        }
        var compressed = compression.brotliEncode(decoded);
        if (compressed.length + 64 >= originalLength) {
            return stream;
        }
        require(Arrays.equals(decoded, BrotliCodecs.decode(compressed, MAXIMUM_DECODED_STRUCTURAL_BYTES)),
            "Brotli recompression verification failed");
        var values = new LinkedHashMap<>(dictionary.values());
        values.put("Filter", new CosName("BrotliDecode"));
        if (!predicted) {
            values.remove("DecodeParms");
        }
        return CosStream.fromOwned(new CosDictionary(values), compressed);
    }

    private boolean identityDecodeParameters(CosValue value) {
        if (value == null) {
            return true;
        }
        var resolved = resolve(value);
        if (resolved instanceof CosNull) {
            return true;
        }
        if (resolved instanceof CosArray array) {
            return array.values().isEmpty() || array.values().stream().allMatch(this::identityDecodeParameters);
        }
        if (!(resolved instanceof CosDictionary parameters)) {
            return false;
        }
        var predictor = parameters.get("Predictor");
        return predictor == null || resolve(predictor) instanceof CosNumber number
            && number.lexicalValue().equals("1");
    }

    private static byte[] deflate(byte[] bytes, int compressionLevel) {
        var output = new ByteArrayOutputStream(Math.max(64, bytes.length / 2));
        try (var deflater = new Deflater(compressionLevel);
             var compressed = new DeflaterOutputStream(output, deflater)) {
            compressed.write(bytes);
        } catch (IOException impossible) {
            throw new AssertionError(impossible);
        }
        return output.toByteArray();
    }

    ImageData decodeImage(CosStream stream) {
        var dictionary = stream.dictionary();
        var width = integer(resolve(dictionary.get("Width")), "image Width");
        var height = integer(resolve(dictionary.get("Height")), "image Height");
        var bits = dictionary.get("BitsPerComponent") == null ? 8
            : integer(resolve(dictionary.get("BitsPerComponent")), "image BitsPerComponent");
        require(width > 0 && height > 0, "Image dimensions must be positive");
        require(bits == 8, "Only 8-bit images can be decoded");
        var filters = filterNames(dictionary.get("Filter"));
        var jpeg = !filters.isEmpty() && isDctFilter(filters.getLast());
        var jxl = !filters.isEmpty() && filters.getLast().equals("JXLDecode");
        var data = decodeFilters(stream, "image", jpeg || jxl);
        if (jxl) {
            var decoded = org.skaldpdf.image.JpegXlCodecs.decode(data);
            require(decoded.width() == width && decoded.height() == height, "JPEG XL dimensions disagree with image dictionary");
            var colorSpace = colorSpaceName(dictionary.get("ColorSpace"));
            require(colorSpace.equals("DeviceRGB") && decoded.components() == 3
                || colorSpace.equals("DeviceGray") && decoded.components() == 1,
                "Experimental JPEG XL supports explicit DeviceRGB/DeviceGray only");
            return decoded;
        }
        if (jpeg) {
            return ImageData.fromJpeg(data);
        }
        var colorSpaceValue = dictionary.get("ColorSpace");
        var colorSpace = colorSpaceName(colorSpaceValue);
        return switch (colorSpace) {
            case "DeviceRGB" -> ImageData.fromRgb(width, height, data);
            case "DeviceGray" -> ImageData.fromGray(width, height, data);
            case "ICCBased" -> switch (imageColorComponents(colorSpaceValue)) {
                case 3 -> ImageData.fromRgb(width, height, data);
                default -> throw new IllegalArgumentException("Unsupported ICC image component count");
            };
            default -> throw new IllegalArgumentException("Unsupported image color space " + colorSpace);
        };
    }

    private EmbeddedImage embeddedImage(int pageNumber, String resourceName, CosStream stream) {
        var dictionary = stream.dictionary();
        var width = integer(resolve(dictionary.get("Width")), "image Width");
        var height = integer(resolve(dictionary.get("Height")), "image Height");
        var bits = dictionary.get("BitsPerComponent") == null ? 8
            : integer(resolve(dictionary.get("BitsPerComponent")), "image BitsPerComponent");
        var filters = filterNames(dictionary.get("Filter"));
        var filter = filters.isEmpty() ? "None" : String.join("+", filters);
        var jpeg = filters.contains("DCTDecode") || filters.contains("DCT");
        var colorSpaceValue = dictionary.get("ColorSpace");
        var colorSpace = colorSpaceName(colorSpaceValue);
        var components = imageColorComponents(colorSpaceValue);
        var softMask = dictionary.get("SMask");
        var hasSoftMask = softMask != null && !isName(softMask, "None");
        var safe = supportedImageFilters(filters, jpeg)
            && width > 0 && height > 0
            && bits == 8 && components > 0
            && identityImageDecode(dictionary.get("Decode"), components)
            && safeSoftMask(softMask)
            && !hasAny(dictionary, "F", "FFilter", "FDecodeParms",
                "Mask", "Metadata", "Alternates", "OPI", "Matte", "SMaskInData")
            && !booleanValue(dictionary.get("ImageMask"))
            && !maskStreams().contains(stream);
        return new EmbeddedImage(pageNumber, resourceName, width, height, filter,
            colorSpace, bits, jpeg, safe, hasSoftMask && safe, this, stream);
    }

    /**
     * Images that another image uses as its SMask or Mask. Some producers also list
     * them as page XObjects; replacing one as a standalone image would turn a
     * one-channel mask into RGB, which readers reject, so they stay byte exact.
     */
    private Set<CosStream> maskStreams() {
        if (maskStreams == null) {
            var masks = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<CosStream, Boolean>());
            var visited = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<CosStream, Boolean>());
            maskUses = new java.util.IdentityHashMap<>();
            for (var page : pages) {
                collectMaskStreams(page.dictionary().get("Resources"), masks, visited);
            }
            maskStreams = masks;
        }
        return maskStreams;
    }

    private void collectMaskStreams(CosValue initialResources, Set<CosStream> masks, Set<CosStream> visited) {
        if (initialResources == null) {
            return;
        }
        var pending = new ArrayDeque<CosValue>();
        pending.addLast(initialResources);
        while (!pending.isEmpty()) {
            var resourcesValue = pending.removeLast();
            if (!(resolve(resourcesValue) instanceof CosDictionary resources)
                || resources.get("XObject") == null
                || !(resolve(resources.get("XObject")) instanceof CosDictionary xobjects)) {
                continue;
            }
            for (var value : xobjects.values().values()) {
                if (!(resolve(value) instanceof CosStream stream) || !visited.add(stream)) {
                    continue;
                }
                var dictionary = stream.dictionary();
                for (var key : List.of("SMask", "Mask")) {
                    if (dictionary.get(key) != null && resolve(dictionary.get(key)) instanceof CosStream mask) {
                        masks.add(mask);
                        maskUses.merge(mask, 1, Integer::sum);
                    }
                }
                if (isName(dictionary.get("Subtype"), "Form") && dictionary.get("Resources") != null) {
                    pending.addLast(dictionary.get("Resources"));
                }
            }
        }
    }

    /**
     * A preserved soft mask remains byte exact unless it belongs to one image that is
     * downsampled by placed resolution. Matte masks are excluded: the
     * parent colour samples are preblended and lossy recompression could alter
     * the unblending result at transparent edges.
     */
    private boolean safeSoftMask(CosValue value) {
        if (value == null || isName(value, "None")) {
            return true;
        }
        try {
            var resolved = resolve(value);
            if (!(resolved instanceof CosStream mask)) {
                return false;
            }
            var dictionary = mask.dictionary();
            var width = integer(resolve(dictionary.get("Width")), "soft-mask Width");
            var height = integer(resolve(dictionary.get("Height")), "soft-mask Height");
            var bits = integer(resolve(dictionary.get("BitsPerComponent")), "soft-mask BitsPerComponent");
            var type = dictionary.get("Type");
            return width > 0 && height > 0 && isValidBitDepth(bits)
                && (type == null || isName(type, "XObject"))
                && isName(dictionary.get("Subtype"), "Image")
                && colorSpaceName(dictionary.get("ColorSpace")).equals("DeviceGray")
                && !booleanValue(dictionary.get("ImageMask"))
                && !hasAny(dictionary, "F", "FFilter", "FDecodeParms",
                    "Mask", "SMask", "SMaskInData", "Matte", "Alternates", "OPI");
        } catch (RuntimeException malformed) {
            return false;
        }
    }

    private static boolean hasAny(CosDictionary dictionary, String... names) {
        for (var name : names) {
            if (dictionary.get(name) != null) {
                return true;
            }
        }
        return false;
    }

    private static boolean isFlateFilter(String filter) {
        return filter.equals("FlateDecode") || filter.equals("Fl");
    }

    private static boolean isDctFilter(String filter) {
        return filter.equals("DCTDecode") || filter.equals("DCT");
    }

    private static boolean isValidBitDepth(int bits) {
        return bits == 1 || bits == 2 || bits == 4 || bits == 8 || bits == 16;
    }

    private static boolean isSupportedHeaderVersion(String version) {
        return version.length() == 3 && version.charAt(1) == '.'
            && ((version.charAt(0) == '1' && version.charAt(2) >= '0' && version.charAt(2) <= '7')
                || (version.charAt(0) == '2' && version.charAt(2) == '0'));
    }

    private static boolean losslessCompressionFilter(String filter) {
        return isFlateFilter(filter) || filter.equals("BrotliDecode") && BrotliCodecs.canDecode();
    }

    private static boolean isSupportedImageWrapperFilter(String filter) {
        return LOSSLESS_RECOMPRESS_FILTERS.contains(filter)
            || filter.equals("BrotliDecode") && BrotliCodecs.canDecode();
    }

    private static boolean supportedImageFilters(List<String> filters, boolean jpeg) {
        if (!filters.isEmpty() && filters.getLast().equals("JXLDecode")) {
            return org.skaldpdf.image.JpegXlCodecs.available()
                && filters.subList(0, filters.size() - 1).stream().allMatch(NativePdfParser::isSupportedImageWrapperFilter);
        }
        if (!jpeg) {
            return !filters.isEmpty() && filters.stream().allMatch(NativePdfParser::isSupportedImageWrapperFilter);
        }
        if (filters.isEmpty() || !isDctFilter(filters.getLast())) {
            return false;
        }
        return filters.subList(0, filters.size() - 1).stream()
            .allMatch(NativePdfParser::isSupportedImageWrapperFilter);
    }

    private boolean identityImageDecode(CosValue value, int components) {
        if (value == null) {
            return true;
        }
        var resolved = resolve(value);
        if (!(resolved instanceof CosArray decode)) {
            return false;
        }
        if (components <= 0 || decode.values().size() != components * 2) {
            return false;
        }
        for (int index = 0; index < components; index++) {
            if (number(resolve(decode.values().get(index * 2)), "image Decode") != 0
                || number(resolve(decode.values().get(index * 2 + 1)), "image Decode") != 1) {
                return false;
            }
        }
        return true;
    }

    int preservedImageColorComponents(CosStream stream) {
        return colorSpaceName(stream.dictionary().get("ColorSpace")).equals("ICCBased")
            ? imageColorComponents(stream.dictionary().get("ColorSpace")) : 0;
    }

    boolean preservesImageSoftMask(CosStream stream, int replacementWidth, int replacementHeight,
                                   boolean softMaskResampled) {
        var embedded = embeddedImage(0, "", stream);
        if (!embedded.safeToRecompress() || !embedded.requiresOriginalDimensions()) {
            return false;
        }
        if (softMaskResampled) {
            require(softMaskResamplable(stream), "The soft mask cannot be resampled");
            return true;
        }
        var width = integer(resolve(stream.dictionary().get("Width")), "image Width");
        var height = integer(resolve(stream.dictionary().get("Height")), "image Height");
        require(replacementWidth == width && replacementHeight == height,
            "An image with a soft mask must preserve its dimensions");
        return true;
    }

    /**
     * Whether an image's soft mask belongs to it alone and decodes to plain gray
     * samples, so both can be resampled together without affecting another image.
     */
    boolean softMaskResamplable(CosStream image) {
        try {
            if (!(resolve(image.dictionary().get("SMask")) instanceof CosStream mask)) {
                return false;
            }
            maskStreams();
            if (maskUses.getOrDefault(mask, 0) != 1 || mask.dictionary().get("Decode") != null) {
                return false;
            }
            var filters = filterNames(mask.dictionary().get("Filter"));
            return filters.isEmpty() || supportedImageFilters(filters, false);
        } catch (RuntimeException malformed) {
            return false;
        }
    }

    /** The image's soft mask as 8-bit gray samples at the mask's own size. */
    ImageData decodeSoftMask(CosStream image) {
        require(softMaskResamplable(image), "The soft mask cannot be resampled");
        var mask = (CosStream) resolve(image.dictionary().get("SMask"));
        var dictionary = mask.dictionary();
        var width = integer(resolve(dictionary.get("Width")), "soft-mask Width");
        var height = integer(resolve(dictionary.get("Height")), "soft-mask Height");
        var bits = integer(resolve(dictionary.get("BitsPerComponent")), "soft-mask BitsPerComponent");
        var data = decoded(mask, "soft mask");
        var rowBytes = intExact(((long) width * bits + 7) / 8, "soft-mask row length");
        require(data.length >= multiplyExactLong(rowBytes, height, "soft-mask sample length"),
            "Soft mask samples are truncated");
        var gray = new byte[intExact(multiplyExactLong(width, height, "soft-mask pixel count"), "soft-mask pixel count")];
        var maximum = (1 << Math.min(bits, 8)) - 1;
        for (int y = 0; y < height; y++) {
            var row = y * rowBytes;
            for (int x = 0; x < width; x++) {
                int value;
                if (bits == 16) {
                    value = data[row + 2 * x] & 0xff;
                } else if (bits == 8) {
                    value = data[row + x] & 0xff;
                } else {
                    var bit = x * bits;
                    value = ((data[row + bit / 8] & 0xff) >>> (8 - bits - bit % 8)) & maximum;
                    value = value * 255 / maximum;
                }
                gray[y * width + x] = (byte) value;
            }
        }
        return ImageData.fromGray(width, height, gray);
    }

    private int imageColorComponents(CosValue value) {
        var colorSpace = colorSpaceName(value);
        if (colorSpace.equals("DeviceGray")) {
            return 1;
        }
        if (colorSpace.equals("DeviceRGB")) {
            return 3;
        }
        if (!colorSpace.equals("ICCBased")) {
            return 0;
        }
        var resolved = resolve(value);
        if (!(resolved instanceof CosArray array) || array.values().size() != 2) {
            return 0;
        }
        var profile = resolve(array.values().get(1));
        if (!(profile instanceof CosStream profileStream)) {
            return 0;
        }
        var countValue = profileStream.dictionary().get("N");
        if (countValue == null) {
            return 0;
        }
        var count = integer(resolve(countValue), "ICCBased N");
        return count == 3 ? count : 0;
    }

    boolean safeToDeduplicateImage(CosStream stream) {
        var dictionary = stream.dictionary();
        if (!isName(dictionary.get("Subtype"), "Image")
            || !(resolve(dictionary.get("Width")) instanceof CosNumber)
            || !(resolve(dictionary.get("Height")) instanceof CosNumber)) {
            return false;
        }
        try {
            if (!embeddedImage(0, "", stream).safeToRecompress()) {
                return false;
            }
            return dictionary.values().entrySet().stream()
                .filter(entry -> !entry.getKey().equals("Length"))
                .allMatch(entry -> containsNoIndirectValues(entry.getValue()));
        } catch (RuntimeException unsupported) {
            return false;
        }
    }

    Set<CosReference> fontProgramReferences() {
        return documentGraph().fontProgramReferences();
    }

    /** Embedded TrueType programs: {@code /FontFile2} of every reachable font descriptor. */
    Set<CosReference> trueTypeFontProgramReferences() {
        return documentGraph().trueTypeFontProgramReferences();
    }

    List<CosDictionary> documentFonts() {
        return documentGraph().documentFonts();
    }

    private DocumentGraph documentGraph() {
        if (documentGraph == null) {
            documentGraph = scanDocumentGraph(false);
        }
        return documentGraph;
    }

    private @Nullable DocumentGraph scanDocumentGraph(boolean stopOnSignature) {
        var fontPrograms = new LinkedHashSet<CosReference>();
        var trueTypePrograms = new LinkedHashSet<CosReference>();
        var fonts = new ArrayList<CosDictionary>();
        var streams = new ArrayList<CosStream>();
        var hasSignature = false;
        var references = new HashSet<CosReference>();
        var direct = java.util.Collections.newSetFromMap(new IdentityHashMap<CosValue, Boolean>());
        var pending = new ArrayDeque<CosValue>();
        pending.add(trailer);
        while (!pending.isEmpty()) {
            var value = pending.removeLast();
            if (value instanceof CosReference reference) {
                if (references.add(reference)) {
                    pending.add(resolve(reference));
                }
                continue;
            }
            if (!direct.add(value)) {
                continue;
            }
            if (value instanceof CosArray array) {
                pending.addAll(array.values());
                continue;
            }
            var dictionary = value instanceof CosStream stream ? stream.dictionary()
                : value instanceof CosDictionary candidate ? candidate : null;
            if (dictionary == null) {
                continue;
            }
            if (isName(dictionary.get("Type"), "Sig") || isName(dictionary.get("FT"), "Sig")
                || dictionary.get("ByteRange") != null) {
                if (stopOnSignature) {
                    return null;
                }
                hasSignature = true;
            }
            if (value instanceof CosStream stream) {
                streams.add(stream);
            }
            if (isName(dictionary.get("Type"), "FontDescriptor")) {
                for (var key : FONT_PROGRAM_KEYS) {
                    if (dictionary.get(key) instanceof CosReference reference
                        && resolve(reference) instanceof CosStream) {
                        fontPrograms.add(reference);
                        if (key.equals("FontFile2")) {
                            trueTypePrograms.add(reference);
                        }
                    }
                }
            }
            if (isName(dictionary.get("Type"), "Font") && !isName(dictionary.get("Subtype"), "CIDFontType2")
                && !isName(dictionary.get("Subtype"), "CIDFontType0")) {
                fonts.add(dictionary);
            }
            pending.addAll(dictionary.values().values());
        }
        return new DocumentGraph(hasSignature, Set.copyOf(fontPrograms), Set.copyOf(trueTypePrograms),
            List.copyOf(fonts), List.copyOf(streams));
    }

    boolean safeToDeduplicateFontProgram(CosStream stream) {
        return stream.dictionary().values().entrySet().stream()
            .filter(entry -> !entry.getKey().equals("Length"))
            .allMatch(entry -> containsNoIndirectValues(entry.getValue()));
    }

    private static boolean containsNoIndirectValues(CosValue value) {
        return switch (value) {
            case CosReference ignored -> false;
            case CosStream ignored -> false;
            case CosArray array -> array.values().stream().allMatch(NativePdfParser::containsNoIndirectValues);
            case CosDictionary dictionary -> dictionary.values().values().stream()
                .allMatch(NativePdfParser::containsNoIndirectValues);
            default -> true;
        };
    }

    private boolean booleanValue(CosValue value) {
        return value != null && resolve(value) instanceof CosBoolean bool && bool.value();
    }

    private String colorSpaceName(CosValue value) {
        if (value == null) {
            return "DeviceGray";
        }
        var resolved = resolve(value);
        if (resolved instanceof CosName name) {
            return name.value();
        }
        if (resolved instanceof CosArray array && !array.values().isEmpty()
            && resolve(array.values().get(0)) instanceof CosName name) {
            return name.value();
        }
        return "Unknown";
    }

    CosValue resolve(CosValue value) {
        if (!(value instanceof CosReference reference)) {
            return value;
        }
        var cached = objects.get(reference);
        if (cached != null) {
            return cached;
        }
        require(resolving.add(reference), "Cycle while resolving PDF object " + reference.objectNumber());
        try {
            var location = locations.get(reference.objectNumber());
            if (location == null) {
                var result = new CosNull();
                objects.put(reference, result);
                return result;
            }
            CosValue result = switch (location) {
                case DirectLocation direct -> direct.generation() == reference.generation()
                    ? parseIndirect(direct.offset(), reference.objectNumber()).value()
                    : new CosNull();
                case CompressedLocation compressed -> reference.generation() == 0
                    ? resolveCompressed(reference, compressed)
                    : new CosNull();
            };
            objects.put(reference, result);
            return result;
        } finally {
            resolving.remove(reference);
        }
    }

    private CosValue resolveCompressed(CosReference reference, CompressedLocation location) {
        var streamReference = new CosReference(location.objectStream(), 0);
        var streamValue = resolve(streamReference);
        var stream = stream(streamValue, "object stream");
        var dictionary = stream.dictionary();
        require(name(dictionary.get("Type"), "object stream type").equals("ObjStm"),
            "Compressed object is not stored in an ObjStm");
        var count = integer(resolve(dictionary.get("N")), "object stream N");
        var first = integer(resolve(dictionary.get("First")), "object stream First");
        require(count >= 0 && count <= MAXIMUM_OBJECTS, "Invalid object stream count");
        var decoded = decoded(stream, "object stream");
        require(first >= 0 && first <= decoded.length, "Invalid object stream First offset");
        require(count == 0 || (long) count * 3 <= first, "Invalid object stream count");
        var header = new Cursor(decoded, 0);
        var objectNumbers = new int[count];
        var offsets = new int[count];
        for (int index = 0; index < count; index++) {
            objectNumbers[index] = header.readInteger("object stream object number");
            offsets[index] = header.readInteger("object stream object offset");
        }
        require(location.index() >= 0 && location.index() < count, "Object stream index is outside N");
        require(objectNumbers[location.index()] == reference.objectNumber(),
            "Object stream index points to a different object");
        for (int index = 0; index < count; index++) {
            var offset = first + offsets[index];
            require(offset >= first && offset < decoded.length, "Object stream entry is outside the stream");
            var value = parseValue(new Cursor(decoded, offset), 0);
            // Keep only entries whose active xref location points to this object stream and exact index.
            var current = locations.get(objectNumbers[index]);
            if (current instanceof CompressedLocation sibling
                && sibling.objectStream() == location.objectStream()
                && sibling.index() == index) {
                objects.putIfAbsent(new CosReference(objectNumbers[index], 0), value);
            }
        }
        var result = objects.get(new CosReference(reference.objectNumber(), 0));
        require(result != null, "Compressed object was not present in its object stream");
        return result;
    }

    private List<ImportedPage> readPages() {
        var catalog = dictionary(resolve(root), "catalog");
        require(name(catalog.get("Type"), "catalog type").equals("Catalog"), "Root is not a Catalog");
        var pagesValue = catalog.get("Pages");
        require(pagesValue != null, "Catalog has no Pages tree");
        var result = new ArrayList<ImportedPage>();
        walkPages(pagesValue, Map.of(), result, new HashSet<>(), 0);
        return result;
    }

    private void walkPages(CosValue value, Map<String, CosValue> inherited, List<ImportedPage> result,
                           Set<CosReference> visited, int depth) {
        require(depth <= MAXIMUM_DEPTH, "PDF page tree is too deep");
        if (value instanceof CosReference reference) {
            require(visited.add(reference), "Cycle in PDF page tree");
        }
        var node = dictionary(resolve(value), "page tree node");
        var merged = new LinkedHashMap<>(node.values());
        for (var key : List.of("Resources", "MediaBox", "CropBox", "Rotate", "UserUnit")) {
            if (!merged.containsKey(key) && inherited.containsKey(key)) {
                merged.put(key, inherited.get(key));
            }
        }
        var type = node.get("Type") == null ? "" : name(node.get("Type"), "page node type");
        if (type.equals("Pages") || node.get("Kids") != null) {
            var kids = array(resolve(node.get("Kids")), "Pages Kids");
            for (var kid : kids.values()) {
                walkPages(kid, merged, result, visited, depth + 1);
            }
            return;
        }
        require(type.isEmpty() || type.equals("Page"), "Page tree leaf is not a Page");
        require(result.size() < MAXIMUM_PAGES, "PDF has too many pages");
        var media = rectangle(merged.get("MediaBox"), "MediaBox");
        var crop = merged.get("CropBox") == null ? media : rectangle(merged.get("CropBox"), "CropBox");
        var rotation = merged.get("Rotate") == null ? 0
            : integer(resolve(merged.get("Rotate")), "page Rotate");
        require(rotation % 90 == 0, "Page Rotate must be a multiple of 90 degrees");
        rotation = Math.floorMod(rotation, 360);
        var reference = value instanceof CosReference pageReference
            ? pageReference : new CosReference(findObjectNumber(node), 0);
        var resourceNames = resourceNames(merged.get("Resources"));
        result.add(new ImportedPage(this, reference, Map.copyOf(merged),
            new PageSize(media.getWidth(), media.getHeight()), crop, rotation, resourceNames));
    }

    private int findObjectNumber(CosDictionary dictionary) {
        for (var entry : objects.entrySet()) {
            if (entry.getValue() == dictionary) {
                return entry.getKey().objectNumber();
            }
        }
        throw new IllegalArgumentException("Direct Page dictionaries are not supported");
    }

    private Set<String> resourceNames(CosValue resourcesValue) {
        if (resourcesValue == null) {
            return Set.of();
        }
        var resources = dictionary(resolve(resourcesValue), "page Resources");
        var result = new LinkedHashSet<String>();
        for (var category : List.of("Font", "XObject", "ExtGState")) {
            var value = resources.get(category);
            if (value != null) {
                result.addAll(dictionary(resolve(value), category + " resources").values().keySet());
            }
        }
        return Set.copyOf(result);
    }

    Rectangle rectangle(CosValue value, String description) {
        var values = array(resolve(value), description).values();
        require(values.size() == 4, description + " must have four numbers");
        var x1 = number(resolve(values.get(0)), description);
        var y1 = number(resolve(values.get(1)), description);
        var x2 = number(resolve(values.get(2)), description);
        var y2 = number(resolve(values.get(3)), description);
        var left = Math.min(x1, x2);
        var bottom = Math.min(y1, y2);
        var right = Math.max(x1, x2);
        var top = Math.max(y1, y2);
        return new Rectangle(left, bottom, right - left, top - bottom);
    }

    private void readCrossReferences(long startOffset) {
        var pending = new ArrayDeque<Long>();
        var visited = new HashSet<Long>();
        var freed = new HashSet<Integer>();
        pending.add(startOffset);
        while (!pending.isEmpty()) {
            var offset = pending.removeFirst();
            if (!visited.add(offset)) {
                continue;
            }
            var sectionFreed = new HashSet<Integer>();
            var sectionTrailer = readXrefSection(offset, freed, sectionFreed);
            recordTrailer(sectionTrailer);
            var prev = previousOffset(sectionTrailer);
            if (prev > 0) {
                hasPreviousRevision = true;
                pending.addLast(prev);
            }
            // Hybrid xref streams belong to the same revision and may unhide objects marked free in the classic table.
            var hybrid = hybridOffset(sectionTrailer);
            while (hybrid != null && visited.add(hybrid)) {
                var hybridTrailer = readXrefSection(hybrid, freed, sectionFreed);
                recordTrailer(hybridTrailer);
                var hybridPrev = previousOffset(hybridTrailer);
                if (hybridPrev > 0) {
                    hasPreviousRevision = true;
                    pending.addLast(hybridPrev);
                }
                hybrid = hybridOffset(hybridTrailer);
            }
            for (var freedObject : sectionFreed) {
                if (!locations.containsKey(freedObject)) {
                    freed.add(freedObject);
                }
            }
            require(locations.size() <= MAXIMUM_OBJECTS, "PDF has too many objects");
        }
    }

    private CosDictionary readXrefSection(long offset, Set<Integer> freed, Set<Integer> sectionFreed) {
        require(offset >= 0 && offset < source.length, "xref offset is outside the PDF");
        var cursor = new Cursor(source, intExact(offset, "xref offset"));
        return cursor.peekKeyword("xref")
            ? parseClassicXref(cursor, freed, sectionFreed)
            : parseXrefStream(offset, freed, sectionFreed);
    }

    private void recordTrailer(CosDictionary sectionTrailer) {
        if (this.trailer == null) {
            this.trailer = sectionTrailer;
        }
        if (root == null && present(sectionTrailer.get("Root"))) {
            root = reference(sectionTrailer.get("Root"), "trailer Root");
        }
        if (encryptEntry == null && present(sectionTrailer.get("Encrypt"))) {
            encryptEntry = sectionTrailer.get("Encrypt");
            encrypted = true;
        }
        if (idEntry == null && present(sectionTrailer.get("ID"))) {
            idEntry = sectionTrailer.get("ID");
        }
    }

    private long previousOffset(CosDictionary sectionTrailer) {
        var prev = sectionTrailer.get("Prev");
        if (!present(prev)) {
            return 0;
        }
        var value = numberLong(resolveForTrailer(prev), "xref Prev");
        require(value >= 0, "xref Prev must not be negative");
        return value;
    }

    private @Nullable Long hybridOffset(CosDictionary sectionTrailer) {
        var stm = sectionTrailer.get("XRefStm");
        return present(stm) ? numberLong(resolveForTrailer(stm), "hybrid xref stream") : null;
    }

    private static boolean present(@Nullable CosValue value) {
        return value != null && !(value instanceof CosNull);
    }

    private CosValue resolveForTrailer(CosValue value) {
        return value instanceof CosReference ? resolve(value) : value;
    }

    private CosDictionary parseClassicXref(Cursor cursor, Set<Integer> freed, Set<Integer> sectionFreed) {
        cursor.expectKeyword("xref");
        while (!cursor.peekKeyword("trailer")) {
            var firstObject = cursor.readInteger("xref subsection start");
            var count = cursor.readInteger("xref subsection count");
            require(firstObject >= 0 && count >= 0 && (long) firstObject + count <= MAXIMUM_OBJECTS,
                "Invalid classic xref subsection");
            for (int index = 0; index < count; index++) {
                var offset = cursor.readLong("xref object offset");
                var generation = cursor.readInteger("xref generation");
                var state = cursor.readToken();
                if (firstObject == 1 && index == 0 && offset == 0 && generation == 65535 && state.equals("f")) {
                    // Some scanners emit a classic xref subsection starting at 1 instead of 0
                    // while still including the free head entry for object 0.
                    firstObject = 0;
                    continue;
                }
                var object = firstObject + index;
                if (state.equals("n")) {
                    if (object > 0 && !freed.contains(object)) {
                        locations.putIfAbsent(object, new DirectLocation(offset, generation));
                    }
                } else {
                    require(state.equals("f"), "Invalid classic xref entry state");
                    if (object > 0 && !locations.containsKey(object)) {
                        sectionFreed.add(object);
                    }
                }
            }
        }
        cursor.expectKeyword("trailer");
        return dictionary(parseValue(cursor, 0), "classic xref trailer");
    }

    private CosDictionary parseXrefStream(long offset, Set<Integer> freed, Set<Integer> sectionFreed) {
        var indirect = parseIndirect(offset, null);
        var stream = stream(indirect.value(), "xref stream");
        var dictionary = stream.dictionary();
        require(name(dictionary.get("Type"), "xref stream type").equals("XRef"),
            "Object at startxref is not an xref stream");
        var widths = numberArray(dictionary.get("W"), "xref W");
        require(widths.size() == 3 && widths.stream().allMatch(width -> width >= 0 && width <= 8),
            "Invalid xref field widths");
        var size = integer(resolveForTrailer(dictionary.get("Size")), "xref Size");
        var indexes = dictionary.get("Index") == null
            ? List.of(0, size) : numberArray(dictionary.get("Index"), "xref Index");
        require(indexes.size() % 2 == 0, "xref Index must contain pairs");
        var decoded = decoded(stream, "xref stream");
        var entryWidth = widths.stream().mapToInt(Integer::intValue).sum();
        require(entryWidth > 0, "xref entries have zero width");
        var cursor = 0;
        for (int pair = 0; pair < indexes.size(); pair += 2) {
            var first = indexes.get(pair);
            var count = indexes.get(pair + 1);
            require(first >= 0 && count >= 0 && (long) first + count <= MAXIMUM_OBJECTS,
                "Invalid xref Index range");
            require((long) cursor + (long) count * entryWidth <= decoded.length, "Truncated xref stream");
            for (int index = 0; index < count; index++) {
                var type = widths.get(0) == 0 ? 1 : readField(decoded, cursor, widths.get(0));
                cursor += widths.get(0);
                var field2 = readField(decoded, cursor, widths.get(1));
                cursor += widths.get(1);
                var field3 = readField(decoded, cursor, widths.get(2));
                cursor += widths.get(2);
                var object = first + index;
                if (object == 0) {
                    continue;
                }
                if (type == 1) {
                    if (!freed.contains(object)) {
                        locations.putIfAbsent(object, new DirectLocation(field2, intExact(field3, "xref generation")));
                    }
                } else if (type == 2) {
                    if (!freed.contains(object)) {
                        locations.putIfAbsent(object, new CompressedLocation(
                            intExact(field2, "object stream number"), intExact(field3, "object stream index")));
                    }
                } else {
                    require(type == 0, "Unknown xref stream entry type");
                    if (!locations.containsKey(object)) {
                        sectionFreed.add(object);
                    }
                }
            }
        }
        objects.putIfAbsent(new CosReference(indirect.objectNumber(), indirect.generation()), stream);
        return dictionary;
    }

    private IndirectObject parseIndirect(long offset, Integer expectedObject) {
        require(offset >= 0 && offset < source.length, "Indirect object offset is outside the PDF");
        var cursor = new Cursor(source, intExact(offset, "indirect object offset"));
        var object = cursor.readInteger("object number");
        var generation = cursor.readInteger("object generation");
        if (expectedObject != null) {
            require(object == expectedObject, "xref points to the wrong indirect object");
        }
        cursor.expectKeyword("obj");
        var value = parseValue(cursor, 0);
        if (value instanceof CosDictionary dictionary && cursor.peekKeyword("stream")) {
            cursor.expectKeyword("stream");
            cursor.consumeStreamLineEnd();
            var lengthValue = dictionary.get("Length");
            var length = directStreamLength(lengthValue);
            var start = cursor.position();
            if (length >= 0 && cursor.position() + (long) length <= source.length) {
                cursor.position(cursor.position() + length);
                cursor.skipWhitespace();
                cursor.expectKeyword("endstream");
            } else {
                var end = findEndStream(source, start);
                require(end >= start, "PDF stream has no endstream marker");
                var actualEnd = end;
                // ISO 32000-2 7.3.8.1: strip at most one EOL marker (CRLF, LF, or CR) before endstream.
                if (actualEnd > start && source[actualEnd - 1] == '\n') {
                    actualEnd--;
                    if (actualEnd > start && source[actualEnd - 1] == '\r') {
                        actualEnd--;
                    }
                } else if (actualEnd > start && source[actualEnd - 1] == '\r') {
                    actualEnd--;
                }
                length = actualEnd - start;
                cursor.position(end);
                cursor.expectKeyword("endstream");
            }
            value = CosStream.view(dictionary, source, start, length);
        }
        if (decryption != null) {
            value = decryption.decrypt(value, object, generation);
        }
        return new IndirectObject(object, generation, value);
    }

    private int directStreamLength(CosValue value) {
        if (value instanceof CosNumber number) {
            try {
                return Integer.parseInt(number.lexicalValue());
            } catch (NumberFormatException ignored) {
                return -1;
            }
        }
        if (value instanceof CosReference reference && locations.containsKey(reference.objectNumber())) {
            if (resolve(reference) instanceof CosNumber number) {
                try {
                    return Integer.parseInt(number.lexicalValue());
                } catch (NumberFormatException ignored) {
                    return -1;
                }
            }
            return -1;
        }
        return -1;
    }

    private CosValue parseValue(Cursor cursor, int depth) {
        require(depth <= MAXIMUM_DEPTH, "PDF object nesting is too deep");
        cursor.skipWhitespace();
        if (cursor.consume("<<")) {
            var values = new LinkedHashMap<String, CosValue>();
            while (!cursor.consume(">>")) {
                var key = cursor.readName();
                values.put(key, parseValue(cursor, depth + 1));
            }
            return new CosDictionary(values);
        }
        if (cursor.consume("[")) {
            var values = new ArrayList<CosValue>();
            while (!cursor.consume("]")) {
                values.add(parseValue(cursor, depth + 1));
            }
            return new CosArray(values);
        }
        if (cursor.peek('/')) {
            return new CosName(cursor.readName());
        }
        if (cursor.peek('(')) {
            return new CosString(cursor.readLiteralString());
        }
        if (cursor.peek('<')) {
            return new CosString(cursor.readHexString());
        }
        var token = cursor.readToken();
        return switch (token) {
            case "null" -> new CosNull();
            case "true" -> new CosBoolean(true);
            case "false" -> new CosBoolean(false);
            default -> {
                require(isNumber(token), "Unexpected PDF token: " + token);
                var position = cursor.position();
                if (isInteger(token)) {
                    var second = cursor.readTokenOrNull();
                    if (second != null && isInteger(second)) {
                        var third = cursor.readTokenOrNull();
                        if ("R".equals(third)) {
                            try {
                                yield new CosReference(Integer.parseInt(token), Integer.parseInt(second));
                            } catch (NumberFormatException ignored) {
                                // Restore and return the first number.
                            }
                        }
                    }
                    cursor.position(position);
                }
                yield new CosNumber(token);
            }
        };
    }

    private byte[] decoded(CosStream stream, String description) {
        return decodeFilters(stream, description, false);
    }

    private byte[] decodeFilters(CosStream stream, String description, boolean allowJpeg) {
        var filters = filterNames(stream.dictionary().get("Filter"));
        require(filters.size() <= MAXIMUM_DEPTH, "Too many stream filters in " + description);
        if (filters.isEmpty()) {
            return stream.encodedBytes();
        }
        if (filters.size() == 1 && isFlateFilter(filters.getFirst())) {
            var parameters = filterParameters(stream.dictionary().get("DecodeParms"), 0, 1);
            return applyPredictor(inflate(stream, description), parameters, description);
        }
        var result = stream.encodedBytes();
        for (var index = 0; index < filters.size(); index++) {
            var filter = filters.get(index);
            var parameters = filterParameters(stream.dictionary().get("DecodeParms"), index, filters.size());
            result = switch (filter) {
                case "FlateDecode", "Fl" -> applyPredictor(inflate(result, description), parameters, description);
                case "BrotliDecode" -> applyPredictor(
                    BrotliCodecs.decode(result, MAXIMUM_DECODED_STRUCTURAL_BYTES), parameters, description);
                case "ASCIIHexDecode", "AHx" -> asciiHex(result, description);
                case "ASCII85Decode", "A85" -> ascii85(result, description);
                case "DCTDecode", "DCT", "JXLDecode" -> {
                    require(allowJpeg && index == filters.size() - 1, "Unsupported terminal image filter in " + description);
                    yield result;
                }
                default -> throw new IllegalArgumentException(
                    "Unsupported stream filter " + filter + " in " + description);
            };
        }
        return result;
    }

    private CosValue filterParameters(CosValue value, int index, int filterCount) {
        if (value == null) {
            return new CosNull();
        }
        var resolved = resolve(value);
        if (resolved instanceof CosNull) {
            return new CosNull();
        }
        if (resolved instanceof CosArray array) {
            require(array.values().size() == filterCount, "DecodeParms must match the filter array");
            return resolve(array.values().get(index));
        }
        require(filterCount == 1, "Multiple stream filters require a DecodeParms array");
        return resolved;
    }

    private List<String> filterNames(CosValue filterValue) {
        if (filterValue == null) {
            return List.of();
        }
        var resolved = resolve(filterValue);
        if (resolved instanceof CosName filter) {
            return List.of(filter.value());
        }
        var array = array(resolved, "stream Filter");
        return array.values().stream().map(value -> name(resolve(value), "stream filter")).toList();
    }

    private byte[] inflate(byte[] encoded, String description) {
        var output = new ByteArrayOutputStream(Math.min(encoded.length * 2, 1_048_576));
        inflate(encoded, description, output);
        return output.toByteArray();
    }

    private byte[] inflate(CosStream stream, String description) {
        var output = new ByteArrayOutputStream(Math.min(stream.encodedLength() * 2, 1_048_576));
        inflate(stream, description, output);
        return output.toByteArray();
    }

    private void inflate(byte[] encoded, String description, @Nullable ByteArrayOutputStream output) {
        var inflater = new Inflater();
        try {
            inflater.setInput(encoded);
            drainInflater(inflater, description, output);
        } finally {
            inflater.end();
        }
    }

    private void inflate(CosStream stream, String description, @Nullable ByteArrayOutputStream output) {
        var inflater = new Inflater();
        try {
            stream.setInflaterInput(inflater);
            drainInflater(inflater, description, output);
        } finally {
            inflater.end();
        }
    }

    private void drainInflater(Inflater inflater, String description, @Nullable ByteArrayOutputStream output) {
        try {
            var buffer = new byte[8192];
            var total = 0;
            while (!inflater.finished()) {
                var read = inflater.inflate(buffer);
                if (read == 0) {
                    if (inflater.finished()) {
                        break;
                    }
                    require(!inflater.needsDictionary(), description + " requires an unsupported preset dictionary");
                    require(!inflater.needsInput(), description + " has truncated Flate data");
                    throw new IllegalArgumentException(description + " made no Flate decoding progress");
                }
                total += read;
                require(total <= MAXIMUM_DECODED_STRUCTURAL_BYTES,
                    description + " exceeds the decoded size limit");
                if (output != null) {
                    output.write(buffer, 0, read);
                }
            }
            require(inflater.getRemaining() == 0, description + " has trailing Flate data");
        } catch (DataFormatException exception) {
            throw new IllegalArgumentException("Unable to inflate " + description, exception);
        }
    }

    private boolean hasMalformedCompressedStream() {
        for (var stream : documentGraph().streams()) {
            if (!validCompressionEncoding(stream)) {
                return true;
            }
        }
        return false;
    }

    private boolean validCompressionEncoding(CosStream stream) {
        var filters = filterNames(stream.dictionary().get("Filter"));
        if (filters.stream().noneMatch(NativePdfParser::losslessCompressionFilter)) {
            return true;
        }
        if (filters.size() == 1 && isFlateFilter(filters.getFirst())) {
            try {
                inflate(stream, "Flate preflight", null);
                return true;
            } catch (RuntimeException malformed) {
                return false;
            }
        }
        var data = stream.encodedBytes();
        try {
            require(filters.size() <= MAXIMUM_DEPTH, "Too many stream filters");
            for (var index = 0; index < filters.size(); index++) {
                var filter = filters.get(index);
                if (index == filters.size() - 1) {
                    if (isFlateFilter(filter)) {
                        inflate(data, "Flate preflight", null);
                        return true;
                    }
                    if (filter.equals("BrotliDecode") && BrotliCodecs.canDecode()) {
                        BrotliCodecs.validate(data, MAXIMUM_DECODED_STRUCTURAL_BYTES);
                        return true;
                    }
                }
                var parameters = filterParameters(stream.dictionary().get("DecodeParms"), index, filters.size());
                data = switch (filter) {
                    case "ASCIIHexDecode", "AHx" -> asciiHex(data, "compression preflight");
                    case "ASCII85Decode", "A85" -> ascii85(data, "compression preflight");
                    case "FlateDecode", "Fl" -> applyPredictor(inflate(data, "Flate preflight"), parameters, "preflight");
                    case "BrotliDecode" -> BrotliCodecs.canDecode() ? applyPredictor(
                        BrotliCodecs.decode(data, MAXIMUM_DECODED_STRUCTURAL_BYTES), parameters, "preflight") : null;
                    default -> null; // An unknown preceding filter prevents validating later stages.
                };
                if (data == null) {
                    return true;
                }
            }
            return true;
        } catch (RuntimeException malformed) {
            return false;
        }
    }

    private byte[] applyPredictor(byte[] decoded, CosValue parametersValue, String description) {
        if (parametersValue == null || resolve(parametersValue) instanceof CosNull) {
            return decoded;
        }
        var parameters = dictionary(resolve(parametersValue), description + " DecodeParms");
        var predictor = optionalInteger(parameters, "Predictor", 1);
        if (predictor == 1) {
            return decoded;
        }
        require(predictor == 2 || predictor >= 10 && predictor <= 15, "Unsupported predictor in " + description);
        var colors = optionalInteger(parameters, "Colors", 1);
        var bits = optionalInteger(parameters, "BitsPerComponent", 8);
        var columns = optionalInteger(parameters, "Columns", 1);
        require(colors > 0 && isValidBitDepth(bits) && columns > 0,
            "Unsupported predictor parameters");
        var samples = (long) colors * columns;
        var rowLength = Math.addExact(Math.multiplyExact(samples, bits), 7) / 8;
        require(rowLength > 0 && rowLength <= MAXIMUM_DECODED_STRUCTURAL_BYTES, "Predictor row exceeds size limit");
        var rowBytes = (int) rowLength;
        if (predictor == 2) {
            require(decoded.length % rowBytes == 0, "TIFF predictor rows are truncated");
            var output = decoded.clone();
            var mask = (1 << bits) - 1;
            for (int row = 0; row < output.length; row += rowBytes) {
                for (long sample = colors; sample < samples; sample++) {
                    var offset = sample * bits;
                    var value = (sample(output, row, offset, bits)
                        + sample(output, row, offset - (long) colors * bits, bits)) & mask;
                    putSample(output, row, offset, bits, value);
                }
            }
            return output;
        }
        var bytesPerPixel = intExact(((long) colors * bits + 7) / 8, "predictor bytes per pixel");
        require(decoded.length % (rowBytes + 1) == 0, "PNG predictor rows are truncated");
        var output = new byte[decoded.length / (rowBytes + 1) * rowBytes];
        for (int inputRow = 0, outputRow = 0; inputRow < decoded.length;
             inputRow += rowBytes + 1, outputRow += rowBytes) {
            var filter = decoded[inputRow] & 0xff;
            require(filter <= 4, "Unknown PNG predictor filter");
            for (int column = 0; column < rowBytes; column++) {
                var raw = decoded[inputRow + 1 + column] & 0xff;
                var left = column >= bytesPerPixel ? output[outputRow + column - bytesPerPixel] & 0xff : 0;
                var up = outputRow >= rowBytes ? output[outputRow - rowBytes + column] & 0xff : 0;
                var upperLeft = outputRow >= rowBytes && column >= bytesPerPixel
                    ? output[outputRow - rowBytes + column - bytesPerPixel] & 0xff : 0;
                var value = switch (filter) {
                    case 0 -> raw;
                    case 1 -> raw + left;
                    case 2 -> raw + up;
                    case 3 -> raw + ((left + up) >>> 1);
                    case 4 -> raw + paeth(left, up, upperLeft);
                    default -> throw new AssertionError("PNG filter was checked");
                };
                output[outputRow + column] = (byte) value;
            }
        }
        return output;
    }

    private static int sample(byte[] bytes, int row, long offset, int bits) {
        var index = row + intExact(offset / 8, "TIFF predictor sample offset");
        if (bits == 16) {
            return (bytes[index] & 0xff) << 8 | bytes[index + 1] & 0xff;
        }
        var shift = 8 - bits - (int) (offset % 8);
        return (bytes[index] & 0xff) >>> shift & (1 << bits) - 1;
    }

    private static void putSample(byte[] bytes, int row, long offset, int bits, int value) {
        var index = row + intExact(offset / 8, "TIFF predictor sample offset");
        if (bits == 16) {
            bytes[index] = (byte) (value >>> 8);
            bytes[index + 1] = (byte) value;
        } else {
            var shift = 8 - bits - (int) (offset % 8);
            var mask = ((1 << bits) - 1) << shift;
            bytes[index] = (byte) ((bytes[index] & ~mask) | value << shift);
        }
    }

    private static int intExact(long value, String description) {
        try {
            return Math.toIntExact(value);
        } catch (ArithmeticException overflow) {
            throw new IllegalArgumentException(description + " exceeds supported integer range", overflow);
        }
    }

    private static long multiplyExactLong(long left, long right, String description) {
        try {
            return Math.multiplyExact(left, right);
        } catch (ArithmeticException overflow) {
            throw new IllegalArgumentException(description + " overflows integer arithmetic", overflow);
        }
    }

    private static int paeth(int left, int up, int upperLeft) {
        var estimate = left + up - upperLeft;
        var leftDistance = Math.abs(estimate - left);
        var upDistance = Math.abs(estimate - up);
        var diagonalDistance = Math.abs(estimate - upperLeft);
        return leftDistance <= upDistance && leftDistance <= diagonalDistance
            ? left : upDistance <= diagonalDistance ? up : upperLeft;
    }

    private int optionalInteger(CosDictionary dictionary, String key, int fallback) {
        return dictionary.get(key) == null ? fallback : integer(resolve(dictionary.get(key)), key);
    }

    private static byte[] asciiHex(byte[] encoded, String description) {
        var output = new ByteArrayOutputStream(encoded.length / 2);
        var high = -1;
        for (var item : encoded) {
            var value = item & 0xff;
            if (value == '>') {
                break;
            }
            if (isWhitespace(value)) {
                continue;
            }
            var nibble = Character.digit((char) value, 16);
            require(nibble >= 0, "Invalid ASCIIHex data in " + description);
            if (high < 0) {
                high = nibble;
            } else {
                output.write((high << 4) | nibble);
                high = -1;
            }
        }
        if (high >= 0) {
            output.write(high << 4);
        }
        return output.toByteArray();
    }

    private static byte[] ascii85(byte[] encoded, String description) {
        var output = new ByteArrayOutputStream(Math.min(encoded.length, 1_048_576));
        long value = 0;
        var digits = 0;
        var started = false;
        for (int index = 0; index < encoded.length; index++) {
            var item = encoded[index] & 0xff;
            if (isWhitespace(item)) {
                continue;
            }
            if (!started && item == '<' && index + 1 < encoded.length && encoded[index + 1] == '~') {
                started = true;
                index++;
                continue;
            }
            started = true;
            if (item == '~') {
                require(index + 1 < encoded.length && encoded[index + 1] == '>',
                    "Invalid ASCII85 terminator in " + description);
                break;
            }
            if (item == 'z') {
                require(digits == 0, "ASCII85 z appears inside a group in " + description);
                output.writeBytes(FOUR_ZEROS);
                require(output.size() <= MAXIMUM_DECODED_STRUCTURAL_BYTES,
                    description + " exceeds the decoded size limit");
                continue;
            }
            require(item >= '!' && item <= 'u', "Invalid ASCII85 data in " + description);
            value = value * 85 + item - '!';
            digits++;
            if (digits == 5) {
                require(value <= 0xffff_ffffL, "ASCII85 group overflows in " + description);
                writeAscii85Group(output, value, 4);
                value = 0;
                digits = 0;
                require(output.size() <= MAXIMUM_DECODED_STRUCTURAL_BYTES,
                    description + " exceeds the decoded size limit");
            }
        }
        require(digits != 1, "Truncated ASCII85 group in " + description);
        if (digits > 1) {
            for (int index = digits; index < 5; index++) {
                value = value * 85 + 84;
            }
            require(value <= 0xffff_ffffL, "ASCII85 group overflows in " + description);
            writeAscii85Group(output, value, digits - 1);
        }
        return output.toByteArray();
    }

    private static void writeAscii85Group(ByteArrayOutputStream output, long value, int bytes) {
        for (int shift = 24; shift >= 32 - bytes * 8; shift -= 8) {
            output.write((int) (value >>> shift) & 0xff);
        }
    }

    private long findStartXref() {
        var start = Math.max(0, source.length - STARTXREF_SEARCH_BYTES);
        for (int offset = source.length - STARTXREF_TOKEN.length; offset >= start; offset--) {
            if (startsWith(source, offset, STARTXREF_TOKEN)) {
                var cursor = new Cursor(source, offset + STARTXREF_TOKEN.length);
                return cursor.readLong("startxref offset");
            }
        }
        throw new IllegalArgumentException("PDF has no startxref marker in its final MiB");
    }

    private static long readField(byte[] bytes, int offset, int width) {
        long result = 0;
        for (int index = 0; index < width; index++) {
            result = (result << 8) | (bytes[offset + index] & 0xffL);
        }
        return result;
    }

    private static List<Integer> numberArray(CosValue value, String description) {
        var array = array(value, description);
        var result = new ArrayList<Integer>(array.values().size());
        for (var item : array.values()) {
            result.add(integer(item, description));
        }
        return List.copyOf(result);
    }

    private static CosDictionary dictionary(CosValue value, String description) {
        if (value instanceof CosDictionary dictionary) {
            return dictionary;
        }
        throw new IllegalArgumentException(description + " is not a dictionary");
    }

    private static CosArray array(CosValue value, String description) {
        if (value instanceof CosArray array) {
            return array;
        }
        throw new IllegalArgumentException(description + " is not an array");
    }

    private static CosStream stream(CosValue value, String description) {
        if (value instanceof CosStream stream) {
            return stream;
        }
        throw new IllegalArgumentException(description + " is not a stream");
    }

    private static CosReference reference(CosValue value, String description) {
        if (value instanceof CosReference reference) {
            return reference;
        }
        throw new IllegalArgumentException(description + " is not an indirect reference");
    }

    private static String name(CosValue value, String description) {
        if (value instanceof CosName name) {
            return name.value();
        }
        throw new IllegalArgumentException(description + " is not a name");
    }

    private static int integer(CosValue value, String description) {
        var result = numberLong(value, description);
        require(result >= Integer.MIN_VALUE && result <= Integer.MAX_VALUE,
            description + " is outside the integer range");
        return (int) result;
    }

    private static long numberLong(CosValue value, String description) {
        if (value instanceof CosNumber number && isInteger(number.lexicalValue())) {
            try {
                return Long.parseLong(number.lexicalValue());
            } catch (NumberFormatException ignored) {
                // Fall through to the public parser error.
            }
        }
        throw new IllegalArgumentException(description + " is not an integer");
    }

    private static float number(CosValue value, String description) {
        if (value instanceof CosNumber number) {
            try {
                var result = Float.parseFloat(number.lexicalValue());
                require(Float.isFinite(result), description + " is not finite");
                return result;
            } catch (NumberFormatException ignored) {
                // Fall through.
            }
        }
        throw new IllegalArgumentException(description + " is not a number");
    }

    private static boolean isNumber(String token) {
        return PdfNumbers.isNumber(token);
    }

    private static boolean isInteger(String token) {
        return PdfNumbers.isInteger(token);
    }

    private static boolean startsWith(byte[] bytes, int offset, byte[] value) {
        if (offset < 0 || offset + value.length > bytes.length) {
            return false;
        }
        for (int index = 0; index < value.length; index++) {
            if (bytes[offset + index] != value[index]) {
                return false;
            }
        }
        return true;
    }

    private static int findEndStream(byte[] bytes, int start) {
        for (int offset = Math.max(0, start); offset <= bytes.length - ENDSTREAM_TOKEN.length; offset++) {
            if (startsWith(bytes, offset, ENDSTREAM_TOKEN)) {
                var after = offset + ENDSTREAM_TOKEN.length;
                if (after == bytes.length || isDelimiter(bytes[after] & 0xff)) {
                    return offset;
                }
            }
        }
        return -1;
    }

    private static boolean isWhitespace(int value) {
        return value == 0 || value == 9 || value == 10 || value == 12 || value == 13 || value == 32;
    }

    private static boolean isDelimiter(int value) {
        return isWhitespace(value) || switch (value) {
            case '(', ')', '<', '>', '[', ']', '{', '}', '/', '%' -> true;
            default -> false;
        };
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new IllegalArgumentException(message);
        }
    }

    private boolean isLinearized() {
        var length = Math.min(source.length, 4096);
        return new String(source, 0, length, StandardCharsets.ISO_8859_1).contains("/Linearized");
    }

    private boolean hasConformanceProfile() {
        var catalog = dictionary(resolve(root), "catalog");
        var metadataValue = catalog.get("Metadata");
        if (metadataValue != null) {
            var resolved = resolve(metadataValue);
            if (!(resolved instanceof CosStream metadata)) {
                return true;
            }
            try {
                var xmp = new String(decoded(metadata, "XMP metadata"), StandardCharsets.UTF_8)
                    .toLowerCase(java.util.Locale.ROOT);
                for (var marker : CONFORMANCE_MARKERS) {
                    if (xmp.contains(marker)) {
                        return true;
                    }
                }
            } catch (RuntimeException unreadableMetadata) {
                return true;
            }
        }
        var infoValue = trailer.get("Info");
        if (infoValue != null && resolve(infoValue) instanceof CosDictionary info
            && (info.get("GTS_PDFXVersion") != null || info.get("GTS_PDFXConformance") != null)) {
            return true;
        }
        return false;
    }

    private boolean hasSignatureDictionary() {
        if (documentGraph != null) {
            return documentGraph.hasSignatureDictionary();
        }
        var graph = scanDocumentGraph(true);
        if (graph == null) {
            return true;
        }
        documentGraph = graph;
        return false;
    }

    private boolean isName(CosValue value, String expected) {
        return value != null && resolve(value) instanceof CosName name && name.value().equals(expected);
    }

    private final class SemanticDigest {
        private static final Set<String> STRUCTURAL_TRAILER_KEYS = Set.of(
            "Type", "Size", "Encrypt", "Prev", "XRefStm", "W", "Index", "Length", "Filter", "DecodeParms"
        );

        private final MessageDigest digest;
        private final byte[] intBuffer = new byte[Integer.BYTES];
        private final @Nullable CosDictionary catalogOverride;
        private final IdentityHashMap<CosStream, CosStream> replacements;
        private final Map<CosReference, CosReference> referenceAliases;
        private final Map<CosReference, Integer> referenceNumbers = new LinkedHashMap<>();
        private final List<CosReference> pendingReferences = new ArrayList<>();

        SemanticDigest(IdentityHashMap<CosStream, CosStream> replacements,
                       Map<CosReference, CosReference> referenceAliases) {
            this(replacements, referenceAliases, null);
        }

        SemanticDigest(IdentityHashMap<CosStream, CosStream> replacements,
                       Map<CosReference, CosReference> referenceAliases, @Nullable CosDictionary catalogOverride) {
            this.catalogOverride = catalogOverride;
            this.replacements = new IdentityHashMap<>(replacements);
            this.referenceAliases = Map.copyOf(referenceAliases);
            try {
                digest = MessageDigest.getInstance("SHA-256");
            } catch (NoSuchAlgorithmException impossible) {
                throw new AssertionError(impossible);
            }
        }

        byte[] digest() {
            var semanticTrailer = new LinkedHashMap<String, CosValue>();
            trailer.values().entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(entry -> {
                if (!STRUCTURAL_TRAILER_KEYS.contains(entry.getKey())) {
                    semanticTrailer.put(entry.getKey(), entry.getValue());
                }
            });
            value(new CosDictionary(semanticTrailer));
            for (int index = 0; index < pendingReferences.size(); index++) {
                token('O');
                integer(index);
                value(resolve(pendingReferences.get(index)));
            }
            return digest.digest();
        }

        private void value(CosValue value) {
            switch (value) {
                case CosNull ignored -> token('0');
                case CosBoolean bool -> token(bool.value() ? 'T' : 'F');
                case CosNumber number -> bytes('N', number.lexicalValue().getBytes(StandardCharsets.US_ASCII));
                case CosName name -> bytes('K', name.value().getBytes(StandardCharsets.ISO_8859_1));
                case CosString string -> bytes('S', string.bytes());
                case CosArray array -> {
                    token('A');
                    integer(array.values().size());
                    array.values().forEach(this::value);
                }
                case CosDictionary dictionary -> dictionary(
                    catalogOverride != null && dictionary == resolve(root) ? catalogOverride : dictionary, false);
                case CosStream original -> {
                    var stream = replacements.getOrDefault(original, original);
                    token('M');
                    dictionary(stream.dictionary(), true);
                    token('B');
                    integer(stream.encodedLength());
                    stream.updateEncodedDigest(digest);
                }
                case CosReference reference -> {
                    token('R');
                    var canonical = referenceAliases.getOrDefault(reference, reference);
                    var number = referenceNumbers.get(canonical);
                    if (number == null) {
                        number = pendingReferences.size();
                        referenceNumbers.put(canonical, number);
                        pendingReferences.add(canonical);
                    }
                    integer(number);
                }
            }
        }

        private void dictionary(CosDictionary dictionary, boolean stream) {
            token('D');
            var entries = dictionary.values().entrySet().stream()
                .filter(entry -> !stream || !entry.getKey().equals("Length"))
                .sorted(Map.Entry.comparingByKey())
                .toList();
            integer(entries.size());
            for (var entry : entries) {
                bytes('K', entry.getKey().getBytes(StandardCharsets.ISO_8859_1));
                value(entry.getValue());
            }
        }

        private void token(char value) {
            digest.update((byte) value);
        }

        private void integer(int value) {
            intBuffer[0] = (byte) (value >>> 24);
            intBuffer[1] = (byte) (value >>> 16);
            intBuffer[2] = (byte) (value >>> 8);
            intBuffer[3] = (byte) value;
            digest.update(intBuffer);
        }

        private void bytes(char type, byte[] bytes) {
            token(type);
            integer(bytes.length);
            digest.update(bytes);
        }
    }

    private record DocumentGraph(
        boolean hasSignatureDictionary,
        Set<CosReference> fontProgramReferences,
        Set<CosReference> trueTypeFontProgramReferences,
        List<CosDictionary> documentFonts,
        List<CosStream> streams
    ) {
    }

    private sealed interface ObjectLocation permits DirectLocation, CompressedLocation {
    }

    private record DirectLocation(long offset, int generation) implements ObjectLocation {
    }

    private record CompressedLocation(int objectStream, int index) implements ObjectLocation {
    }

    private record IndirectObject(int objectNumber, int generation, CosValue value) {
    }

    private static final class Cursor {
        private final byte[] bytes;
        private int position;

        Cursor(byte[] bytes, int position) {
            this.bytes = bytes;
            this.position = position;
        }

        int position() {
            return position;
        }

        void position(int value) {
            require(value >= 0 && value <= bytes.length, "PDF cursor is outside the input");
            position = value;
        }

        void skipWhitespace() {
            while (position < bytes.length) {
                var value = bytes[position] & 0xff;
                if (isWhitespace(value)) {
                    position++;
                } else if (value == '%') {
                    while (position < bytes.length && bytes[position] != '\n' && bytes[position] != '\r') {
                        position++;
                    }
                } else {
                    break;
                }
            }
        }

        boolean peek(char value) {
            skipWhitespace();
            return position < bytes.length && bytes[position] == value;
        }

        boolean consume(String value) {
            skipWhitespace();
            var length = value.length();
            if (position + length > bytes.length) {
                return false;
            }
            for (int index = 0; index < length; index++) {
                if ((bytes[position + index] & 0xff) != value.charAt(index)) {
                    return false;
                }
            }
            position += length;
            return true;
        }

        boolean peekKeyword(String keyword) {
            var saved = position;
            skipWhitespace();
            var length = keyword.length();
            if (length == 0 || position + length > bytes.length) {
                position = saved;
                return false;
            }
            for (int i = 0; i < length; i++) {
                var ch = bytes[position + i] & 0xff;
                if (ch != keyword.charAt(i) || isDelimiter(ch)) {
                    position = saved;
                    return false;
                }
            }
            var end = position + length;
            var matches = end == bytes.length || isDelimiter(bytes[end] & 0xff);
            position = saved;
            return matches;
        }

        void expectKeyword(String keyword) {
            var token = readToken();
            require(token.equals(keyword), "Expected " + keyword + " but found " + token);
        }

        @Nullable String readTokenOrNull() {
            skipWhitespace();
            if (position >= bytes.length) {
                return null;
            }
            var start = position;
            while (position < bytes.length && !isDelimiter(bytes[position] & 0xff)) {
                position++;
            }
            if (position == start) {
                return null;
            }
            return new String(bytes, start, position - start, StandardCharsets.ISO_8859_1);
        }

        String readToken() {
            skipWhitespace();
            require(position < bytes.length, "Unexpected end of PDF input");
            var start = position;
            while (position < bytes.length && !isDelimiter(bytes[position] & 0xff)) {
                position++;
            }
            require(position > start, "Expected a PDF token");
            return new String(bytes, start, position - start, StandardCharsets.ISO_8859_1);
        }

        int readInteger(String description) {
            var value = readLong(description);
            require(value >= Integer.MIN_VALUE && value <= Integer.MAX_VALUE,
                description + " is outside the integer range");
            return (int) value;
        }

        long readLong(String description) {
            var token = readToken();
            require(isInteger(token), description + " is not an integer");
            try {
                return Long.parseLong(token);
            } catch (NumberFormatException exception) {
                throw new IllegalArgumentException(description + " is outside the long range", exception);
            }
        }

        String readName() {
            skipWhitespace();
            require(position < bytes.length && bytes[position] == '/', "Expected a PDF name");
            position++;
            var start = position;
            while (position < bytes.length) {
                var value = bytes[position] & 0xff;
                if (isDelimiter(value)) {
                    return new String(bytes, start, position - start, StandardCharsets.ISO_8859_1);
                }
                if (value == '#') {
                    break;
                }
                position++;
            }
            if (position >= bytes.length) {
                return new String(bytes, start, position - start, StandardCharsets.ISO_8859_1);
            }
            var output = new ByteArrayOutputStream(Math.max(16, position - start + 8));
            output.write(bytes, start, position - start);
            while (position < bytes.length && !isDelimiter(bytes[position] & 0xff)) {
                var value = bytes[position++] & 0xff;
                if (value == '#') {
                    require(position + 2 <= bytes.length, "Truncated PDF name escape");
                    var high = Character.digit((char) (bytes[position++] & 0xff), 16);
                    var low = Character.digit((char) (bytes[position++] & 0xff), 16);
                    require(high >= 0 && low >= 0, "Invalid PDF name escape");
                    output.write((high << 4) | low);
                } else {
                    output.write(value);
                }
            }
            return output.toString(StandardCharsets.ISO_8859_1);
        }

        byte[] readHexString() {
            skipWhitespace();
            require(position < bytes.length && bytes[position++] == '<', "Expected a PDF hex string");
            var output = new ByteArrayOutputStream();
            var high = -1;
            while (position < bytes.length) {
                var value = bytes[position++] & 0xff;
                if (value == '>') {
                    if (high >= 0) {
                        output.write(high << 4);
                    }
                    return output.toByteArray();
                }
                if (isWhitespace(value)) {
                    continue;
                }
                var nibble = Character.digit((char) value, 16);
                require(nibble >= 0, "Invalid PDF hex string");
                if (high < 0) {
                    high = nibble;
                } else {
                    output.write((high << 4) | nibble);
                    high = -1;
                }
            }
            throw new IllegalArgumentException("Unterminated PDF hex string");
        }

        byte[] readLiteralString() {
            skipWhitespace();
            require(position < bytes.length && bytes[position++] == '(', "Expected a PDF literal string");
            var output = new ByteArrayOutputStream();
            var nesting = 1;
            while (position < bytes.length) {
                var value = bytes[position++] & 0xff;
                if (value == '\\') {
                    require(position < bytes.length, "Truncated PDF string escape");
                    var escaped = bytes[position++] & 0xff;
                    switch (escaped) {
                        case 'n' -> output.write('\n');
                        case 'r' -> output.write('\r');
                        case 't' -> output.write('\t');
                        case 'b' -> output.write('\b');
                        case 'f' -> output.write('\f');
                        case '(', ')', '\\' -> output.write(escaped);
                        case '\r' -> {
                            if (position < bytes.length && bytes[position] == '\n') {
                                position++;
                            }
                        }
                        case '\n' -> {
                        }
                        default -> {
                            if (escaped >= '0' && escaped <= '7') {
                                var octal = escaped - '0';
                                for (int count = 1; count < 3 && position < bytes.length
                                    && bytes[position] >= '0' && bytes[position] <= '7'; count++) {
                                    octal = octal * 8 + bytes[position++] - '0';
                                }
                                output.write(octal & 0xff);
                            } else {
                                output.write(escaped);
                            }
                        }
                    }
                } else if (value == '(') {
                    nesting++;
                    output.write(value);
                } else if (value == ')') {
                    nesting--;
                    if (nesting == 0) {
                        return output.toByteArray();
                    }
                    output.write(value);
                } else if (value == '\r') {
                    // ISO 32000-2 7.3.4.2: unescaped CR or CRLF in a literal string decodes to a single LF.
                    if (position < bytes.length && bytes[position] == '\n') {
                        position++;
                    }
                    output.write('\n');
                } else {
                    output.write(value);
                }
            }
            throw new IllegalArgumentException("Unterminated PDF literal string");
        }

        void consumeStreamLineEnd() {
            if (position < bytes.length && bytes[position] == '\r') {
                position++;
                if (position < bytes.length && bytes[position] == '\n') {
                    position++;
                }
            } else if (position < bytes.length && bytes[position] == '\n') {
                position++;
            } else {
                throw new IllegalArgumentException("PDF stream keyword is not followed by a line ending");
            }
        }
    }
}
