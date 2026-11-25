# Fonts

The only third-party files in this project. They are fonts, not code that Water runs.

| File | Font | Version | SHA-256 |
|---|---|---|---|
| `MEKSans-Regular.woff2` | MEK Sans, a tall pixel sans on a 15-pixel em | 1.010 | `f2e8aa0f44659378a2419fdc93bc97a572434f05b6bc99a60fba4d8c77a2b4ef` |
| `MonoMEK-Text.otf` | MonoMEK Text, a pixel monospace on a 12-pixel em | 1.204 | `6b420d619e4d8d13b6620519a61f8c20c1a7d9d0a32298685f60021b06100b50` |
| `ObelMono-VF.woff2` | Obel Mono, a monospace for terminals and code, variable weight 100-900 | 1.003 | `97ac5f2ccef774619cf7ed69ace9f0aaca278cb43efba7f73b4c6b49a3c11977` |

**MEK Sans and MonoMEK**

- **By:** Michael Alexander (MEK.txt), https://mektxt.com/fonts/cc0
- **Licence:** CC0 1.0 Universal, dedicated to the public domain. `CC0-LICENSE.txt` is the licence
  file shipped with both releases, copied unchanged. No credit is required; it is given anyway.

**Obel Mono**

- **By:** The Obel Mono Project Authors (Typographic Systems), https://typographic.systems/obel-mono
- **Licence:** SIL Open Font License 1.1, no Reserved Font Name. `OFL-ObelMono.txt` is the OFL.txt
  shipped with the release, copied unchanged. The font stays under the OFL inside Water; Water's own
  licence does not apply to it.
- **Where:** the terminal-style text on the page (counts, paragraph numbers, receipts). The pool's
  tiles keep MonoMEK, because they are drawn in pixels.

**All three**

- **Unmodified.** Every file is exactly as released. `ServerTest` compares them against the
  checksums above, so a swapped or altered font fails the build.
- **Sizes follow the grid.** MEK Sans is set at 15px and MonoMEK at 12px, the sizes at which every
  glyph lands on whole pixels. Obel Mono is an outline font and is smoothed by the system.

Water serves these files itself. The page never contacts a font host.
