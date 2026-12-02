# Third-Party Notices

`water` (`waterj`) has **zero third-party runtime code dependencies** — the CLI, loopback HTTP server, PDF/DOCX/ODT/EPUB/HTML converters, prefix-doubling suffix array, Kasai LCP, Radix Trie, SipHash-2-4 Bloom filter, MinHash LSH, Khuller–Moss–Naor coverage optimizer, Myers diff, stdio MCP server, JSON parser, Ed25519 receipt signer, and RFC 6962 Merkle tree are all implemented directly on the Java 21 standard library.

## Bundled Fonts

The only third-party files shipped in this repository are three local web workbench fonts served strictly from local classpath resources (the UI never contacts external font hosts):

| File | Font | Version | License | Pinned SHA-256 |
|---|---|---|---|---|
| `src/main/resources/web/fonts/MEKSans-Regular.woff2` | MEK Sans | 1.010 | CC0 1.0 Universal | `f2e8aa0f44659378a2419fdc93bc97a572434f05b6bc99a60fba4d8c77a2b4ef` |
| `src/main/resources/web/fonts/MonoMEK-Text.otf` | MonoMEK Text | 1.204 | CC0 1.0 Universal | `6b420d619e4d8d13b6620519a61f8c20c1a7d9d0a32298685f60021b06100b50` |
| `src/main/resources/web/fonts/ObelMono-VF.woff2` | Obel Mono | 1.003 | SIL OFL 1.1 | `97ac5f2ccef774619cf7ed69ace9f0aaca278cb43efba7f73b4c6b49a3c11977` |

- **MEK Sans & MonoMEK Text:** by Michael Alexander (MEK.txt) — <https://mektxt.com/fonts/cc0> (`src/main/resources/web/fonts/CC0-LICENSE.txt`).
- **Obel Mono:** by The Obel Mono Project Authors (Typographic Systems) — <https://typographic.systems/obel-mono> (`src/main/resources/web/fonts/OFL-ObelMono.txt`). Remains under SIL OFL 1.1.
- **Integrity verification:** `ServerTest.bundledFontsAreTheExactPinnedFiles` verifies all three SHA-256 digests on every `./build.sh` run.
