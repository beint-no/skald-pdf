# Roadmap

Skald prioritizes correctness and a small, durable API over matching the surface
area of older PDF libraries. Work is ordered by the amount of confidence or
practical document coverage it adds. For shipped release history, see
[GitHub Releases](https://github.com/beint-no/skald-pdf/releases).

## 1. Harden the foundation

- Expand malformed-input, font, image, parser, and layout fuzzing.
- Pin reproducible local PDF 2.0 validation alongside the independent hosted
  Arlington check.
- Add cross-renderer visual regression baselines for Poppler, MuPDF, and
  Ghostscript.
- Add larger deterministic stress fixtures and publish allocation, throughput,
  and output-size benchmarks.
- Spool encoded streams to bounded temporary storage so output size is not
  limited by heap, while keeping the default in-memory path fast for ordinary
  documents.

## 2. Complete remaining generated-document APIs

- A second fallback face chosen per-script, not only per missing glyph.
- CFF/OTF embedding so licensed retail faces work, still as PDF 2.0 CID fonts.
- CMYK and calibrated-colour image conversion, only with profile validation and
  rendered colour-difference gates.
- Orphan/widow control, Form XObjects, and OpenType shaping as an optional module.

## 3. Add modern conformance profiles

- A semantic structure model and optional PDF/UA-2 accessibility module.
- An optional PDF/A-4 archival module with color management, output intents,
  metadata rules, and profile validation.
- Conformance-aware APIs that prevent invalid combinations instead of adding a
  flag at serialization time.

## 4. Extend composition and delivery

- PAdES-B-T (timestamp) and B-LT/B-LTA after a TSA integration. QES remains
  out of scope unless a listed QTSP is used.
- Optional linearization for byte-range web delivery.
- Safer annotation and form APIs based on current PDF 2.0 structures.
- Standard JPEG XL emission only after ISO publishes a filter and viewers
  implement it.

## Non-goals

- Emitting PDF 1.x or preserving obsolete writer modes.
- Shipping a browser-sized HTML/CSS engine inside the core library.
- Executing JavaScript, actions, or external resources from parsed documents.
- Pulling large third-party frameworks into the production runtime for
  convenience.
