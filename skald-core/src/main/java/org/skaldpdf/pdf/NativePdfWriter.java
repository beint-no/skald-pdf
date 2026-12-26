package org.skaldpdf.pdf;

import static org.skaldpdf.pdf.CosValue.*;

import org.jspecify.annotations.Nullable;
import org.skaldpdf.font.PdfFont;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.time.Instant;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;

/** Writes the compact PDF 2.0 subset emitted by Skald. */
final class NativePdfWriter {
    private static final byte[] HEADER = "%PDF-2.0\n%\u00e2\u00e3\u00cf\u00d3\n"
        .getBytes(StandardCharsets.ISO_8859_1);
    private static final byte[] STREAM_MARKER = "\nstream\n".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] ENDSTREAM = "\nendstream".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] ENDOBJ = "\nendobj\n".getBytes(StandardCharsets.US_ASCII);
    private static final char[] HEX = "0123456789ABCDEF".toCharArray();
    /** Imported references nested deeper than this are written afterwards, so long chains cannot exhaust the stack. */
    private static final int MAXIMUM_IMPORT_NESTING = 256;
    private static final Set<String> SKIPPED_IMPORTED_PAGE_KEYS = Set.of(
        "Type", "Parent", "MediaBox", "CropBox", "Resources", "Contents",
        "StructParents", "Annots", "AA", "JS", "PresSteps"
    );
    private static final Set<String> SKIPPED_IMPORTED_RESOURCE_KEYS = Set.of(
        "Font", "XObject", "ExtGState", "Shading"
    );
    private static final Set<String> UNSAFE_ANNOTATION_KEYS = Set.of("AA", "JS", "OpenAction");
    private static final Set<String> SAFE_ACTION_TYPES = Set.of("URI", "GoTo");
    private final int compressionLevel;
    private final Compression compression;
    private final boolean experimentalJpegXl;
    private final Revision6Encryption encryption;

    NativePdfWriter(WriterProperties properties) {
        this(properties, false);
    }

    NativePdfWriter(WriterProperties properties, boolean experimentalJpegXl) {
        Objects.requireNonNull(properties, "properties");
        this.compression = properties.compression();
        this.experimentalJpegXl = experimentalJpegXl;
        if (!compression.available()) {
            throw new IllegalStateException("Brotli writing requires skald-brotli, libbrotli and native-access permission");
        }
        this.compressionLevel = compression.deflateLevel();
        this.encryption = properties.encryption() == null ? null : new Revision6Encryption(properties.encryption());
    }

    void write(PdfDocument document, OutputStream target) {
        Objects.requireNonNull(document, "document");
        Objects.requireNonNull(target, "target");
        try {
            var source = encryption == null ? document.canonicalRewriteSource() : null;
            if (source == null) {
                writeObjects(buildObjects(document), target, HEADER);
            } else {
                writeCanonical(source, document.importedImageReplacements(), document.importedSoftMaskReplacements(),
                    document.shouldCompressImportedStreamsLosslessly(),
                    document.shouldDeduplicateImportedImagesLosslessly(),
                    document.shouldDeduplicateImportedFontProgramsLosslessly(),
                    document.shouldRemoveImportedTrueTypeHinting(),
                    document.shouldRemoveImportedUnusedGlyphs(), target);
            }
        } catch (IOException exception) {
            throw new IllegalStateException("Unable to write PDF", exception);
        }
    }

    private void writeCanonical(NativePdfParser source,
                                IdentityHashMap<CosValue.CosStream, org.skaldpdf.image.ImageData> images,
                                IdentityHashMap<CosValue.CosStream, org.skaldpdf.image.ImageData> softMasks,
                                boolean compressStreamsLosslessly,
                                boolean deduplicateImagesLosslessly,
                                boolean deduplicateFontProgramsLosslessly,
                                boolean removeTrueTypeHinting,
                                boolean removeUnusedGlyphs,
                                OutputStream target) throws IOException {
        var replacements = new IdentityHashMap<CosValue.CosStream, CosValue.CosStream>();
        images.forEach((stream, image) -> replacements.put(stream,
            replacementImage(stream, image, source.preservedImageColorComponents(stream),
                source.preservesImageSoftMask(stream, image.width(), image.height(), softMasks.containsKey(stream)))));
        softMasks.forEach((stream, mask) -> {
            var original = (CosValue.CosStream) source.resolve(stream.dictionary().get("SMask"));
            replacements.put(original, softMaskReplacement(original, mask));
        });
        var objects = new ObjectStore();
        if ((compression.brotli() || experimentalJpegXl) && source.canonicalRewriteConstraints()
            .contains(CanonicalRewriteConstraint.CONFORMANCE_PROFILE)) {
            throw new IllegalArgumentException("Extended output cannot retain an unvalidated PDF conformance profile");
        }
        var originalCatalog = (CosDictionary) source.resolve(source.catalogReference());
        var catalog = compression.brotli() ? BrotliExtensions.declare(source, originalCatalog) : originalCatalog;
        if (experimentalJpegXl) {
            var values = new LinkedHashMap<>(catalog.values());
            values.put("SkaldExperimentalJXL", new CosBoolean(true));
            values.put("Version", new CosName("2.0"));
            catalog = new CosDictionary(values);
        }
        var importer = new CanonicalImportContext(source, objects, replacements,
            compressStreamsLosslessly, deduplicateImagesLosslessly,
            deduplicateFontProgramsLosslessly, removeTrueTypeHinting, removeUnusedGlyphs, compression, catalog);
        objects.rootObject = importer.importReference(source.catalogReference());
        var trailer = new StringBuilder();
        source.trailer().values().entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(entry -> {
            if (!STRUCTURAL_TRAILER_KEYS.contains(entry.getKey())) {
                trailer.append(" /").append(name(entry.getKey())).append(' ')
                    .append(importer.direct(entry.getValue()));
            }
        });
        importer.finish();
        objects.trailerEntries = trailer.toString();
        var candidate = new ByteArrayOutputStream();
        writeObjects(objects, candidate, compression.brotli() || experimentalJpegXl ? HEADER : source.canonicalHeader());
        var bytes = candidate.toByteArray();
        var expected = source.semanticDigest(replacements, importer.referenceAliases(), catalog);
        var actual = NativePdfParser.fromOwned(bytes).semanticDigest(new IdentityHashMap<>());
        if (!MessageDigest.isEqual(expected, actual)) {
            throw new IllegalStateException("Canonical PDF rewrite changed document semantics");
        }
        target.write(bytes);
    }

    private CosValue.CosStream replacementImage(CosValue.CosStream source,
                                                        org.skaldpdf.image.ImageData image,
                                                        int preservedColorComponents,
                                                        boolean preserveSoftMask) {
        requireImageEncoding(image);
        if (image.jpegXl() && preservedColorComponents > 0) {
            throw new IllegalArgumentException("Experimental JPEG XL replacement does not support ICCBased images");
        }
        if ((!image.jpeg() && !image.jpegXl()) || image.hasAlpha() || image.components() != 1 && image.components() != 3) {
            throw new IllegalArgumentException("Imported image replacements must be opaque DeviceGray/DeviceRGB encoded images");
        }
        if (preservedColorComponents > 0 && image.components() != preservedColorComponents) {
            throw new IllegalArgumentException("A replacement JPEG must preserve the ICC color component count");
        }
        var values = new LinkedHashMap<String, CosValue>(source.dictionary().values());
        values.keySet().removeAll(IMAGE_ENCODING_KEYS);
        if (preserveSoftMask) {
            values.put("SMask", source.dictionary().get("SMask"));
        }
        values.put("Type", new CosValue.CosName("XObject"));
        values.put("Subtype", new CosValue.CosName("Image"));
        values.put("Width", new CosValue.CosNumber(Integer.toString(image.width())));
        values.put("Height", new CosValue.CosNumber(Integer.toString(image.height())));
        values.put("ColorSpace", preservedColorComponents > 0
            ? source.dictionary().get("ColorSpace")
            : new CosValue.CosName(image.components() == 1 ? "DeviceGray" : "DeviceRGB"));
        values.put("BitsPerComponent", new CosValue.CosNumber("8"));
        values.put("Filter", new CosValue.CosName(image.jpegXl() ? "JXLDecode" : "DCTDecode"));
        return CosValue.CosStream.fromOwned(new CosValue.CosDictionary(values), image.samples());
    }

    /** A resampled soft mask: 8-bit DeviceGray, Flate-compressed, other entries kept. */
    private CosValue.CosStream softMaskReplacement(CosValue.CosStream source, org.skaldpdf.image.ImageData mask) {
        var values = new LinkedHashMap<String, CosValue>(source.dictionary().values());
        values.keySet().removeAll(IMAGE_ENCODING_KEYS);
        values.put("Type", new CosValue.CosName("XObject"));
        values.put("Subtype", new CosValue.CosName("Image"));
        values.put("Width", new CosValue.CosNumber(Integer.toString(mask.width())));
        values.put("Height", new CosValue.CosNumber(Integer.toString(mask.height())));
        values.put("ColorSpace", new CosValue.CosName("DeviceGray"));
        values.put("BitsPerComponent", new CosValue.CosNumber("8"));
        values.put("Filter", new CosValue.CosName(compression.brotli() ? "BrotliDecode" : "FlateDecode"));
        return CosValue.CosStream.fromOwned(new CosValue.CosDictionary(values), compress(mask.samples()));
    }

    private ObjectStore buildObjects(PdfDocument document) {
        if (encryption != null && document.signatureField() != null) {
            throw new IllegalStateException("A PDF cannot be both encrypted and reserved for signing");
        }
        var objects = new ObjectStore();
        var pages = document.pages();
        var fontUsage = collectFonts(pages);
        var fontObjects = new IdentityHashMap<PdfFont, Integer>();
        fontUsage.forEach((font, usage) -> fontObjects.put(font, addFont(objects, font, usage)));
        var sharedImages = new IdentityHashMap<org.skaldpdf.image.ImageData, Integer>();
        var sharedOpacities = new LinkedHashMap<Float, Integer>();

        var pagesObject = objects.reserve();
        var pageObjects = new ArrayList<Integer>(pages.size());
        pages.forEach(ignored -> pageObjects.add(objects.reserve()));
        var signature = document.signatureField();
        Integer signatureObject = null;
        Integer signatureWidget = null;
        if (signature != null) {
            if (signature.pageNumber() > pageObjects.size()) {
                throw new IllegalArgumentException("Signature targets a page that does not exist");
            }
            signatureObject = objects.reserveUnpacked();
            signatureWidget = objects.reserveUnpacked();
        }
        var importers = new IdentityHashMap<NativePdfParser, ImportContext>();
        var importerOrder = new ArrayList<ImportContext>();
        for (int index = 0; index < pages.size(); index++) {
            var imported = pages.get(index).importedPage();
            if (imported != null) {
                importers.computeIfAbsent(imported.source(), source -> {
                    var context = new ImportContext(source, objects, encryption);
                    importerOrder.add(context);
                    return context;
                }).map(imported.reference(), pageObjects.get(index));
            }
        }

        int saveGraphicsState = -1;
        for (int index = 0; index < pages.size(); index++) {
            var page = pages.get(index);
            var imported = page.importedPage();
            var content = page.content();
            // A Contents array is a single graphics program (ISO 32000-2, 7.7.3.3).
            // Isolate the original streams together so their final CTM or clip cannot affect overlays.
            if (imported != null && !content.isBlank() && imported.dictionary().get("Contents") != null) {
                if (saveGraphicsState < 0) {
                    saveGraphicsState = objects.add(stream("", ascii("q\n"), false));
                }
                content = "\nQ\n" + content;
            }
            var contentObject = imported != null && content.isBlank()
                ? -1
                : objects.add(stream("", ascii(content), true));
            var imageObjects = addImages(objects, page.images(), sharedImages);
            var opacityObjects = addOpacities(objects, page.opacities(), sharedOpacities);
            var shadingObjects = addShadings(objects, page.shadings());
            var linkObjects = addLinks(objects, page.links(), pageObjects, pages);
            if (signature != null && signature.pageNumber() == index + 1) {
                linkObjects = new ArrayList<>(linkObjects);
                linkObjects.add(signatureWidget);
            }
            byte[] pageBody;
            if (imported == null) {
                var resources = resources(page, fontObjects, imageObjects, opacityObjects, shadingObjects);
                var media = rectangle(0, 0, page.getPageSize().getWidth(), page.getPageSize().getHeight());
                var crop = rectangle(page.getCropBox().getLeft(), page.getCropBox().getBottom(),
                    page.getCropBox().getWidth(), page.getCropBox().getHeight());
                var body = new StringBuilder("<< /Type /Page /Parent ").append(pagesObject)
                    .append(" 0 R /MediaBox ").append(media)
                    .append(" /CropBox ").append(crop)
                    .append(" /Resources ").append(resources)
                    .append(" /Contents ").append(contentObject).append(" 0 R");
                appendAnnots(body, linkObjects);
                pageBody = ascii(body.append(" >>").toString());
            } else {
                var replacements = replacementImages(document, index + 1, objects, sharedImages);
                var importer = importers.get(imported.source());
                importer.resetEncryptedString();
                pageBody = importedPage(imported, page, pagesObject, saveGraphicsState, contentObject, fontObjects,
                    imageObjects, opacityObjects, shadingObjects, linkObjects,
                    importer, replacements);
                if (importer.consumeEncryptedString()) {
                    objects.markUnpacked(pageObjects.get(index));
                }
            }
            objects.set(pageObjects.get(index), pageBody);
        }
        importerOrder.forEach(ImportContext::finish);
        objects.set(pagesObject, ascii(format("<< /Type /Pages /Count %d /Kids [%s] >>",
            pageObjects.size(), references(pageObjects))));

        var metadataObject = objects.add(stream("/Type /Metadata /Subtype /XML",
            xmp(document.getDocumentInfo(), document.language()).getBytes(StandardCharsets.UTF_8), false));
        var catalog = new StringBuilder("<< /Type /Catalog /Version /2.0 /Pages ")
            .append(pagesObject).append(" 0 R /Metadata ").append(metadataObject)
            .append(" 0 R /ViewerPreferences << /DisplayDocTitle true >>");
        if (compression.brotli() || importers.keySet().stream().anyMatch(NativePdfParser::usesBrotli)) {
            catalog.append(" /Extensions << /PDFa << /Type /DeveloperExtensions /BaseVersion /2.0 /ExtensionLevel 1")
                .append(" /ExtensionRevision ").append(literalString("2026"))
                .append(" /URL ").append(literalString("https://pdfa.org/resource/extension-brotli")).append(" >> >>");
        }
        if (experimentalJpegXl) catalog.append(" /SkaldExperimentalJXL true");
        if (!document.language().isEmpty()) {
            catalog.append(" /Lang ").append(literalString(document.language()));
        }
        if (!document.outlines().isEmpty()) {
            catalog.append(" /Outlines ")
                .append(addOutlines(objects, document, pageObjects)).append(" 0 R");
        }
        if (!document.namedDestinations().isEmpty()) {
            catalog.append(" /Names << /Dests ")
                .append(addNamedDestinations(objects, document, pageObjects)).append(" 0 R >>");
        }
        if (signature != null) {
            writeSignatureObjects(objects, signature, signatureObject, signatureWidget,
                pageObjects.get(signature.pageNumber() - 1));
            catalog.append(" /AcroForm << /Fields [").append(signatureWidget)
                .append(" 0 R] /SigFlags 3 >>");
        }
        var catalogObject = objects.add(ascii(catalog.append(" >>").toString()));
        objects.rootObject = catalogObject;
        if (encryption != null) {
            objects.encryptObject = objects.reserveUnpacked();
            objects.set(objects.encryptObject, ascii("<< " + encryption.dictionary() + " >>"));
        }
        return objects;
    }

    private static byte[] importedPage(ImportedPage imported, PdfPage page, int pagesObject,
                                       int saveGraphicsState, int overlayContentObject, Map<PdfFont, Integer> fonts,
                                       Map<String, Integer> images, Map<String, Integer> opacities,
                                       Map<String, Integer> shadings, List<Integer> links,
                                       ImportContext importer, Map<String, Integer> imageReplacements) {
        var dictionary = imported.dictionary();
        var result = new StringBuilder("<< /Type /Page /Parent ").append(pagesObject).append(" 0 R");
        dictionary.entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(entry -> {
            if (!SKIPPED_IMPORTED_PAGE_KEYS.contains(entry.getKey())) {
                result.append(" /").append(name(entry.getKey())).append(' ')
                    .append(importer.direct(entry.getValue()));
            }
        });
        var media = dictionary.get("MediaBox");
        result.append(" /MediaBox ").append(media == null
            ? rectangle(0, 0, page.getPageSize().getWidth(), page.getPageSize().getHeight())
            : importer.direct(media));
        var crop = dictionary.get("CropBox");
        if (crop != null) {
            result.append(" /CropBox ").append(importer.direct(crop));
        }
        result.append(" /Resources ")
            .append(importedResources(imported, page, fonts, images, opacities, shadings, importer,
                imageReplacements));
        var rawContents = dictionary.get("Contents");
        var contents = importer.resolve(rawContents);
        if (overlayContentObject < 0) {
            if (rawContents != null) {
                result.append(" /Contents ").append(importer.direct(rawContents));
            }
        } else if (rawContents != null) {
            result.append(" /Contents [").append(saveGraphicsState).append(" 0 R ");
            if (contents instanceof CosArray array) {
                array.values().forEach(value -> result.append(importer.direct(value)).append(' '));
            } else {
                result.append(importer.direct(rawContents)).append(' ');
            }
            result.append(overlayContentObject).append(" 0 R]");
        } else {
            result.append(" /Contents ").append(overlayContentObject).append(" 0 R");
        }
        var existingAnnots = importer.resolve(dictionary.get("Annots"));
        if (existingAnnots != null || !links.isEmpty()) {
            result.append(" /Annots [");
            if (existingAnnots instanceof CosArray array) {
                array.values().forEach(value -> {
                    var sanitized = importer.sanitizedAnnotation(value);
                    if (sanitized != null) {
                        result.append(sanitized).append(' ');
                    }
                });
            } else if (existingAnnots != null) {
                var sanitized = importer.sanitizedAnnotation(existingAnnots);
                if (sanitized != null) {
                    result.append(sanitized).append(' ');
                }
            }
            links.forEach(object -> result.append(object).append(" 0 R "));
            result.append(']');
        }
        return ascii(result.append(" >>").toString());
    }

    private static String importedResources(ImportedPage imported, PdfPage page, Map<PdfFont, Integer> fonts,
                                            Map<String, Integer> images, Map<String, Integer> opacities,
                                            Map<String, Integer> shadings, ImportContext importer,
                                            Map<String, Integer> imageReplacements) {
        var resourcesValue = imported.dictionary().get("Resources");
        var resources = resourcesValue == null
            ? Map.<String, CosValue>of()
            : importer.dictionary(resourcesValue, "page Resources").values();
        var result = new StringBuilder("<<");
        resources.entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(entry -> {
            if (!SKIPPED_IMPORTED_RESOURCE_KEYS.contains(entry.getKey())) {
                result.append(" /").append(name(entry.getKey())).append(' ')
                    .append(importer.direct(entry.getValue()));
            }
        });
        var fontAdditions = new LinkedHashMap<String, Integer>();
        page.fonts().forEach((font, resourceName) -> fontAdditions.put(resourceName, fonts.get(font)));
        appendImportedResourceCategory(result, "Font", resources.get("Font"), fontAdditions, importer, Map.of());
        appendImportedResourceCategory(result, "XObject", resources.get("XObject"), images, importer,
            imageReplacements);
        appendImportedResourceCategory(result, "ExtGState", resources.get("ExtGState"), opacities, importer, Map.of());
        appendImportedResourceCategory(result, "Shading", resources.get("Shading"), shadings, importer, Map.of());
        return result.append(" >>").toString();
    }

    private static void appendImportedResourceCategory(StringBuilder result, String category,
                                                       CosValue existingValue, Map<String, Integer> additions,
                                                       ImportContext importer, Map<String, Integer> replacements) {
        if (existingValue == null && additions.isEmpty()) {
            return;
        }
        result.append(" /").append(category).append(" <<");
        if (existingValue != null) {
            var existing = importer.dictionary(existingValue, category + " resources");
            existing.values().entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(entry -> {
                result.append(" /").append(name(entry.getKey())).append(' ');
                var replacement = replacements.get(entry.getKey());
                if (replacement != null) {
                    result.append(replacement).append(" 0 R");
                } else {
                    result.append(importer.direct(entry.getValue()));
                }
            });
        }
        additions.forEach((resourceName, object) -> result.append(" /").append(resourceName).append(' ')
            .append(object).append(" 0 R"));
        result.append(" >>");
    }

    private int addFont(ObjectStore objects, PdfFont font, FontAggregate usage) {
        var program = font.subsetProgram(usage.glyphs());
        var fontFile = objects.add(stream("/Length1 " + program.length, program, true));
        var metrics = font.metrics();
        var postScriptName = subsetTag(font, usage.glyphs()) + "+" + pdfFontName(font);
        var flags = 32 | (metrics.fixedPitch() ? 1 : 0)
            | (metrics.italicAngle() != 0 ? 64 : 0)
            | (font.bold() ? 262_144 : 0);
        var descriptor = objects.add(ascii(format(
            "<< /Type /FontDescriptor /FontName /%s /Flags %d /FontBBox [%d %d %d %d] "
                + "/ItalicAngle %s /Ascent %d /Descent %d /CapHeight %d /StemV %d /FontFile2 %d 0 R >>",
            postScriptName, flags,
            metrics.pdfUnit(metrics.xMin()), metrics.pdfUnit(metrics.yMin()),
            metrics.pdfUnit(metrics.xMax()), metrics.pdfUnit(metrics.yMax()),
            number(metrics.italicAngle()), metrics.pdfUnit(metrics.ascent()),
            metrics.pdfUnit(metrics.descent()), metrics.pdfUnit(metrics.capHeight()),
            font.bold() ? 120 : 80, fontFile)));
        var widths = widths(font.widths(usage.glyphs()));
        var cidFontBody = ascii(format(
            "<< /Type /Font /Subtype /CIDFontType2 /BaseFont /%s "
                + "/CIDSystemInfo << /Registry %s /Ordering %s /Supplement 0 >> "
                + "/FontDescriptor %d 0 R /CIDToGIDMap /Identity /DW 1000 /W %s >>",
            postScriptName, literalString("Adobe"), literalString("Identity"), descriptor, widths));
        var cidFont = encryption == null ? objects.add(cidFontBody) : objects.addUnpacked(cidFontBody);
        var toUnicode = objects.add(stream("", toUnicode(usage.unicodeByGlyph), true));
        return objects.add(ascii(format(
            "<< /Type /Font /Subtype /Type0 /BaseFont /%s /Encoding /Identity-H "
                + "/DescendantFonts [%d 0 R] /ToUnicode %d 0 R >>",
            postScriptName, cidFont, toUnicode)));
    }

    private Map<String, Integer> addImages(ObjectStore objects, List<PdfPage.ImageResource> images,
                                           IdentityHashMap<org.skaldpdf.image.ImageData, Integer> shared) {
        var result = new LinkedHashMap<String, Integer>();
        for (var resource : images) {
            result.put(resource.name(), addImageObject(objects, resource.image(), shared));
        }
        return result;
    }

    private Map<String, Integer> replacementImages(PdfDocument document, int pageNumber, ObjectStore objects,
                                                   IdentityHashMap<org.skaldpdf.image.ImageData, Integer> shared) {
        var result = new LinkedHashMap<String, Integer>();
        document.importedPageImageReplacements().forEach((key, image) -> {
            if (key.pageNumber() == pageNumber) {
                result.put(key.resourceName(), addImageObject(objects, image, shared));
            }
        });
        return result;
    }

    private int addImageObject(ObjectStore objects, org.skaldpdf.image.ImageData image,
                               IdentityHashMap<org.skaldpdf.image.ImageData, Integer> shared) {
        var existing = shared.get(image);
        if (existing != null) {
            return existing;
        }
        var alpha = image.alphaBuffer();
        var softMask = alpha == null ? null : objects.add(stream(
            format("/Type /XObject /Subtype /Image /Width %d /Height %d /ColorSpace /DeviceGray "
                + "/BitsPerComponent 8 /DecodeParms << /Predictor 15 /Colors 1 /BitsPerComponent 8 /Columns %d >>",
                image.width(), image.height(), image.width()),
            pngPredictor(alpha, image.width(), image.height(), 1), true));
        var dictionary = new StringBuilder("/Type /XObject /Subtype /Image")
            .append(" /Width ").append(image.width())
            .append(" /Height ").append(image.height())
            .append(" /ColorSpace ").append(image.components() == 1 ? "/DeviceGray" : "/DeviceRGB")
            .append(" /BitsPerComponent 8");
        if (softMask != null) {
            dictionary.append(" /SMask ").append(softMask).append(" 0 R");
        }
        int object;
        requireImageEncoding(image);
        if (image.jpeg() || image.jpegXl()) {
            var filter = image.jpegXl() ? "/JXLDecode" : "/DCTDecode";
            if (encryption == null) {
                object = objects.add(encodedImageStream(dictionary.toString(), image, filter));
            } else {
                object = objects.add(stream(dictionary.toString(), image.samples(), false, filter));
            }
        } else {
            dictionary.append(" /DecodeParms << /Predictor 15 /Colors ").append(image.components())
                .append(" /BitsPerComponent 8 /Columns ").append(image.width()).append(" >>");
            object = objects.add(stream(dictionary.toString(),
                pngPredictor(image.sampleBuffer(), image.width(), image.height(), image.components()), true));
        }
        shared.put(image, object);
        return object;
    }

    private static byte[] encodedImageStream(String dictionary, org.skaldpdf.image.ImageData image, String filter) {
        var length = image.sampleLength();
        var header = new StringBuilder("<< ").append(dictionary)
            .append(" /Filter ").append(filter)
            .append(" /Length ").append(length).append(" >>\nstream\n");
        return streamObject(header, image.sampleBuffer());
    }

    private void requireImageEncoding(org.skaldpdf.image.ImageData image) {
        if (image.jpegXl() && !experimentalJpegXl) {
            throw new IllegalArgumentException("JPEG XL PDF output needs withExperimentalJpegXl(); /JXLDecode is provisional");
        }
    }

    private static byte[] pngPredictor(ByteBuffer samples, int width, int height, int components) {
        var rowBytes = Math.multiplyExact(width, components);
        var sampleLength = samples.remaining();
        if (sampleLength != Math.multiplyExact(rowBytes, height)) {
            throw new IllegalArgumentException("Raster sample length does not match its dimensions");
        }
        var result = new byte[Math.addExact(sampleLength, height)];
        var candidates = new byte[5][rowBytes];
        var currentRow = new byte[rowBytes];
        var previousRow = new byte[rowBytes];
        for (int row = 0; row < height; row++) {
            samples.get(row * rowBytes, currentRow);
            var bestFilter = 0;
            var bestScore = Long.MAX_VALUE;
            for (int filter = 0; filter <= 4; filter++) {
                var score = 0L;
                var candidate = candidates[filter];
                for (int column = 0; column < rowBytes; column++) {
                    var current = currentRow[column] & 0xff;
                    var left = column >= components ? currentRow[column - components] & 0xff : 0;
                    var up = row > 0 ? previousRow[column] & 0xff : 0;
                    var upperLeft = row > 0 && column >= components
                        ? previousRow[column - components] & 0xff : 0;
                    var prediction = switch (filter) {
                        case 0 -> 0;
                        case 1 -> left;
                        case 2 -> up;
                        case 3 -> (left + up) >>> 1;
                        case 4 -> paeth(left, up, upperLeft);
                        default -> throw new AssertionError();
                    };
                    candidate[column] = (byte) (current - prediction);
                    score += Math.abs((int) candidate[column]);
                    if (score >= bestScore) {
                        break;
                    }
                }
                if (score < bestScore) {
                    bestScore = score;
                    bestFilter = filter;
                }
            }
            var targetOffset = row * (rowBytes + 1);
            result[targetOffset] = (byte) bestFilter;
            System.arraycopy(candidates[bestFilter], 0, result, targetOffset + 1, rowBytes);
            var swap = previousRow;
            previousRow = currentRow;
            currentRow = swap;
        }
        return result;
    }

    private static int paeth(int left, int up, int upperLeft) {
        var prediction = left + up - upperLeft;
        var leftDistance = Math.abs(prediction - left);
        var upDistance = Math.abs(prediction - up);
        var upperLeftDistance = Math.abs(prediction - upperLeft);
        if (leftDistance <= upDistance && leftDistance <= upperLeftDistance) {
            return left;
        }
        return upDistance <= upperLeftDistance ? up : upperLeft;
    }

    private static Map<String, Integer> addOpacities(ObjectStore objects, Map<Float, String> opacities,
                                                     Map<Float, Integer> shared) {
        var result = new LinkedHashMap<String, Integer>();
        opacities.forEach((opacity, resourceName) -> result.put(resourceName,
            shared.computeIfAbsent(opacity, value -> objects.add(ascii(
                format("<< /Type /ExtGState /ca %s /CA %s >>", number(value), number(value)))))));
        return result;
    }

    private static String resources(PdfPage page, Map<PdfFont, Integer> fonts,
                                    Map<String, Integer> images, Map<String, Integer> opacities,
                                    Map<String, Integer> shadings) {
        var result = new StringBuilder("<<");
        if (!page.fonts().isEmpty()) {
            result.append(" /Font <<");
            page.fonts().forEach((font, resourceName) -> result.append(" /").append(resourceName).append(' ')
                .append(fonts.get(font)).append(" 0 R"));
            result.append(" >>");
        }
        appendResourceMap(result, "XObject", images);
        appendResourceMap(result, "ExtGState", opacities);
        appendResourceMap(result, "Shading", shadings);
        return result.append(" >>").toString();
    }

    private static Map<String, Integer> addShadings(ObjectStore objects, List<PdfPage.ShadingResource> shadings) {
        var result = new LinkedHashMap<String, Integer>();
        for (var shading : shadings) {
            var function = objects.add(ascii(format(
                "<< /FunctionType 2 /Domain [0 1] /C0 [%s %s %s] /C1 [%s %s %s] /N 1 >>",
                number(shading.start().red()), number(shading.start().green()), number(shading.start().blue()),
                number(shading.end().red()), number(shading.end().green()), number(shading.end().blue()))));
            result.put(shading.name(), objects.add(ascii(format(
                "<< /ShadingType 2 /ColorSpace /DeviceRGB /Coords [%s %s %s %s] /Function %d 0 R /Extend [true true] >>",
                number(shading.x0()), number(shading.y0()), number(shading.x1()), number(shading.y1()), function))));
        }
        return result;
    }

    private List<Integer> addLinks(ObjectStore objects, List<PdfPage.LinkAnnotation> links,
                                          List<Integer> pageObjects, List<PdfPage> pages) {
        var result = new ArrayList<Integer>(links.size());
        for (var link : links) {
            var bounds = link.bounds();
            var action = link.uri() != null
                ? "<< /Type /Action /S /URI /URI " + literalString(link.uri()) + " >>"
                : link.namedDestination() != null
                    ? "<< /Type /Action /S /GoTo /D " + literalString(link.namedDestination()) + " >>"
                    : goToAction(link.destinationPage(), pageObjects, pages);
            var hasEncryptedString = encryption != null && (link.uri() != null || link.namedDestination() != null);
            var body = ascii(format(
                "<< /Type /Annot /Subtype /Link /Rect [%s %s %s %s] /Border [0 0 0] /F 4 /H /N /A %s >>",
                number(bounds.getLeft()), number(bounds.getBottom()),
                number(bounds.getRight()), number(bounds.getTop()),
                action));
            result.add(hasEncryptedString ? objects.addUnpacked(body) : objects.add(body));
        }
        return result;
    }

    private static String goToAction(int pageNumber, List<Integer> pageObjects, List<PdfPage> pages) {
        if (pageNumber < 1 || pageNumber > pageObjects.size()) {
            throw new IllegalArgumentException("Link targets a page that does not exist: " + pageNumber);
        }
        return format("<< /Type /Action /S /GoTo /D [%d 0 R /XYZ null %s null] >>",
            pageObjects.get(pageNumber - 1), number(pages.get(pageNumber - 1).getPageSize().getHeight()));
    }

    private void writeSignatureObjects(ObjectStore objects, SignatureField field,
                                       int signatureObject, int widgetObject, int pageObject) {
        var bounds = field.rect();
        var hexDigits = field.reservedContentBytes() * 2;
        var contents = "0".repeat(hexDigits);
        var byteRange = "/ByteRange [0 0000000000 0000000000 0000000000]";
        var dictionary = new StringBuilder("<< /Type /Sig /Filter /Adobe.PPKLite /SubFilter /")
            .append(field.subFilter()).append(' ')
            .append(byteRange)
            .append(" /Contents <").append(contents).append('>');
        if (!field.pdfDate().isEmpty()) {
            dictionary.append(" /M ").append(literalString(field.pdfDate()));
        }
        if (!field.reason().isEmpty()) {
            dictionary.append(" /Reason ").append(literalString(field.reason()));
        }
        if (!field.location().isEmpty()) {
            dictionary.append(" /Location ").append(literalString(field.location()));
        }
        if (!field.contact().isEmpty()) {
            dictionary.append(" /ContactInfo ").append(literalString(field.contact()));
        }
        objects.set(signatureObject, ascii(dictionary.append(" >>").toString()));
        var widget = new StringBuilder("<< /Type /Annot /Subtype /Widget /FT /Sig /T ")
            .append(literalString(field.fieldName()))
            .append(" /F 132 /P ").append(pageObject).append(" 0 R /V ").append(signatureObject)
            .append(" 0 R /Rect [")
            .append(number(bounds.getLeft())).append(' ').append(number(bounds.getBottom())).append(' ')
            .append(number(bounds.getRight())).append(' ').append(number(bounds.getTop()))
            .append("] /H /N");
        if (field.visible()) {
            var appearance = objects.add(stream(
                format("/Type /XObject /Subtype /Form /BBox [0 0 %s %s] "
                    + "/Resources << /ExtGState << /Gs1 << /Type /ExtGState /ca 0.08 >> >> >>",
                    number(bounds.getWidth()), number(bounds.getHeight())),
                ascii(format(
                    "q 0.09 0.33 0.25 RG 1.25 w 2 2 %s %s re S /Gs1 gs 0.09 0.33 0.25 rg 2 2 %s %s re f Q\n",
                    number(Math.max(0, bounds.getWidth() - 4)),
                    number(Math.max(0, bounds.getHeight() - 4)),
                    number(Math.max(0, bounds.getWidth() - 4)),
                    number(Math.max(0, bounds.getHeight() - 4)))),
                false));
            widget.append(" /AP << /N ").append(appearance).append(" 0 R >>");
        }
        objects.set(widgetObject, ascii(widget.append(" >>").toString()));
    }

    private static void appendAnnots(StringBuilder body, List<Integer> links) {
        if (links.isEmpty()) {
            return;
        }
        body.append(" /Annots [");
        links.forEach(object -> body.append(object).append(" 0 R "));
        body.append(']');
    }

    private int addNamedDestinations(ObjectStore objects, PdfDocument document, List<Integer> pageObjects) {
        var dests = document.namedDestinations().stream()
            .sorted(java.util.Comparator.comparing(NamedDestination::name))
            .toList();
        var names = new StringBuilder("[");
        for (var dest : dests) {
            if (dest.pageNumber() > pageObjects.size()) {
                throw new IllegalArgumentException("Named destination targets a missing page: " + dest.name());
            }
            names.append(literalString(dest.name())).append(" [")
                .append(pageObjects.get(dest.pageNumber() - 1)).append(" 0 R /XYZ null ")
                .append(number(dest.top())).append(" null] ");
        }
        var body = ascii("<< /Names " + names.append("] >>"));
        return encryption == null ? objects.add(body) : objects.addUnpacked(body);
    }

    private int addOutlines(ObjectStore objects, PdfDocument document, List<Integer> pageObjects) {
        var items = document.outlines();
        var root = objects.reserve();
        var itemObjects = new ArrayList<Integer>(items.size());
        items.forEach(ignored -> itemObjects.add(encryption == null ? objects.reserve() : objects.reserveUnpacked()));
        for (int index = 0; index < items.size(); index++) {
            var item = items.get(index);
            if (item.pageNumber() > pageObjects.size()) {
                throw new IllegalArgumentException("Outline targets a page that does not exist: " + item.pageNumber());
            }
            var page = document.pages().get(item.pageNumber() - 1);
            var body = new StringBuilder("<< /Title ").append(textString(item.title()))
                .append(" /Parent ").append(root).append(" 0 R");
            if (index > 0) {
                body.append(" /Prev ").append(itemObjects.get(index - 1)).append(" 0 R");
            }
            if (index + 1 < items.size()) {
                body.append(" /Next ").append(itemObjects.get(index + 1)).append(" 0 R");
            }
            body.append(" /Dest [").append(pageObjects.get(item.pageNumber() - 1)).append(" 0 R /XYZ null ")
                .append(number(page.getPageSize().getHeight())).append(" null] >>");
            objects.set(itemObjects.get(index), ascii(body.toString()));
        }
        objects.set(root, ascii(format("<< /Type /Outlines /First %d 0 R /Last %d 0 R /Count %d >>",
            itemObjects.getFirst(), itemObjects.getLast(), itemObjects.size())));
        return root;
    }

    private static void appendResourceMap(StringBuilder target, String type, Map<String, Integer> values) {
        if (values.isEmpty()) {
            return;
        }
        target.append(" /").append(type).append(" <<");
        values.forEach((name, object) -> target.append(" /").append(name).append(' ')
            .append(object).append(" 0 R"));
        target.append(" >>");
    }

    private void writeObjects(ObjectStore objects, OutputStream output, byte[] header) throws IOException {
        var packed = packSmallObjects(objects);
        var target = new CountingOutputStream(output);
        target.write(header);
        var offsets = new long[objects.size() + 2];
        for (int number = 1; number <= objects.size(); number++) {
            if (packed.containsKey(number)) {
                continue;
            }
            offsets[number] = target.count();
            writeIndirect(target, number, objects.get(number));
        }
        var xrefNumber = objects.size() + 1;
        var xrefOffset = target.count();
        offsets[xrefNumber] = xrefOffset;
        var compressedXref = deflate(xref(offsets, packed, xrefNumber));
        var xrefDictionary = format(
            "/Type /XRef /Size %d /Root %d 0 R /W [1 8 4] /Index [0 %d] ",
            xrefNumber + 1, objects.rootObject, xrefNumber + 1);
        if (objects.trailerEntries == null) {
            var identifier = fileIdentifier(objects);
            xrefDictionary += "/ID [<" + identifier + "> <" + identifier + ">] ";
        } else {
            xrefDictionary += objects.trailerEntries;
        }
        if (objects.encryptObject != 0) {
            xrefDictionary += "/Encrypt " + objects.encryptObject + " 0 R ";
        }
        writeIndirect(target, xrefNumber, stream(xrefDictionary, compressedXref, false, "/FlateDecode", false));
        target.write(ascii(format("startxref\n%d\n%%%%EOF\n", xrefOffset)));
        target.flush();
    }

    private Map<Integer, PackedLocation> packSmallObjects(ObjectStore objects) {
        var candidates = new ArrayList<Integer>();
        for (int number = 1; number <= objects.size(); number++) {
            var body = objects.get(number);
            if (number != objects.rootObject && body.length <= 4_096 && !isStream(body)
                && objects.mayPack(number)) {
                candidates.add(number);
            }
        }
        var result = new LinkedHashMap<Integer, PackedLocation>();
        for (int offset = 0; offset < candidates.size(); offset += 100) {
            var group = candidates.subList(offset, Math.min(offset + 100, candidates.size()));
            var header = new StringBuilder(group.size() * 10);
            var bodies = new ByteArrayOutputStream();
            for (int index = 0; index < group.size(); index++) {
                var objectNumber = group.get(index);
                header.append(objectNumber).append(' ').append(bodies.size()).append(' ');
                try {
                    bodies.write(objects.get(objectNumber));
                    bodies.write('\n');
                } catch (IOException impossible) {
                    throw new AssertionError(impossible);
                }
            }
            var headerBytes = ascii(header.toString());
            var payload = new ByteArrayOutputStream(headerBytes.length + bodies.size());
            try {
                payload.write(headerBytes);
                bodies.writeTo(payload);
            } catch (IOException impossible) {
                throw new AssertionError(impossible);
            }
            var objectStream = objects.add(stream(
                format("/Type /ObjStm /N %d /First %d", group.size(), headerBytes.length),
                payload.toByteArray(), true, null, true
            ));
            for (int index = 0; index < group.size(); index++) {
                result.put(group.get(index), new PackedLocation(objectStream, index));
            }
        }
        return Map.copyOf(result);
    }

    private static boolean isStream(byte[] body) {
        outer:
        for (int offset = 0; offset <= body.length - STREAM_MARKER.length; offset++) {
            for (int index = 0; index < STREAM_MARKER.length; index++) {
                if (body[offset + index] != STREAM_MARKER[index]) {
                    continue outer;
                }
            }
            return true;
        }
        return false;
    }

    private byte[] stream(String dictionary, byte[] bytes, boolean compress) {
        return stream(dictionary, bytes, compress, null, true);
    }

    private byte[] stream(String dictionary, byte[] bytes, boolean compress, String explicitFilter) {
        return stream(dictionary, bytes, compress, explicitFilter, true);
    }

    private byte[] stream(String dictionary, byte[] bytes, boolean compress, String explicitFilter,
                          boolean applyEncryption) {
        var payload = compress ? compress(bytes) : bytes;
        if (applyEncryption && encryption != null) {
            payload = encryption.encrypt(payload);
        }
        var filter = compress ? (compression.brotli() ? "/BrotliDecode" : "/FlateDecode") : explicitFilter;
        var header = new StringBuilder("<< ").append(dictionary);
        if (filter != null) {
            header.append(" /Filter ").append(filter);
        }
        header.append(" /Length ").append(payload.length).append(" >>\nstream\n");
        return streamObject(header, ByteBuffer.wrap(payload));
    }

    /** One exactly sized object body, because image payloads are large. */
    private static byte[] streamObject(StringBuilder header, ByteBuffer payload) {
        var head = ascii(header.toString());
        return ByteBuffer.allocate(head.length + payload.remaining() + ENDSTREAM.length)
            .put(head).put(payload).put(ENDSTREAM).array();
    }

    private byte[] compress(byte[] bytes) {
        return compression.brotli() ? compression.brotliEncode(bytes) : deflate(bytes);
    }

    private byte[] deflate(byte[] bytes) {
        var output = new ByteArrayOutputStream(Math.max(64, bytes.length / 2));
        try (var deflater = new Deflater(compressionLevel);
             var compressed = new DeflaterOutputStream(output, deflater)) {
            compressed.write(bytes);
        } catch (IOException impossible) {
            throw new AssertionError(impossible);
        }
        return output.toByteArray();
    }

    private static void writeIndirect(OutputStream output, int number, byte[] body) throws IOException {
        output.write(ascii(number + " 0 obj\n"));
        output.write(body);
        output.write(ENDOBJ);
    }

    private static byte[] xref(long[] offsets, Map<Integer, PackedLocation> packed, int lastObject) {
        var buffer = ByteBuffer.allocate((lastObject + 1) * 13);
        buffer.put((byte) 0).putLong(0).putInt(0xffff);
        for (int object = 1; object <= lastObject; object++) {
            var location = packed.get(object);
            if (location == null) {
                buffer.put((byte) 1).putLong(offsets[object]).putInt(0);
            } else {
                buffer.put((byte) 2).putLong(location.objectStream()).putInt(location.index());
            }
        }
        return buffer.array();
    }

    private static String fileIdentifier(ObjectStore objects) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            var intBuffer = new byte[Integer.BYTES];
            updateInt(digest, intBuffer, objects.rootObject);
            for (int number = 1; number <= objects.size(); number++) {
                updateInt(digest, intBuffer, number);
                digest.update(objects.get(number));
            }
            return hex(digest.digest(), 16);
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static void updateInt(MessageDigest digest, byte[] buffer, int value) {
        buffer[0] = (byte) (value >>> 24);
        buffer[1] = (byte) (value >>> 16);
        buffer[2] = (byte) (value >>> 8);
        buffer[3] = (byte) value;
        digest.update(buffer);
    }

    private static Map<PdfFont, FontAggregate> collectFonts(List<PdfPage> pages) {
        // PdfFont uses identity equality, so a LinkedHashMap keeps first-use order deterministic.
        var result = new LinkedHashMap<PdfFont, FontAggregate>();
        pages.forEach(page -> page.fontUsage().forEach((font, usage) -> {
            var aggregate = result.computeIfAbsent(font, ignored -> new FontAggregate());
            usage.unicodeByGlyph().forEach(aggregate.unicodeByGlyph::putIfAbsent);
        }));
        return result;
    }

    private static String widths(Map<Integer, Integer> values) {
        var entries = values.entrySet().stream().sorted(Map.Entry.comparingByKey()).toList();
        var result = new StringBuilder("[");
        var index = 0;
        while (index < entries.size()) {
            var startCid = entries.get(index).getKey();
            var width = entries.get(index).getValue();
            var sameWidthEnd = index + 1;
            while (sameWidthEnd < entries.size()
                && entries.get(sameWidthEnd).getKey() == entries.get(sameWidthEnd - 1).getKey() + 1
                && entries.get(sameWidthEnd).getValue().equals(width)) {
                sameWidthEnd++;
            }
            if (sameWidthEnd - index >= 3) {
                result.append(startCid).append(' ').append(entries.get(sameWidthEnd - 1).getKey())
                    .append(' ').append(width).append(' ');
                index = sameWidthEnd;
                continue;
            }
            var runEnd = index + 1;
            while (runEnd < entries.size()
                && entries.get(runEnd).getKey() == entries.get(runEnd - 1).getKey() + 1) {
                var nextSameWidth = 1;
                while (runEnd + nextSameWidth < entries.size()
                    && entries.get(runEnd + nextSameWidth).getKey()
                    == entries.get(runEnd + nextSameWidth - 1).getKey() + 1
                    && entries.get(runEnd + nextSameWidth).getValue()
                    .equals(entries.get(runEnd).getValue())) {
                    nextSameWidth++;
                }
                if (nextSameWidth >= 3) {
                    break;
                }
                runEnd++;
            }
            result.append(startCid).append(" [");
            for (int item = index; item < runEnd; item++) {
                result.append(entries.get(item).getValue()).append(' ');
            }
            result.append("] ");
            index = runEnd;
        }
        return result.append(']').toString();
    }

    private static String pdfFontName(PdfFont font) {
        var raw = font.postScriptName();
        if (raw == null || raw.isBlank()) {
            return font.bold() ? "SkaldSans-Bold" : "SkaldSans-Regular";
        }
        var result = new StringBuilder(raw.length());
        for (int index = 0; index < raw.length(); index++) {
            var character = raw.charAt(index);
            if (character > 32 && character < 127 && "()<>[]{}/%#".indexOf(character) < 0) {
                result.append(character);
            } else {
                result.append('-');
            }
        }
        return result.isEmpty() ? "Embedded" : result.toString();
    }

    private static String subsetTag(PdfFont font, Set<Integer> glyphs) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            digest.update(font.postScriptName().getBytes(StandardCharsets.UTF_8));
            var intBuffer = new byte[Integer.BYTES];
            glyphs.stream().sorted().forEach(glyph -> updateInt(digest, intBuffer, glyph));
            var hash = digest.digest();
            var result = new StringBuilder(6);
            for (int index = 0; index < 6; index++) {
                result.append((char) ('A' + (hash[index] & 0xff) % 26));
            }
            return result.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static byte[] toUnicode(Map<Integer, Integer> mappings) {
        var entries = mappings.entrySet().stream().sorted(Map.Entry.comparingByKey()).toList();
        var cmap = new StringBuilder("/CIDInit /ProcSet findresource begin\n12 dict begin\nbegincmap\n")
            .append("/CIDSystemInfo << /Registry (Adobe) /Ordering (UCS) /Supplement 0 >> def\n")
            .append("/CMapName /SkaldUnicode def\n/CMapType 2 def\n")
            .append("1 begincodespacerange\n<0000> <FFFF>\nendcodespacerange\n");
        for (int offset = 0; offset < entries.size(); offset += 100) {
            var count = Math.min(100, entries.size() - offset);
            cmap.append(count).append(" beginbfchar\n");
            for (int index = offset; index < offset + count; index++) {
                var entry = entries.get(index);
                cmap.append('<');
                PdfNumbers.appendHex4(cmap, entry.getKey());
                cmap.append("> <");
                appendUtf16Hex(cmap, entry.getValue());
                cmap.append(">\n");
            }
            cmap.append("endbfchar\n");
        }
        return ascii(cmap.append("endcmap\nCMapName currentdict /CMap defineresource pop\nend\nend\n").toString());
    }

    private static void appendUtf16Hex(StringBuilder result, int codePoint) {
        if (Character.isBmpCodePoint(codePoint)) {
            PdfNumbers.appendHex4(result, codePoint);
        } else {
            PdfNumbers.appendHex4(result, Character.highSurrogate(codePoint));
            PdfNumbers.appendHex4(result, Character.lowSurrogate(codePoint));
        }
    }

    private static String xmp(PdfDocumentInfo information, String language) {
        var title = xml(information.getTitle());
        var author = xml(information.getAuthor());
        var subject = information.getSubject().isEmpty() ? "" : """
                  <dc:description><rdf:Alt><rdf:li xml:lang="x-default">%s</rdf:li></rdf:Alt></dc:description>
            """.formatted(xml(information.getSubject()));
        var keywords = information.getKeywords().isEmpty() ? "" : """
                  <pdf:Keywords>%s</pdf:Keywords>
            """.formatted(xml(information.getKeywords()));
        var languageTag = language.isEmpty() ? "" : """
                  <dc:language><rdf:Bag><rdf:li>%s</rdf:li></rdf:Bag></dc:language>
            """.formatted(xml(language));
        var created = xmpDate("xmp:CreateDate", information.getCreationDate());
        var modified = xmpDate("xmp:ModifyDate", information.getModificationDate() != null
            ? information.getModificationDate() : information.getCreationDate());
        return """
            <?xpacket begin="\uFEFF" id="W5M0MpCehiHzreSzNTczkc9d"?>
            <x:xmpmeta xmlns:x="adobe:ns:meta/">
              <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
                <rdf:Description rdf:about=""
                    xmlns:dc="http://purl.org/dc/elements/1.1/"
                    xmlns:pdf="http://ns.adobe.com/pdf/1.3/"
                    xmlns:xmp="http://ns.adobe.com/xap/1.0/">
                  <dc:format>application/pdf</dc:format>
                  <dc:title><rdf:Alt><rdf:li xml:lang="x-default">%s</rdf:li></rdf:Alt></dc:title>
                  <dc:creator><rdf:Seq><rdf:li>%s</rdf:li></rdf:Seq></dc:creator>
                  <pdf:Producer>Skald PDF</pdf:Producer>
                  <xmp:CreatorTool>Skald PDF</xmp:CreatorTool>
            %s%s%s%s%s                </rdf:Description>
              </rdf:RDF>
            </x:xmpmeta>
            <?xpacket end="w"?>
            """.formatted(title, author, subject, keywords, languageTag, created, modified);
    }

    private static String xmpDate(String tag, @Nullable Instant instant) {
        if (instant == null) {
            return "";
        }
        return "                  <" + tag + ">"
            + xml(instant.truncatedTo(java.time.temporal.ChronoUnit.SECONDS).toString())
            + "</" + tag + ">\n";
    }

    private static String xml(String value) {
        var result = new StringBuilder(value.length());
        for (int index = 0; index < value.length();) {
            var codePoint = value.codePointAt(index);
            index += Character.charCount(codePoint);
            if ((codePoint < 0x20 && codePoint != '\t' && codePoint != '\n' && codePoint != '\r')
                || codePoint == 0xFFFE || codePoint == 0xFFFF
                || (codePoint >= 0xD800 && codePoint <= 0xDFFF)) {
                continue;
            }
            switch (codePoint) {
                case '&' -> result.append("&amp;");
                case '<' -> result.append("&lt;");
                case '>' -> result.append("&gt;");
                case '"' -> result.append("&quot;");
                case '\'' -> result.append("&apos;");
                default -> result.appendCodePoint(codePoint);
            }
        }
        return result.toString();
    }

    private static String references(List<Integer> values) {
        var result = new StringBuilder();
        values.forEach(value -> result.append(value).append(" 0 R "));
        return result.toString();
    }

    private static String rectangle(float x, float y, float width, float height) {
        return format("[%s %s %s %s]", number(x), number(y), number(x + width), number(y + height));
    }

    static String number(float value) {
        return PdfNumbers.format(value);
    }

    private String literalString(String value) {
        if (encryption != null) {
            return "<" + hex(encryption.encrypt(value.getBytes(StandardCharsets.ISO_8859_1))) + ">";
        }
        var result = new StringBuilder("(");
        for (int index = 0; index < value.length(); index++) {
            var character = value.charAt(index);
            if (character == '(' || character == ')' || character == '\\') {
                result.append('\\');
            }
            result.append(character);
        }
        return result.append(')').toString();
    }

    private String textString(String value) {
        if (encryption != null) {
            var utf16 = ("\uFEFF" + value).getBytes(StandardCharsets.UTF_16BE);
            return "<" + hex(encryption.encrypt(utf16)) + ">";
        }
        var result = new StringBuilder(value.length() * 4 + 6).append("<FEFF");
        for (int index = 0; index < value.length(); index++) {
            PdfNumbers.appendHex4(result, value.charAt(index));
        }
        return result.append('>').toString();
    }

    private static String hex(byte[] bytes) {
        return hex(bytes, bytes.length);
    }

    private static String hex(byte[] bytes, int length) {
        var result = new StringBuilder(length * 2);
        for (int index = 0; index < length; index++) {
            var value = bytes[index] & 0xff;
            result.append(HEX[value >>> 4]).append(HEX[value & 0xf]);
        }
        return result.toString();
    }

    private static byte[] ascii(String value) {
        return value.getBytes(StandardCharsets.US_ASCII);
    }

    private static String format(String template, Object... arguments) {
        return String.format(Locale.ROOT, template, arguments);
    }

    static String name(String value) {
        var needsEscape = false;
        for (int index = 0; index < value.length(); index++) {
            var ch = value.charAt(index);
            if (!isUnescapedNameChar(ch)) {
                needsEscape = true;
                break;
            }
        }
        if (!needsEscape) {
            return value;
        }
        var bytes = value.getBytes(StandardCharsets.ISO_8859_1);
        var result = new StringBuilder(bytes.length + 4);
        for (var item : bytes) {
            var unsigned = item & 0xff;
            if (isUnescapedNameChar(unsigned)) {
                result.append((char) unsigned);
            } else {
                result.append('#').append(HEX[unsigned >>> 4]).append(HEX[unsigned & 0xf]);
            }
        }
        return result.toString();
    }

    private static boolean isUnescapedNameChar(int value) {
        return value >= 33 && value <= 126 && switch (value) {
            case '(', ')', '<', '>', '[', ']', '{', '}', '/', '%', '#' -> false;
            default -> true;
        };
    }

    private static final class FontAggregate {
        // Every used glyph is a key, so the key set doubles as the glyph set.
        private final Map<Integer, Integer> unicodeByGlyph = new LinkedHashMap<>();

        Set<Integer> glyphs() {
            return unicodeByGlyph.keySet();
        }
    }

    private record PackedLocation(int objectStream, int index) {
    }

    private static final class ImportContext {
        private final NativePdfParser source;
        private final ObjectStore target;
        private final Revision6Encryption encryption;
        private final Map<CosReference, Integer> objects = new LinkedHashMap<>();
        private final ArrayDeque<CosReference> deferred = new ArrayDeque<>();
        private int nesting;
        private boolean wroteEncryptedString;

        ImportContext(NativePdfParser source, ObjectStore target, Revision6Encryption encryption) {
            this.source = source;
            this.target = target;
            this.encryption = encryption;
        }

        void resetEncryptedString() {
            wroteEncryptedString = false;
        }

        boolean consumeEncryptedString() {
            var value = wroteEncryptedString;
            wroteEncryptedString = false;
            return value;
        }

        void map(CosReference sourceReference, int targetObject) {
            var previous = objects.putIfAbsent(sourceReference, targetObject);
            if (previous != null && previous != targetObject) {
                throw new IllegalStateException("Imported object was mapped twice");
            }
        }

        CosValue resolve(CosValue value) {
            return source.resolve(value);
        }

        CosDictionary dictionary(CosValue value, String description) {
            var resolved = source.resolve(value);
            if (resolved instanceof CosDictionary dictionary) {
                return dictionary;
            }
            throw new IllegalArgumentException(description + " is not a dictionary");
        }

        String sanitizedAnnotation(CosValue value) {
            var resolved = source.resolve(value);
            if (!(resolved instanceof CosDictionary dictionary)) {
                return null;
            }
            var cleaned = new LinkedHashMap<String, CosValue>();
            dictionary.values().forEach((key, item) -> {
                if (UNSAFE_ANNOTATION_KEYS.contains(key)) {
                    return;
                }
                if ("A".equals(key) && isUnsafeAction(source.resolve(item))) {
                    return;
                }
                cleaned.put(key, item);
            });
            return direct(new CosDictionary(cleaned));
        }

        private static boolean isUnsafeAction(CosValue value) {
            if (!(value instanceof CosDictionary dictionary) || !(dictionary.get("S") instanceof CosName name)) {
                return true;
            }
            return !SAFE_ACTION_TYPES.contains(name.value());
        }

        String direct(CosValue value) {
            return switch (value) {
                case CosNull ignored -> "null";
                case CosBoolean bool -> Boolean.toString(bool.value());
                case CosNumber number -> number.lexicalValue();
                case CosName pdfName -> "/" + name(pdfName.value());
                case CosString string -> {
                    var bytes = encryption == null ? string.bytes() : encryption.encrypt(string.bytes());
                    if (encryption != null) {
                        wroteEncryptedString = true;
                    }
                    yield "<" + hex(bytes) + ">";
                }
                case CosArray array -> {
                    var result = new StringBuilder("[");
                    nesting++;
                    array.values().forEach(item -> result.append(direct(item)).append(' '));
                    nesting--;
                    yield result.append(']').toString();
                }
                case CosDictionary dictionary -> directDictionary(dictionary);
                case CosStream ignored -> throw new IllegalArgumentException("A PDF stream cannot be a direct value");
                case CosReference reference -> importReference(reference) + " 0 R";
            };
        }

        private String directDictionary(CosDictionary dictionary) {
            var result = new StringBuilder("<<");
            nesting++;
            dictionary.values().entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(entry ->
                result.append(" /").append(name(entry.getKey())).append(' ')
                    .append(direct(entry.getValue())));
            nesting--;
            return result.append(" >>").toString();
        }

        private int importReference(CosReference reference) {
            var existing = objects.get(reference);
            if (existing != null) {
                return existing;
            }
            var object = target.reserve();
            objects.put(reference, object);
            if (nesting >= MAXIMUM_IMPORT_NESTING) {
                deferred.add(reference);
            } else {
                write(reference, object);
            }
            return object;
        }

        private void write(CosReference reference, int object) {
            nesting++;
            var previousEncryptedString = wroteEncryptedString;
            wroteEncryptedString = false;
            var value = source.resolve(reference);
            target.set(object, value instanceof CosStream stream ? rawStream(stream) : ascii(direct(value)));
            if (wroteEncryptedString && !(value instanceof CosStream)) {
                target.markUnpacked(object);
            }
            wroteEncryptedString = previousEncryptedString;
            nesting--;
        }

        /** Writes the references that were nested too deeply to write in place. */
        void finish() {
            while (!deferred.isEmpty()) {
                var reference = deferred.removeFirst();
                write(reference, objects.get(reference));
            }
        }

        private byte[] rawStream(CosStream stream) {
            var payload = encryption == null ? stream.encodedBuffer()
                : ByteBuffer.wrap(encryption.encrypt(stream.encodedBytes()));
            var dictionary = new StringBuilder("<<");
            stream.dictionary().values().entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(entry -> {
                if (!entry.getKey().equals("Length")) {
                    dictionary.append(" /").append(name(entry.getKey())).append(' ')
                        .append(direct(entry.getValue()));
                }
            });
            dictionary.append(" /Length ").append(payload.remaining()).append(" >>\nstream\n");
            return streamObject(dictionary, payload);
        }
    }

    private static final class ObjectStore {
        private final List<byte[]> objects = new ArrayList<>();
        private final Set<Integer> unpacked = new LinkedHashSet<>();
        private int rootObject;
        private int encryptObject;
        private @Nullable String trailerEntries;

        int reserve() {
            objects.add(null);
            return objects.size();
        }

        int reserveUnpacked() {
            var number = reserve();
            unpacked.add(number);
            return number;
        }

        void markUnpacked(int number) {
            unpacked.add(number);
        }

        boolean mayPack(int number) {
            return !unpacked.contains(number);
        }

        int add(byte[] body) {
            var number = reserve();
            set(number, body);
            return number;
        }

        int addUnpacked(byte[] body) {
            var number = reserveUnpacked();
            set(number, body);
            return number;
        }

        void set(int number, byte[] body) {
            Objects.requireNonNull(body, "body");
            if (number < 1 || number > objects.size()) {
                throw new IndexOutOfBoundsException("Invalid PDF object number: " + number);
            }
            objects.set(number - 1, body);
        }

        byte[] get(int number) {
            var body = objects.get(number - 1);
            if (body == null) {
                throw new IllegalStateException("PDF object was reserved but never written: " + number);
            }
            return body;
        }

        int size() {
            return objects.size();
        }
    }

    private static final class CanonicalImportContext {
        private final NativePdfParser source;
        private final ObjectStore target;
        private final IdentityHashMap<CosValue.CosStream, CosValue.CosStream> replacements;
        private final Map<CosValue.CosReference, Integer> objects = new LinkedHashMap<>();
        private final Map<ByteBuffer, DuplicateStream> duplicateImages = new LinkedHashMap<>();
        private final Map<ByteBuffer, DuplicateStream> duplicateFontPrograms = new LinkedHashMap<>();
        private final Set<CosValue.CosReference> fontProgramReferences;
        private final Set<CosValue.CosStream> trueTypePrograms =
            java.util.Collections.newSetFromMap(new IdentityHashMap<>());
        private final boolean removeTrueTypeHinting;
        private final Map<CosValue.CosStream, java.util.BitSet> usedGlyphs;
        private final Map<CosValue.CosStream, java.util.BitSet> usedCids;
        private final Set<CosValue.CosStream> selectedByGlyphId;
        private final Map<CosValue.CosReference, CosValue.CosReference> referenceAliases = new LinkedHashMap<>();
        private final boolean compressStreamsLosslessly;
        private final boolean deduplicateImagesLosslessly;
        private final boolean deduplicateFontProgramsLosslessly;
        private final int compressionLevel;
        private final Compression compression;
        private final CosDictionary catalog;
        private final ArrayDeque<CosReference> deferred = new ArrayDeque<>();
        private int nesting;

        CanonicalImportContext(NativePdfParser source, ObjectStore target,
                               IdentityHashMap<CosValue.CosStream, CosValue.CosStream> replacements,
                               boolean compressStreamsLosslessly, boolean deduplicateImagesLosslessly,
                               boolean deduplicateFontProgramsLosslessly,
                               boolean removeTrueTypeHinting,
                               boolean removeUnusedGlyphs,
                               Compression compression, CosDictionary catalog) {
            this.source = source;
            this.target = target;
            this.replacements = replacements;
            this.compressStreamsLosslessly = compressStreamsLosslessly;
            this.deduplicateImagesLosslessly = deduplicateImagesLosslessly;
            this.deduplicateFontProgramsLosslessly = deduplicateFontProgramsLosslessly;
            fontProgramReferences = deduplicateFontProgramsLosslessly
                ? source.fontProgramReferences() : Set.of();
            this.removeTrueTypeHinting = removeTrueTypeHinting;
            var fontUsage = removeUnusedGlyphs ? source.fontUsage() : FontGlyphUsage.Usage.NONE;
            usedGlyphs = fontUsage.glyphsByProgram();
            usedCids = fontUsage.cidsByMap();
            selectedByGlyphId = fontUsage.selectedByGlyphId();
            if (removeTrueTypeHinting || removeUnusedGlyphs) {
                for (var reference : source.trueTypeFontProgramReferences()) {
                    if (source.resolve(reference) instanceof CosValue.CosStream program) {
                        trueTypePrograms.add(program);
                    }
                }
            }
            this.compression = compression;
            this.compressionLevel = compression.deflateLevel();
            this.catalog = catalog;
        }

        int importReference(CosValue.CosReference reference) {
            var existing = objects.get(reference);
            if (existing != null) {
                return existing;
            }
            var value = value(reference);
            if (deduplicateImagesLosslessly && value instanceof CosValue.CosStream stream
                && source.safeToDeduplicateImage(stream)) {
                var body = rawStream(replacement(stream));
                var key = ByteBuffer.wrap(body).asReadOnlyBuffer();
                var duplicate = duplicateImages.get(key);
                if (duplicate != null) {
                    objects.put(reference, duplicate.object());
                    referenceAliases.put(reference, duplicate.reference());
                    return duplicate.object();
                }
                var object = target.reserve();
                objects.put(reference, object);
                target.set(object, body);
                duplicateImages.put(key, new DuplicateStream(object, reference));
                return object;
            }
            if (deduplicateFontProgramsLosslessly && fontProgramReferences.contains(reference)
                && value instanceof CosValue.CosStream stream
                && source.safeToDeduplicateFontProgram(stream)) {
                var body = rawStream(replacement(stream));
                var key = ByteBuffer.wrap(body).asReadOnlyBuffer();
                var duplicate = duplicateFontPrograms.get(key);
                if (duplicate != null) {
                    objects.put(reference, duplicate.object());
                    referenceAliases.put(reference, duplicate.reference());
                    return duplicate.object();
                }
                var object = target.reserve();
                objects.put(reference, object);
                target.set(object, body);
                duplicateFontPrograms.put(key, new DuplicateStream(object, reference));
                return object;
            }
            var object = target.reserve();
            objects.put(reference, object);
            if (nesting >= MAXIMUM_IMPORT_NESTING) {
                deferred.add(reference);
            } else {
                write(value, object);
            }
            return object;
        }

        private CosValue value(CosReference reference) {
            return reference.equals(source.catalogReference()) ? catalog : source.resolve(reference);
        }

        private void write(CosValue value, int object) {
            nesting++;
            target.set(object, value instanceof CosStream stream
                ? rawStream(replacement(stream)) : ascii(direct(value)));
            nesting--;
        }

        /** Writes the references that were nested too deeply to write in place. */
        void finish() {
            while (!deferred.isEmpty()) {
                var reference = deferred.removeFirst();
                write(value(reference), objects.get(reference));
            }
        }

        Map<CosValue.CosReference, CosValue.CosReference> referenceAliases() {
            return Map.copyOf(referenceAliases);
        }

        private CosValue.CosStream replacement(CosValue.CosStream stream) {
            var replacement = replacements.get(stream);
            if (replacement == null && trueTypePrograms.contains(stream)) {
                var stripped = source.optimizedTrueTypeProgram(stream, removeTrueTypeHinting,
                    usedGlyphs.get(stream), selectedByGlyphId.contains(stream), compressionLevel);
                if (stripped != stream) {
                    replacements.put(stream, stripped);
                    replacement = stripped;
                }
            }
            if (replacement == null && usedCids.containsKey(stream)) {
                var pruned = source.prunedCidToGidMap(stream, usedCids.get(stream), compressionLevel);
                if (pruned != stream) {
                    replacements.put(stream, pruned);
                    replacement = pruned;
                }
            }
            if (replacement == null && compressStreamsLosslessly) {
                replacement = source.compressStreamLosslessly(stream, compression);
                if (replacement != stream) {
                    replacements.put(stream, replacement);
                }
            }
            return replacement == null ? stream : replacement;
        }

        String direct(CosValue value) {
            return switch (value) {
                case CosValue.CosNull ignored -> "null";
                case CosValue.CosBoolean bool -> Boolean.toString(bool.value());
                case CosValue.CosNumber number -> number.lexicalValue();
                case CosValue.CosName pdfName -> "/" + name(pdfName.value());
                case CosValue.CosString string -> "<" + hex(string.bytes()) + ">";
                case CosValue.CosArray array -> {
                    var result = new StringBuilder("[");
                    nesting++;
                    array.values().forEach(item -> result.append(direct(item)).append(' '));
                    nesting--;
                    yield result.append(']').toString();
                }
                case CosValue.CosDictionary dictionary -> directDictionary(dictionary);
                case CosValue.CosStream ignored -> throw new IllegalArgumentException("A PDF stream cannot be direct");
                case CosValue.CosReference reference -> importReference(reference) + " 0 R";
            };
        }

        private String directDictionary(CosValue.CosDictionary dictionary) {
            var result = new StringBuilder("<<");
            nesting++;
            dictionary.values().entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(entry ->
                result.append(" /").append(name(entry.getKey())).append(' ')
                    .append(direct(entry.getValue())));
            nesting--;
            return result.append(" >>").toString();
        }

        private byte[] rawStream(CosValue.CosStream stream) {
            var dictionary = new StringBuilder("<<");
            stream.dictionary().values().entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(entry -> {
                if (!entry.getKey().equals("Length")) {
                    dictionary.append(" /").append(name(entry.getKey())).append(' ')
                        .append(direct(entry.getValue()));
                }
            });
            dictionary.append(" /Length ").append(stream.encodedLength()).append(" >>\nstream\n");
            return streamObject(dictionary, stream.encodedBuffer());
        }

        private record DuplicateStream(int object, CosValue.CosReference reference) {
        }
    }

    private static final Set<String> STRUCTURAL_TRAILER_KEYS = Set.of(
        "Type", "Size", "Root", "Encrypt", "Prev", "XRefStm", "W", "Index", "Length", "Filter", "DecodeParms"
    );
    private static final Set<String> IMAGE_ENCODING_KEYS = Set.of(
        "Length", "Type", "Subtype", "Width", "Height", "ColorSpace", "BitsPerComponent",
        "Filter", "DecodeParms", "ImageMask", "Mask", "SMask", "SMaskInData", "Matte"
    );

    private static final class CountingOutputStream extends OutputStream {
        private final OutputStream target;
        private long count;

        CountingOutputStream(OutputStream target) {
            this.target = target;
        }

        long count() {
            return count;
        }

        @Override
        public void write(int value) throws IOException {
            target.write(value);
            count++;
        }

        @Override
        public void write(byte[] bytes, int offset, int length) throws IOException {
            target.write(bytes, offset, length);
            count += length;
        }

        @Override
        public void flush() throws IOException {
            target.flush();
        }
    }
}
