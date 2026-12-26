# PDF optimization safety model

Skald optimizes the final PDF object graph rather than printing or rasterizing
the document into a new PDF. This preserves pages, content operators, fonts,
forms, annotations, outlines, structure trees, optional content, JavaScript,
embedded files, metadata, and unknown extension dictionaries.

The implementation follows ISO 32000 semantics. The current PDF 2.0 standard
is indexed by the [PDF Association specification archive][pdf-spec]. The
lossless stream strategy also tracks the independently implemented
[qpdf file-size guidance][qpdf-size].

## Accepted transformations

| Transformation | Proof and gate |
| --- | --- |
| Remove unreachable indirect objects | Only objects unreachable from the final trailer are omitted. Undefined indirect references become `null`, as required by ISO 32000-1 section 7.3.9. |
| Generate object and cross-reference streams | Every reachable value is imported and a graph digest independent of object numbers and dictionary order must match. |
| Raw, ASCIIHex, or ASCII85 stream to Flate | The old filter is decoded within bounded memory, the new stream is inflated again, and decoded bytes must be identical. |
| Recompress an existing Flate stream | Decoded bytes must be identical and are verified by inflating the candidate. Every stream not already at the maximum level, images included, is tried at the writer's level and kept only when it is at least 64 bytes smaller; logos and rendered graphics often shrink a third against producers' default level, which a sample of the stream's start does not predict. |
| Prune `/CIDToGIDMap` | Only map streams whose every user is a qualifying composite font from the unused-glyph analysis below, unfiltered or plain Flate without parameters. Entries of CIDs no page draws become glyph 0; the map keeps its length, because readers treat CIDs past the end differently (MuPDF uses them as glyph IDs). Every drawn CID keeps its glyph. |
| Recompress a JPEG image with JPEGli | Only 8-bit DeviceGray, DeviceRGB, or three-component ICCBased image XObjects with supported filters qualify. An optional, semantically simple DeviceGray soft mask is retained byte-exact and forces the colour plane to keep its original dimensions, except when the image is downsampled by placed resolution (below) and the mask belongs to that image alone; then the mask is area-averaged to the new size and stored as 8-bit Flate DeviceGray. ASCII85, ASCIIHex, and Flate wrappers around DCT streams are decoded in bounded memory. ICCBased replacements retain the original profile object and color-space dictionary. The replacement must clear both per-image and whole-document savings gates. |
| Convert a lossless raster to JPEGli | The same image restrictions apply, plus pixel, source-size, quality, and resize limits. Explicit identity `/Decode` arrays are retained; any inversion or remapping remains excluded. |
| Share exact image XObjects | Semantically simple image streams share one object only when their complete canonical stream bodies are byte-identical. The semantic digest receives an explicit source-reference alias map. Similar pixels or payload-only matches never qualify. |
| Share exact font programs | Only indirect `FontFile`, `FontFile2`, and `FontFile3` streams under a `FontDescriptor` qualify. Their complete canonical stream dictionaries and encoded bytes must be identical and contain no indirect values. Descriptors, font dictionaries, encodings, CMaps, glyph data, and content operators remain unchanged. |
| Remove TrueType hinting | Only indirect `FontFile2` streams that are unfiltered or plain Flate qualify, with `true`/`0x00010000` sfnt headers and well-formed `head`, `maxp`, `loca` and `glyf` tables. Hinting and layout tables PDF rendering never reads (`fpgm`, `prep`, `cvt `, `hdmx`, `VDMX`, `LTSH`, `gasp`, `GSUB`, `GPOS`, `GDEF`, `JSTF`, `BASE`, `kern`, `morx`, `feat`, `DSIG`) are dropped and each glyph loses its instructions; glyph IDs, outlines, metrics, `cmap`, `post`, `name` and `OS/2` stay byte for byte. Anything else keeps the original program. The rewritten stream gets a new `/Length1` and is covered by the semantic digest like any approved replacement. |
| Remove unused glyph data | Only `FontFile2` programs whose every font dictionary in the document is a `Type0` font with `Identity-H` or `Identity-V` encoding and a single `CIDFontType2` descendant (`/CIDToGIDMap` `/Identity`, absent, or a stream) qualify, and only when page content selects each of those fonts. `Tf`, `Tj`, `TJ`, `'` and `"` are followed through `q`/`Q` on every imported page and the Forms it paints; codes are CIDs and map to glyph IDs through `/CIDToGIDMap`. Fonts reachable from AcroForm resources and fields, annotation appearances, patterns, soft-mask groups, Type3 glyphs or graphics states that set a font, and pages whose content does not parse cleanly, are left unchanged. Glyphs outside the drawn set, glyph 0 and composite components lose their outline and metrics; glyph IDs, `maxp`, `cmap`, `post` and every drawn glyph stay byte for byte. |
| Remove character tables | Only `FontFile2` programs whose every font dictionary in the document is a qualifying composite font as above, with a `/ToUnicode` map, and is not reachable from AcroForm resources and fields, annotation appearances or the other contexts above. `cmap`, `name` and `OS/2` are dropped: ISO 32000-2, 9.9 needs only `glyf`, `head`, `hhea`, `hmtx`, `loca` and `maxp` when glyphs are selected through CIDs. `post` stays, because Apple's renderer smooths glyph edges differently without it. Outlines, metrics and glyph IDs stay byte for byte, and text extraction keeps using `/ToUnicode`. |

Images reached through nested Form XObjects and shared image objects are
handled once. An APP15 policy marker makes JPEG processing exactly idempotent.
Lossless stream output is deterministic as well, so the complete second
optimization must equal the first byte for byte.

## Documents preserved byte for byte

Skald does not rewrite these document classes:

| Constraint | Why |
| --- | --- |
| Digital signature | A canonical rewrite changes signed byte ranges and invalidates the signature. |
| Incremental history | Old revisions may be required for audit, recovery, signatures, or forensic analysis. |
| Linearization | Object order, offsets, and hint tables implement progressive loading and must be rebuilt as a unit. |
| Declared PDF/A, PDF/X, PDF/UA, PDF/E, or PDF/VT conformance, only with `preserveConformanceProfiles(true)` | A valid-looking rewrite is insufficient; profile-specific validation is required. [veraPDF][verapdf] supplies formal PDF/A and PDF/UA rules. |
| Encryption without credentials and policy | Decryption and permissions are outside attachment optimization. |
| Malformed Flate stream | Truncated streams and streams with trailing encoded data may render in tolerant readers but fail independent validators. Skald leaves the complete source byte-for-byte unchanged. |

By default a declared profile does not block optimization. In a sample of 250
received business PDFs, 28 declared PDF/A, 23 of those already failed veraPDF, and
the largest group embedded uncompressed TrueType programs; the rewrite cut them by
about 65%. The output keeps the claim but is not validated against the profile.

This is deliberately stricter than sending a PDF through Ghostscript
`pdfwrite`. [Ghostscript documents][ghostscript] that this creates a new page description and
may omit non-marking information such as comments, hyperlinks, bookmarks, or
other structures. That behavior is useful for controlled conversion, but not
for a zero-surprise attachment optimizer.

## Currently excluded image and document techniques

* Three-component ICCBased images can be recompressed while retaining their
  original profile, alternate space, and component interpretation. Profiles
  with one, two, or four components remain unchanged because the JPEGli path
  cannot preserve those sample planes and component counts.
* Images with hard masks, preblended `/Matte` soft masks, nested masks,
  non-DeviceGray soft masks, non-identity decode arrays, alternates, OPI, or
  image metadata are not replaced. A simple DeviceGray soft-mask stream is
  preserved exactly while only its colour plane is recompressed without
  resizing, unless placed-resolution downsampling resizes both. Excluded streams may still receive exact lossless compression.
* CCITT, JBIG2, and JPX images remain in their specialized encodings. Lossy
  JBIG2 symbol substitution is especially unsuitable for invoices and receipts.
* Full font subsetting, beyond the unused-glyph removal above, and merging
  non-identical font subsets require complete
  glyph-use analysis across content, forms, patterns, appearances, and Type 3
  fonts. Incorrect analysis can silently change text. The final 9,770-document
  audit found 80,996,581 encoded bytes in 3,951 full-name embedded programs
  across 1,196 PDFs. A deliberately narrow prototype accepted only static
  TrueType outlines selected through `Identity-H` with an identity
  `CIDToGIDMap`; it rejected dynamic content, unsupported tables, malformed
  programs, and the [OpenType `fsType`][opentype-os2]
  restricted/no-subsetting flags. With the
  production savings gates, it changed 19 PDFs and saved 786,193 bytes. qpdf,
  MuPDF, Poppler, text extraction, and all 33 affected pages at 144 DPI agreed,
  pixel for pixel. That was only 0.07% of the corpus, so the prototype was
  dropped; the table above describes the narrower removal that ships.
  The other large programs are less local: [simple WinAnsi TrueType
  selection][pdf-reference] follows glyph-name, Adobe Glyph List, cmap,
  post-table, and viewer heuristic rules; CFF and Type 1 need a mature
  subsetter. [HarfBuzz][harfbuzz-subset] supports retained glyph IDs and
  glyf/CFF/CFF2, but would add another native module. Exact duplicate program
  streams remain shared without interpreting glyphs.
* Generic indirect-object deduplication is not assumed safe merely because two
  objects serialize identically; object identity can participate in forms,
  structure, annotations, and extension semantics. Deduplication is limited to
  the simple image XObjects and font program streams described above.
* Placed-resolution downsampling follows `q`, `Q`, `cm` and `Do` through page
  content and nested Forms (with their `/Matrix` and `/UserUnit`) and keeps the
  largest placement of every image. Images painted above 450 ppi are resized to
  300 ppi of that placement, which is print resolution. An image keeps its size
  when any use cannot be followed: content that does not parse cleanly,
  unbalanced `Q`, a missing XObject, deep or cyclic Forms, or reachability from
  annotation appearances, patterns, soft-mask groups or Type3 glyphs; an image
  that page content never paints also keeps its size. On 600 random production
  attachments this changed 97 PDFs and saved 7.2% of their bytes (the 1.16.5
  policy alone: 0.7%), with identical text and at most 0.009 RMSE at 150 DPI.
* Zopfli is not a request-time default. qpdf describes it as roughly 100 times
  slower than zlib for about 5% improvement over the best ordinary Deflate.

## Comparison with established optimizers

[Adobe Acrobat][adobe-optimizer] exposes image downsampling and recompression,
font removal/subsetting, transparency flattening, object and user-data removal,
content cleanup, and linearization. [iText pdfOptimizer][itext-optimizer]
combines stream compression, duplicate-font removal, font subsetting and
merging, image scaling/recompression, colour conversion, and rollback when a
replacement grows. [Apryse][apryse-optimizer] similarly removes duplicate
fonts, images, ICC profiles, and other streams, downsamples images, supports
JBIG2/JPEG 2000, and removes unused objects. [Nutrient][nutrient-optimizer]
offers unused-content removal, font and image analysis, and linearization.

Skald now covers the high-value subset that has a compact local proof: object
streams, exact stream recompression, bounded image resizing/recompression,
exact simple-image sharing, exact font-program sharing, whole-file rollback,
idempotence, and graph equivalence. The production audit found only 3,471 bytes
of duplicate ICC profile payloads in the effective 250-largest outputs, so a
separate ICC interning feature is not justified yet.

The remaining commercial techniques are not interchangeable with safe
attachment optimization. Removing metadata, forms, actions, tags, attachments,
or layers changes document semantics. Transparency flattening and colour-space
conversion can change rendering. JBIG2 symbol substitution is inappropriate
for financial text. Removing TrueType hinting is retained because it needs no
content interpretation: on 400 random production attachments it changed 237
PDFs and saved 21.4% of their bytes, with identical text, identical glyph
outlines, metrics and cmaps in all 649 rewritten programs (fontTools), and at
most 0.0005 RMSE at 150 DPI in both Poppler and MuPDF. Removing unused glyph
data is retained for the same reason: on 500 random already-optimized production
attachments it changed 79 PDFs and saved 16% of their bytes (4.3% of the
sample), with identical text, renders identical to the pixel in Poppler and
MuPDF, and all 7,464 drawn glyphs in 221 rewritten programs identical in outline
and metrics (fontTools). Trimming trailing glyph IDs is not done.
Removing character tables together with the lower whole-file savings gate is
retained as well: on 5,012 random already-optimized production attachments it
changed 1,620 PDFs and saved 9.7% of their bytes (2.2% of the sample), with
identical text and page counts and identical MuPDF renders. PDFium drew 12 files
differently, and in each case only because the lower gate let the hinting removal
above through. Eight generated files with common system fonts rendered identically
in Apple's Quartz with and without the character tables. The measured
font-subsetting prototype is intentionally not retained;
revisit it only if a future corpus has enough eligible unique font data to
justify a complete interpreter and a mature retained-glyph-ID subsetter.

## Verification gates

Every changed corpus document must pass all of these checks:

1. Skald reparses the candidate and compares a SHA-256 semantic digest of the
   entire reachable object graph against the expected graph with only approved
   stream replacements.
2. PDFBox independently compares pages, boxes, rotations, decoded content,
   annotations, forms, outlines, structure, optional content, attachments,
   JavaScript, signatures, metadata, and extracted text.
3. A second optimization produces exactly the same bytes.
4. The opt-in visual corpus test renders the first, middle, and last changed
   page independently before and after at 96 DPI. It requires at least 25 dB
   PSNR and 0.88 mean block SSIM and saves the worst before/after/difference
   images for inspection.
5. Fuzzed and truncated inputs may return the original bytes, but must never
   produce a new unparseable PDF.
6. Retained changed outputs pass `qpdf --check`, MuPDF, and Poppler as
   independent readers before a release.

## Current private-corpus result

The 2026-08-29 release gate used 9,630 production PDFs (1,412,810,215 bytes).
Skald changed 3,888 and saved 293,887,792 bytes (20.80%). Optimizer-only
latency was 6 ms p50, 48 ms p95, and 140 ms p99 on the development machine.
Every changed output returned success from qpdf, MuPDF, and Poppler. Ten
Poppler diagnostics from malformed opaque source structures were identical
before and after; Skald neither parses nor changes those structures.

The deterministic 250-largest subset contained 396,833,510 bytes. Skald 1.15
changed 179 and saved 201,273,417 bytes (50.72%). All 179 outputs passed qpdf,
MuPDF, and Poppler. Across 339 independently rendered before/after pages, the
minimum PSNR was 27.802 dB and minimum mean SSIM was 0.888447; the fixed gates
are 25 dB and 0.88. Release 1.14 saved 48.15%, 1.13 saved 38.37%, and 1.12
saved 6.54% on the same subset.

The post-1.14 fixed-point audit used the current 9,770 production PDFs
(1,127,587,226 bytes). Release 1.15 found another 14,174,908 bytes (1.26%) in
730 documents: 4,789,108 bytes came from safe soft-mask colour planes and the
remainder from lowering the lossless-raster work floor from 64 KiB to 16 KiB.
All 730 candidates passed structural and idempotence checks. A stricter
no-floor experiment saved another 1,276,448 bytes but spent more codec time
and removed the guard against documents containing many tiny image objects.
Across 1,038 rendered pages from the broader no-floor set, the minimum PSNR
was 41.380 dB and minimum mean SSIM was 0.997812.

The final font-program audit used the same 9,770-document snapshot. Full-name
embedded programs occupied 80,996,581 encoded bytes, but most were CFF, Type 1,
license-restricted, dynamically reachable, or selected through mappings that
need more than a local glyph-ID proof. The strict static TrueType/Identity-H
prototype saved 786,193 bytes in 19 documents after the normal replacement
gates. All 19 passed qpdf, MuPDF, Poppler, and byte-identical text extraction;
all 33 rendered pages were pixel-identical at 144 DPI. The prototype was
discarded because its 0.07% corpus gain did not justify its permanent parser
and font-mutation surface.

The 71 unchanged files in that subset are accounted for: 51 are protected
documents, 15 fail codec or savings gates, four have no qualifying stream gain,
and one is excluded by image policy. The full corpus contains 117 otherwise
parseable inputs with malformed reachable Flate data and another 27 malformed,
non-standard, or encrypted inputs. All 144 remain byte-identical. Skald gives
up their small possible gains rather than normalizing around broken checksums,
empty or truncated streams, or trailing encoded data.

Exact whole-file hashing found 457 duplicate files representing 72,804,113
bytes beyond one copy of each payload. That is an application storage
deduplication opportunity and is deliberately reported separately from PDF
optimization.

Real production documents stay in the ignored `benchmark-corpus/` directory.
The largest-250 report assigns every PDF an outcome and records its object
makeup, eligible images, savings, and optimizer latency; see
[private PDF corpus](private-pdf-corpus.md).

[pdf-spec]: https://pdfa.org/resource/pdf-specification-archive/
[qpdf-size]: https://qpdf.readthedocs.io/en/latest/cli.html#optimizing-file-size
[pdf-reference]: https://opensource.adobe.com/dc-acrobat-sdk-docs/pdfstandards/pdfreference1.6.pdf
[opentype-os2]: https://learn.microsoft.com/en-us/typography/opentype/spec/os2
[harfbuzz-subset]: https://harfbuzz.github.io/harfbuzz-hb-subset.html
[verapdf]: https://docs.verapdf.org/validation/
[ghostscript]: https://ghostscript.readthedocs.io/en/latest/VectorDevices.html
[adobe-optimizer]: https://helpx.adobe.com/acrobat/desktop/create-documents/optimize-pdfs/pdf-optimizer-settings.html
[itext-optimizer]: https://itextpdf.com/products/compress-pdf-pdfoptimizer
[apryse-optimizer]: https://docs.apryse.com/core/guides/features/optimization
[nutrient-optimizer]: https://www.nutrient.io/api/document-optimization-api/
