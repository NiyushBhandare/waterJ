# water (`waterj`)

[![CI](https://github.com/NiyushBhandare/waterJ/actions/workflows/ci.yml/badge.svg)](https://github.com/NiyushBhandare/waterJ/actions/workflows/ci.yml)

**A local, zero-dependency context compiler, privacy firewall, and citation verifier for AI workflows.**

Compresses anything from a small notes folder to a **1 GB / 175,000-file archive** into minimal, grounded context in seconds — holds back or seals secrets in RAM, flags clashing drafts and disagreeing numbers before anything leaves your machine, and verifies every AI quote and `[file ¶n]` citation in ~3 ms.

- **Pure Java 21 + Vanilla JS** — zero external JARs, zero npm packages, zero vector DB, zero cloud calls
- **291 automated tests passing in ~8 s** (`javac --release 21 -Xlint:all -Werror`, `-ea`, mutation suite)
- **One deterministic core** powering an interactive terminal shell, one-shot CLI/dossier pipes, a local loopback Web Workbench (`Pool` + `Spine`), and native **Claude Desktop / Claude Code / Codex / Cursor** MCP + hooks
- **License:** [MIT](LICENSE) · **Quickstarts:** [docs/QUICKSTART.md](docs/QUICKSTART.md) · **Handbook:** [docs/WATER_GUIDE.pdf](docs/WATER_GUIDE.pdf)

![water Web Workbench — Bioluminescent Spine view on a 175,190-file (983 MB) Lean 4 archive](docs/screenshots/water-spine.png)

---

## Install & Plug Into Claude Code / Claude Desktop / Cursor in 20 Seconds

Requires **JDK 21+** (no Maven, no Gradle, no external runtime).

**One-line terminal install (macOS & Linux):**

```zsh
curl -fsSL https://raw.githubusercontent.com/NiyushBhandare/waterJ/main/install.sh | bash
```

Or from a local clone:

```zsh
git clone https://github.com/NiyushBhandare/waterJ.git && cd waterJ && ./install.sh
```

Then configure your library and plug into your AI tools (uninstall anytime with `curl -fsSL https://raw.githubusercontent.com/NiyushBhandare/waterJ/main/install.sh | bash -s -- --uninstall`):

```zsh
export PATH="$HOME/.local/bin:$PATH"
water config library ~/Notes
water init-agent --global
```

Restart Claude Desktop (`Cmd+Q` -> reopen) or open a fresh `claude` terminal session. You immediately get:

1. **Secret & Hidden-Text Firewall (`--seal` / `/seal`):** Holds back API keys, DB URLs, JWTs, PEM blocks, Luhn-valid cards, and high-entropy assignments — or seals them reversibly in RAM (`<API_KEY_1>`, `<DB_URL_1>`) and unseals replies locally. Flags concealed HTML/CSS prompt injections.
2. **Instant Citation & Quote Verification (`water check` & MCP `check_answer`):** Checks every quote and `[file ¶n]` reference against your real local PDFs, docs, and code in ~3 ms — catching exact matches (`FOUND`), 1-word or altered-number lies (`CLOSE` with inline Myers word diff), and fabrications (`MISSING`).
3. **Conflict Radar & Send-Once Context:** Flags conflicting drafts (MinHash LSH) and disagreeing numbers across files (`pricing-v1.md` vs `pricing-v2.md`), tracks already-sent paragraphs per session (`61.6%` multi-turn token reduction), and lints `CLAUDE.md` / `AGENTS.md` / `.cursorrules`.

*(Want ~15 ms cold start with zero JVM? Build a standalone native binary with GraalVM: `./packaging/native-image.sh`.)*

---

## Real-World Stress Test: 1 GB / 175,190-File Archive

To validate beyond toy Markdown folders, `water` was tested on Levent Alpöge's **983.0 MB / 175,190-file** Lean 4 Riemann Hypothesis formal proof archive:

```zsh
water dossier /path/to/archive "what is the main Riemann Hypothesis theorem statement and proof structure?" --budget 1200
```

| Approach | Tokens Sent | 1M Context Window Fit | Local Compute / Est. Input API (`@$8/1M`) |
|---|---:|---|---:|
| Raw archive (175,190 files · 983.0 MB) | ~294.5M tok | No (~295x over 1M limit) | ~$2,356 / pass |
| `water dossier` evidence spine | **376 tok** (`99.999%` cut) | **Yes (0.04% of window)** | **3.75 s local ($0)** · **$0.003** |
| `water dossier` full dossier (evidence + 10 theorems + bounds + Merkle root) | **~1,802 tok** | **Yes (0.18% of window)** | **3.75 s local ($0)** · **~$0.014** |

Above 2,000 files or 64 MB, `BigCorpus` automatically engages a two-pass parallel streaming pre-filter across all CPU cores (with 512 KB bounded head buffers and character-trigram filename typo rescue) before running the full exact indexing and coverage pipeline on the top candidates.

---

## Four Surfaces, One Deterministic Core

CLI, MCP, hooks, and Web UI invoke the exact same `water.Workspace` engine (`CliTest.cliMcpAndCoreProduceByteIdenticalContext` verifies byte-identical output across all surfaces):

- **Interactive Terminal Shell (`water`):** Rounded welcome card with pre-flight conflict/secret notes, boxed prompt, `⏺` / `⎿` result blocks, `/dossier`, `/conflicts`, `/seal`, `/copy` saved card, `/check`, `/prove`, `/dash`, and ripple spinner.
- **One-Shot CLI, Dossiers & Online Local Pull (`water dossier`, `water ask`, `water check`):**
  - `water dossier demo-vault "what is the Pro plan pricing and database setup?" --seal`
  - `water dossier https://arxiv.org/abs/2608.13637 "what fraction of zeros are simple?"` *(SSRF-hardened `https://` fetch -> converted, scanned, and compiled 100% locally)*
  - `pbpaste | water ask --ask-safely --seal | pbcopy` *(plus Raycast script in [packaging/raycast/water-ask.sh](packaging/raycast/water-ask.sh))*
- **Local Web Workbench (`water ui [--vault dir] [--big archive-dir]`):** Strictly loopback (`127.0.0.1`), per-session 256-bit bearer token, Host/Origin checks, strict CSP (`script-src 'self'`), interactive **Pool** and bioluminescent **Spine** (`PNG` export) views, **Add URL**, before-you-copy health strip, clickable `↔` cross-links, sandbox editing with Myers word diff, live **Check reply**, and Ed25519 signed tickets.
- **Native Claude Code, Claude Desktop, Codex & Cursor Plugin (`water init-agent --global`):**
  - **Stdio MCP Server (`water mcp`):** **10 annotated tools** (`inspect_corpus`, `list_conflicts`, `get_paragraphs`, `search_phrase`, `check_answer`, `list_briefings`, `compile_briefing`, `compile_dossier`, `fetch_url`, `verify_ticket`), **4 native MCP Prompts**, **2 live Resources** (`water://corpus/toc`, `water://corpus/conflicts`), and automatic `BigCorpus` streaming.
  - **Hooks & Status Line:** Non-destructive `SessionStart` / `UserPromptSubmit` hooks (send-once ledger, hybrid semantic fallback, Merkle tag, quiet-by-default `systemMessage` only on clashing numbers), `water statusline`, and 6 slash commands (`/water-ask`, `/water-check`, `/water-conflicts`, `/water-dossier`, `/water-lint`, `/water-why`).

---

## Built-In Algorithms (Zero Third-Party Dependencies)

| Stage | Capability | Algorithm / Technique | Complexity |
|---|---|---|---|
| **Convert** | PDF, DOCX, ODT, EPUB, HTML -> Markdown | Custom PDF content-stream interpreter, streaming XML, HTML scanner | `O(n)` |
| **Scale** | 1 GB / 175k-file corpus pre-filter | Parallel two-pass bounded streaming + char 3-gram fuzzy filename rescue | `O(files / cores)` |
| **Clean** | Exact duplicate removal | Per-run keyed SipHash-2-4 Bloom filter + authoritative exact confirmation | `O(k)` / para |
| **Clean** | Repeated-passage removal | Prefix-doubling Suffix Array + Kasai LCP over sentinel-separated corpus | `O(n log n)` / `O(n)` |
| **Clean** | Conflicting drafts & near-duplicates | 64-hash MinHash + 16x4 LSH banding + exact Jaccard + Myers word diff | Sub-quadratic |
| **Clean** | Numeric & date conflicts | Deterministic `(subject, value, unit)` cross-file conflict detector | `O(n)` |
| **Trust** | Secret, hidden-text & SSRF firewall | Bounded regex + Luhn + Shannon entropy; RAM `<API_KEY_1>` seal; per-hop public-IP DNS check | `O(n)` |
| **Index** | Phrase search & autocomplete | Suffix array binary search + path-compressed Radix Trie top-`k` heap | `O(m log n)` / `O(\|p\| + k log k)` |
| **Compile** | Relevance, expansion & hybrid semantics | Okapi BM25 + corpus NPMI + 128-dim Kanerva Random Indexing (+ optional loopback Ollama `/api/embed`) | `O(query * pool)` |
| **Compile** | Budgeted selection & Auto-Elbow | Khuller–Moss–Naor lazy greedy (`>= 31.6%`), `--precise` (`>= 63.2%`), Kneedle auto-elbow, `--placement u-curve` | Sublinear lazy evals |
| **Compile** | Prefix stability & multi-turn savings | `SessionLedger` (send-once) + `DeltaCompiler` (append-only LSM patches with 35% auto-compaction) | `O(changed)` |
| **Verify** | AI citation & misquote checker (`water check`) | Suffix array exact `FOUND` + anchor alignment & Myers word diff `CLOSE` + `MISSING` | `O(m log n)` |
| **Seal** | Cryptographic receipts & proofs | Ed25519 signed `waterj1` tickets + RFC 6962 sorted SHA-256 `MerkleTree` (`water prove`) | `O(log N)` proof |

---

## Measured Proof (Apple Silicon · Java 25.0.4 · Seed `493`)

All numbers below come directly from `./bench.sh` ([results/bench.md](results/bench.md)) and `./eval.sh` ([results/eval.md](results/eval.md)) — including honest cases where `water` loses.

### Algorithmic Scaling (`./bench.sh`)

| Benchmark | Measured Result | Honest Caveat |
|---|---|---|
| Suffix Array (`a^n`, `n=32k`) | **2.0 ms** vs naive 234.4 ms (**115.3x faster**) | 4M random tokens in 260.5 ms |
| Kasai LCP (`a^n`, `500k -> 4M`) | 1.4 -> 2.1 -> 4.4 -> **9.3 ms** | Doubling ratio `2.11x` (linear) |
| Phrase Search (200 queries, `n=4M`) | **0.04 ms** vs KMP 1,794.3 ms (**47,635x faster**) | Amortizes SA build after ~15–25 queries |
| Bloom Filter vs `HashSet` (`1M`, `p=1%`) | **1.14 MB** vs 62.8 MB (**54.9x smaller**) | Measured FPR `0.0102` vs `0.0100` theory |
| MinHash LSH vs Pairwise (`6,000 ¶`) | **25.9 ms** vs 3,161.6 ms (**121.8x faster**) | `307/307` near-duplicate pairs found, 0 FP |
| RadixTrie vs Plain Trie (`500k` words) | **108.6 MB** vs 387.2 MB (**3.57x less RAM**) | **1.37x faster** queries (`8.1` vs `11.1 ms`) |
| Lazy Greedy vs Plain Greedy (`16k ¶`) | **15.9 ms** vs 1,926.9 ms (**122x faster**) | Byte-identical submodular selection |
| Precise Coverage (`<=3` seeds, 100 runs) | **100/100 optimal** (worst `1.000`) | Fast greedy: `51/100` optimal (mean `0.979`, ~100x faster) |
| Myers Diff vs LCS DP (`32k` words, `D=316`) | **0.52 ms** vs 291.8 ms (**563x faster** on similar text) | **24–52x slower** than DP on unrelated texts (`maxEdits` capped) |
| PDF to Markdown (`1,000` pages) | **117.6 ms** (`0.12 ms/page`) | Text-stream PDFs only; image-only PDFs require OCR |

![Context Strategy Pareto](results/eval-pareto.svg)
![Phrase Search Scaling](results/scaling-search.svg)
![MinHash LSH Scaling](results/scaling-minhash.svg)

### Context Quality & Experiments (`./eval.sh`)

- **Multi-hop QA (14 docs, 52 ¶, seed `493`):** At `b=220` tokens, `water` hits **100% fact recall** and **100% multi-hop coverage** with **83.4% token reduction** while stripping boilerplate, adding `[file ¶n]` framing, and surfacing conflicts. `auto-elbow` cuts **92.2%** (`~55` tok) at `75%` fact recall — best for summaries; use explicit budgets (`220+`) for multi-hop queries.
- **Session Ledger (send once):** 8-turn conversation dropped from `1,317 -> 506` tokens (**61.6% reduction**).
- **Hybrid `--semantic` (5 paraphrase queries):** Lifted recall from **60.0% -> 80.0%** (`3/5 -> 4/5` facts, avg `3.26 ms`, zero neural weights).
- **Append-only `DeltaCompiler`:** Editing 1 of 10 paragraphs preserved **100.0% byte-identical prefix** (vs `21.8%` on fresh recompile) until auto-compaction at 35% churn.
- **`AnswerCheck`:** **100%** `FOUND` (exact), **100%** `CLOSE` (1-word altered with diff), **100%** `MISSING` (fabricated), **0** locked-file leaks.
- **`MerkleTree` (`water prove`):** **10/10** shared paragraphs inclusion-verified; withheld secret cryptographically proven excluded without revealing prompt text.

---

## What We Claim — and What We Don't

| We DO say | We DO NOT say |
|---|---|
| "Holds back or seals the structured credentials it detects" | "Zero-leak" |
| "100.0% byte-identical prefix across a 1-of-10 edit with `DeltaCompiler`" (measured) | "Guaranteed LLM prompt cache hits" |
| "Flags conflicting drafts and disagreeing numbers across files" | "Detects all contradictions" |
| "Proves >= 31.6% of optimal (>= 63.2% in `--precise` mode); mean 0.979 on 500 solved runs" | "Optimal" |
| Reproducible numbers from `./bench.sh` and `./eval.sh` with seed & dataset named | Unmeasured percentages |

---

## Development, API Examples & Verification

```zsh
./build.sh                  # hygiene.py + javac --release 21 -Xlint:all -Werror + 291 tests (-ea)
./eval.sh                   # deterministic QA, hook, ledger, AnswerCheck & Phase 6 evaluation
./bench.sh                  # algorithmic scaling benchmarks + SVG chart export
python3 mutants.py          # mutation testing suite
./install.sh                # build self-contained waterj.jar and install ~/.local/bin/water
```

### Local REST API Examples (`water ui 18016`)

Every API route requires the per-session bearer token embedded in `GET /` (`<meta name="water-token">`) and accepts only loopback `Host`/`Origin` headers:

```zsh
TOKEN=$(curl -s http://127.0.0.1:18016/ | sed -n 's/.*name="water-token" content="\([^"]*\)".*/\1/p')
curl -s -H "X-Water-Token: $TOKEN" -X POST --data-binary @demo-vault/pricing-v1.md "http://127.0.0.1:18016/api/documents?name=pricing-v1.md"
curl -s -H "X-Water-Token: $TOKEN" "http://127.0.0.1:18016/api/compile?budget=300&purpose=enterprise+pricing"
curl -s -H "X-Water-Token: $TOKEN" "http://127.0.0.1:18016/api/conflicts"
```

See [SECURITY.md](SECURITY.md), [CONTRIBUTING.md](CONTRIBUTING.md), and [NOTICE.md](NOTICE.md) for security boundaries, contribution guidelines, and pinned font checksums.
