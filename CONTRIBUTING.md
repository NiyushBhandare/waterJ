# Contributing to waterj

Thank you for helping improve `water` (`waterj`). The project is open-source under the **MIT License** (`LICENSE`).

## Engineering & Security Standards

Before opening a pull request, make sure your change satisfies every invariant enforced by `./build.sh`:

1. **Zero third-party code dependencies:** Pure Java 21 (`--release 21`) and vanilla HTML/CSS/JS only. No Maven/Gradle runtime jars, no external CDN scripts, no npm bundles.
2. **Zero warnings & clean hygiene:** `./build.sh` runs `hygiene.py` (no hidden Unicode/bidi/zero-width characters in source), `javac --release 21 -Xlint:all -Werror`, and all unit/integration tests with `-ea`.
3. **Deterministic core:** No unseeded randomness in compilation, indexing, or benchmarks (`SEED = 493L` for deterministic harnesses).
4. **Strict security boundaries:**
   - Local loopback only (`127.0.0.1` / `localhost` / `::1`) for servers and optional Ollama bridges.
   - SSRF-hardened URL fetching (`https://` only, per-hop public-IP DNS verification).
   - Strict CSP (`script-src 'self'`), no `innerHTML` with untrusted content, no inline event handlers.
   - Bounded parsers and regexes (no ReDoS, no unbounded file reads, no symlink traversal escapes).
   - Never write raw secret values into logs, audit trails, lint reports, error messages, or receipts.
5. **Honest claims:** Back algorithmic or quality claims with reproducible runs via `./bench.sh` or `./eval.sh`, including cases where `water` loses.

## Verification Checklist

```sh
./build.sh
./eval.sh
python3 mutants.py <area>
```

## License

By submitting a pull request, you agree that your contributions will be licensed under the repository's [MIT License](LICENSE).
