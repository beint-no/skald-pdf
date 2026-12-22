# Capabilities

## Implemented

| Area | Capability |
|---|---|
| Documents | PDF 2.0 output, XMP metadata, optional Create/Modify dates, language, outlines, DisplayDocTitle, ISO/US/custom mm-in pages, rotation, first/rest headers, draft watermark |
| Text | Unicode, embedded subset TrueType, PostScript font names, regular/bold/italic/bold-italic, fallback stack, color, left/center/right/justify, rotation, underline, strikethrough, `.notdef` for missing glyphs |
| Layout | Paragraphs, lists with custom start index, runs, margins, padding, backgrounds, gradients, rounded borders, dashed rules, divs, nested cell content, fixed position, `keepTogether`, widow/orphan control, fitted-image measure, `AreaBreak` page size, named destinations |
| Tables | weighted or mixed point/percent columns, min-content honoured before leftover is distributed, column and row spans, repeating headers and footers, inset hairline rules (`addRule`), line-boundary row splits, complete-row checks, nested blocks in cells |
| Images | Core: JPEG pass-through, lossless raster embedding, alpha masks, adaptive prediction, `fromRgb` / `fromGray`; optional `skald-image`: JPEG/PNG/GIF/BMP allowlist, size gates, `scaleToFit` / `asJpeg` |
| Imported images | recursively list `/XObject /Image` on pages and Form XObjects; replace the exact shared stream |
| Text extract | `PdfText` / `Pdf.extractText` via ToUnicode CMaps (WinAnsi fallback) |
| Optimize | canonical full-graph rewrite, safe image gates, semantic digest, size threshold, idempotence; optional JDK or JPEGli encoder |
| Drawing | fills, rounded paths, axial shadings, dashed lines, opacity, canvas overlays, end-page events, watermarks, URI and GoTo links |
| Barcodes | validated EAN-13, UPC-A, Code 128, GS1-128, and QR (versions 1–16) with independent decode tests |
| Labels | `skald-label-sticker` (93×35 mm clothing EAN); `skald-label-shipping` (100×150 mm) |
| Norwegian documents | `skald-invoice-no` and companions: packing slip, reminder, statement, receipt, purchase order |
| Composition | merge, copy pages, stamp existing pages, resolve indirect Contents/Annots, strip Launch/JS and other unsafe imported actions |
| Parsing | xref tables/streams, object streams, hybrid references, revisions, predictors |
| Signatures | reserved signature field in core; optional `skald-sign` CMS / PAdES-B-B; incremental second seal; rewrite of sealed files fails closed |
| Encryption | PDF 2.0 revision 6 AES-256 (`PdfEncryption`) on write; encrypted input that opens without a password (RC4, AES-128, AES-256) is read for inspection only |
| Image ingest | optional `skald-image`: JDK codecs plus TurboJPEG, libheif (HEIC/AVIF), libjxl (JPEG XL ingest and experimental encoding) via FFM; absent native libraries are skipped |
| Runtime | JDK 27+, JSpecify `@NullMarked`; ordinary modules have zero third-party Java runtime dependencies; optional JPEGli uses Glimt FFM + bundled natives |

## Deliberately deferred

| Area | Reason |
|---|---|
| Tagged PDF and PDF/UA | requires semantic structure throughout layout, not a post-process flag |
| PDF/A | requires output intents, metadata rules, color management, and profile validation |
| Qualified signatures (QES) | requires a QTSP, a qualified certificate, and a QSCD — not a library |
| PAdES-B-T / B-LT / B-LTA | needs a timestamp authority and revocation material |
| Rewrite / stamp encrypted files | encrypted input is never rewritten, stamped, signed or copied from; files that need a password fail closed |
| Interactive forms | outside the current transactional-document scope |
| HTML, CSS, SVG | large independent rendering languages; better as optional adapters |
| Complex-script shaping | needs a focused OpenType shaping engine or optional integration |
| Multi-script fallback | a document-level fallback stack exists; script-aware shaping is still deferred |
| CFF/OTF embedding | TrueType/OpenType glyf faces only until a dedicated CFF reader exists |
| Brotli PDF streams | optional `skald-brotli`: bounded decode, explicit opt-in encode, TIFF/PNG predictors and large-window decode; defaults remain Flate. See [Brotli](brotli.md) |
| Emitting JPEG XL in PDF | explicitly experimental `/JXLDecode`, quality/effort settings and uploaded-image replacement via `skald-optimize-jxl`; [not finalized viewer/standards support](jpeg-xl.md) |
| Lossy image optimization | quality and DPI policy belongs at the application boundary (`OptimizeOptions`) |

Priorities and the boundary between planned modules are documented in the
[roadmap](../ROADMAP.md). Signing policy is in [signing.md](signing.md).
