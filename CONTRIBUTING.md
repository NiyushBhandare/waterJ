# Contributing to waterj

Thank you for helping improve waterj. Because waterj is dual-licensed (source-available under `FSL-1.1-MIT` with separate commercial licensing in `COMMERCIAL.md`), every contribution follows two ground rules: **strict engineering hygiene** and a **Contributor License Agreement (CLA)**.

## Engineering & Security Standards

Before opening a pull request, make sure your change satisfies every invariant enforced by the build:

1. **Zero third-party code dependencies:** Pure Java 21 (`--release 21`) and vanilla HTML/CSS/JS only. No Maven/Gradle runtime jars, no external CDN scripts, no npm bundles.
2. **Zero warnings & clean hygiene:** `./build.sh` runs `hygiene.py` (no hidden Unicode/bidi/zero-width characters in source), `javac --release 21 -Xlint:all -Werror`, and all unit/integration tests with `-ea`.
3. **Deterministic core:** No unseeded randomness in compilation, indexing, or benchmarks (`SEED = 493L` for deterministic harnesses).
4. **Strict security boundaries:**
   - Local loopback only (`127.0.0.1` / `localhost` / `::1`) for servers and optional Ollama bridges.
   - Strict CSP (`script-src 'self'`), no `innerHTML` with untrusted content, no inline event handlers.
   - Bounded parsers and regexes (no ReDoS, no unbounded file reads, no symlink traversal escapes).
   - Never write raw secret values into logs, audit trails, lint reports, error messages, or receipts.
5. **Honest claims:** Back algorithmic or quality claims with reproducible runs via `./bench.sh` or `./eval.sh`, including cases where waterj loses.

## Verification Checklist

```sh
./build.sh
./eval.sh
python3 mutants.py <area>
```

## Contributor License Agreement (CLA)

By submitting a pull request or patch to this repository, you confirm that:
1. You created the contribution yourself (or have full legal authority from your employer/rights holder to submit it).
2. You grant the Licensor (Niyush Bhandare) a perpetual, worldwide, non-exclusive, royalty-free, irrevocable copyright and patent license to use, modify, distribute, and re-license your contribution under both `FSL-1.1-MIT` (including its automatic conversion to MIT after two years) and separate commercial licenses.
3. You retain full copyright ownership of your own contribution.
