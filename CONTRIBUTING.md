# Contributing

Skald welcomes focused bug reports, conformance fixtures, documentation fixes,
and implementation proposals.

## Before opening a change

- Search existing issues and describe the PDF use case or specification rule.
- For a public API proposal, explain why it is an engine primitive, print
  stock (`skald-label-*`), a document theme (`skald-invoice-no`, …),
  or application/example code. See [docs/modules.md](docs/modules.md).
- Do not add a production dependency without first showing why the JDK and a
  small native implementation are insufficient.

## Build and test

Use JDK 27 or newer. `main` is the tip: it always targets the current JDK
feature release. Do not lower `--release` to keep older JDKs on the latest
artifact, and do not add `--enable-preview` to production modules. Keep
JSpecify `@NullMarked` accurate: do not return or store null for optional
text (use empty), and mark `@Nullable` only when absence is a real value.

```shell
smie check
scripts/validate-pdf2.sh build/use-case-pdfs
```

Changes that affect rendering should include a focused test and a generated
fixture. Parser changes should include a minimal input that demonstrates both the
accepted and rejected boundary. Keep test-only validators independent of Skald.

The build treats Java compiler warnings as errors, runs Javadoc checks and compiles
explicit JPMS descriptors. `scripts/check-dependencies.py` verifies that published
modules have no third-party runtime dependencies.

Smie reuses the result of a test until something it depends on changes. Files outside
the module, such as optional local corpora, do not count: use `smie test --no-cache`
after changing them.

## Design principles

- Emit PDF 2.0 only.
- Fail closed on malformed or unsupported input.
- Prefer immutable values and explicit policy over global configuration.
- Keep optional capabilities out of the core dependency graph.
- Optimize generation directly instead of relying on a whole-file cleanup pass.
- Cite the relevant specification section when behavior is not self-evident.

By contributing, you agree that your contribution is licensed under the [ReAI Open Source License](LICENSE).
