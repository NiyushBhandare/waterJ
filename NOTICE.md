# Third-Party Notices

waterj has **zero third-party runtime code dependencies** — the CLI, web server, PDF/DOCX/ODT/EPUB/HTML converters, suffix array, Bloom filter, MinHash LSH, Myers diff, MCP server, JSON parser, and Ed25519 receipt signer are all implemented directly on the Java 21 standard library.

## Bundled Fonts (CC0 1.0 Public Domain)

The only third-party files shipped in this repository are two bitmap-grid fonts used by the local web workbench, served strictly from local resources (never fetched from external hosts):

| File | Font | Version | License | Pinned SHA-256 |
|---|---|---|---|---|
| `src/main/resources/web/fonts/MEKSans-Regular.woff2` | MEK Sans | 1.010 | CC0 1.0 Universal | `f2e8aa0f44659378a2419fdc93bc97a572434f05b6bc99a60fba4d8c77a2b4ef` |
| `src/main/resources/web/fonts/MonoMEK-Text.otf` | MonoMEK Text | 1.204 | CC0 1.0 Universal | `6b420d619e4d8d13b6620519a61f8c20c1a7d9d0a32298685f60021b06100b50` |

- **Author:** Michael Alexander (MEK.txt) — <https://mektxt.com/fonts/cc0>
- **License copy:** `src/main/resources/web/fonts/CC0-LICENSE.txt`
- **Integrity check:** `ServerTest.bundledFontsAreTheExactPinnedFiles` verifies both SHA-256 digests on every `./build.sh` run.
