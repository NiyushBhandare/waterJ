# water (`waterj`)

**A local privacy firewall & fact-checker for Claude, T3 Code, Codex, and Cursor.**

Seals your secrets before they leave your machine, catches misquoted PDFs and docs in 3 ms, and cuts wasted prompt tokens — 100% local, deterministic, zero third-party code dependencies.

> **CIA 3 Academic Deliverables:** [Project Proposal (PDF)](docs/CIA3_PROPOSAL.pdf) · [Technical Report (PDF)](docs/CIA3_TECHNICAL_REPORT.pdf) · [Printable Handbook](docs/WATER_GUIDE.pdf) · [Quickstarts](docs/QUICKSTART.md)  
> **Authors:** Niyush Bhandare (`2409222`) &amp; Aditya Prasad (`2409084`)  
> **License:** Source-available (**FSL-1.1-MIT**) — free for personal and internal professional use, converting automatically to MIT two years after each release. See [LICENSE](LICENSE) and [COMMERCIAL.md](COMMERCIAL.md).

---

## Install & Plug Into Claude / T3 Code in 20 Seconds

Requires **JDK 21+** (zero build tools, zero external JARs):

```zsh
./install.sh
echo 'export PATH="$HOME/.local/bin:$PATH"' >> ~/.zshrc && source ~/.zshrc
water config library ~/Notes
water init-agent --global
```

Restart Claude Desktop (`⌘Q` → reopen), Claude Code, T3 Code, Codex, or Cursor. You immediately get:
1. **Secret Firewall (`--seal` / `/seal`):** Automatically holds back API keys, DB URLs, JWTs, PEM blocks, and high-entropy `.env` values — or replaces them in RAM (`<API_KEY_1>`, `<DB_URL_1>`) and unseals the AI's reply locally.
2. **Instant AI Fact-Checking (`water check` & MCP `check_answer`):** Verifies every `[file ¶n]` citation and quote against your real local PDFs and notes in ~3 ms — catching exact matches, 1-word altered lies (with inline Myers diff), and hallucinations.
3. **Send-Once Auto-Context & Conflict Radar:** Injects only relevant deduplicated paragraphs (61.6% multi-turn token reduction), flags conflicting drafts & disagreeing numbers, and lints `CLAUDE.md` / `AGENTS.md` / `.cursorrules`.

*(Want ~15 ms cold start with zero JVM? Build a standalone native binary with GraalVM: `./packaging/native-image.sh`.)*

---

## What `water` Does

### 1. Four Ways to Use One Deterministic Core
- **Interactive Terminal HUD (`water`):** Nordic-styled live terminal workbench with flowing ASCII water emblem, live spectrum density bars, instant compile cards, `/copy`, `/budget auto`, `/semantic`, `/ask-safely`, `/check`, `/diff`, `/lint`.
- **Hotkey & CLI Pipes (`water ask`):** `pbpaste | water ask --ask-safely --format md | pbcopy` (plus ready-made Raycast script in [packaging/raycast/water-ask.sh](packaging/raycast/water-ask.sh)).
- **Zero-Paste Claude Code + MCP (`water init-agent`):** Installs non-destructive `SessionStart` / `UserPromptSubmit` hooks (send-once session ledger, *"updated since you saw it"* delta, 200 ms fail-safe, `water off` pause), a zero-dependency stdio MCP server (`water mcp`, 7 size-bounded tools), and portable `SKILL.md`.
- **Local Web Workbench (`water ui --vault ~/Vault`):** Strictly loopback (`127.0.0.1`), per-session bearer token, strict CSP (`script-src 'self'`), live Auto-Elbow frontier slider, sandbox editing with Myers word diff, saved briefings, and Context Time Machine.

### 2. Built-In Algorithms (Zero Third-Party Dependencies)
| Stage | Capability | Algorithm / Technique | Complexity |
|---|---|---|---|
| **Convert** | PDF, DOCX, ODT, EPUB, HTML → Markdown | Custom PDF content-stream interpreter, streaming XML, HTML scanner | `O(n)` |
| **Clean** | Exact duplicate removal | Keyed SipHash-2-4 Bloom filter + exact confirmation (Las Vegas) | `O(k)` / para |
| **Clean** | Repeated-passage removal | Prefix-doubling Suffix Array + Kasai LCP | `O(n log n)` build, `O(n)` scan |
| **Clean** | Conflicting drafts & near-duplicates | 60-perm MinHash + 20×3 LSH + Myers word diff | Sub-quadratic |
| **Clean** | Numeric & date conflicts | Deterministic `(subject, value, unit)` extractor across files | `O(n)` |
| **Trust** | Credential & hidden-text firewall | Bounded patterns + Luhn + Shannon-entropy `.env` + PDF/HTML/Unicode invisibles | `O(n)` |
| **Trust** | Reversible pseudonymization | RAM-only session `<API_KEY_1>` / `<DB_URL_1>` / `<EMAIL_1>` seal & unseal | `O(n)` |
| **Index** | Phrase search & autocomplete | Suffix array binary search + compressed RadixTrie top-`k` heap | `O(m log n)` / `O(k · depth)` |
| **Compile** | Relevance, expansion & hybrid semantics | BM25 + corpus NPMI + optional `--semantic` (subword + Kanerva Random Indexing + optional loopback Ollama `/api/embed`) | `O(query · pool)` |
| **Compile** | Budgeted selection & Auto-Elbow | Lazy-greedy submodular coverage (`≥ 31.6%`), `--precise` (`≥ 63.2%`), Kneedle auto-elbow, optional `--placement u-curve` | Sublinear lazy evaluations |
| **Compile** | Prefix stability & multi-turn savings | `SessionLedger` (send-once) + `DeltaCompiler` (append-only LSM patches with auto-compaction) | `O(changed)` |
| **Verify** | AI citation & misquote checker (`water check`) | Suffix array exact `FOUND` + bounded semi-global Levenshtein `CLOSE` with Myers diff + `MISSING` | `O(m log n)` |
| **Verify** | Agent rules linter (`water lint-rules`) | Dead backtick paths, committed secrets, numeric clashes, MinHash duplicates, buried critical rules | `O(n)` |
| **Seal** | Cryptographic receipts & proofs | Ed25519 signed `waterj1` tickets + RFC 6962 sorted SHA-256 `MerkleTree` inclusion & exclusion proofs (`water prove`) | `O(log N)` proof |

---

## Measured Proof (Apple Silicon · Java 25.0.4 · Seed `493`)

All numbers below come directly from `./bench.sh` ([results/bench.md](results/bench.md)) and `./eval.sh` ([results/eval.md](results/eval.md)) — including where waterj loses.

### Algorithmic Scaling (`./bench.sh`)
| Benchmark | Measured Result | Honest Caveat |
|---|---|---|
| Suffix Array (`a^n`, n=32k) | **2.0 ms** vs naive 237.4 ms (**116.2× faster**) | 4M random tokens in 290.5 ms |
| Kasai LCP (`a^n`, 500k → 4M) | 1.1 → 2.2 → 4.9 → **9.9 ms** | Exact linear `~2.1×` per doubling |
| Phrase Search (200 queries, n=4M) | **0.04 ms** vs KMP 1,748.5 ms (**46,065× faster**) | Amortizes SA build after a few queries |
| Bloom Filter vs HashSet (1M) | **1.19 MB** vs 66.1 MB (**55.2× smaller**) | Measured FPR `0.0102` vs `0.0100` theory |
| MinHash LSH vs Pairwise (6,000 ¶) | **27.6 ms** vs 3,195.9 ms (**116.0× faster**) | `307/307` near-duplicate pairs found |
| RadixTrie vs Plain Trie (500k) | **113.8 MB** vs 405.9 MB (**3.57× less RAM**) | **1.5× faster** queries (`13.54` vs `20.47 ms`) |
| Lazy Greedy vs Plain Greedy (16k ¶) | **15.2 ms** vs 2,004.4 ms (**132× faster**) | Identical submodular selection |
| Precise Coverage (≤3 seeds, 100 runs) | **100/100 optimal** (worst `1.000`) | Fast greedy: `51/100` optimal (worst `0.829`) |
| Myers Diff vs LCS DP (32k words) | **0.39 ms** vs 297.95 ms (**765× faster** on similar text) | **24–55× slower** than DP on unrelated texts |
| PDF to Markdown (1,000 pages) | **119.6 ms** (`0.12 ms/page`) | Zero external PDF dependencies |

![Context Strategy Pareto](results/eval-pareto.svg)
![Phrase Search Scaling](results/scaling-search.svg)
![MinHash LSH Scaling](results/scaling-minhash.svg)

### Context Quality, Hooks & Phase 6 Experiments (`./eval.sh`)
- **Multi-hop QA (14 docs, 52 ¶, seed `493`):** At `b=220` tokens, `waterj` achieves **100% fact recall** and **100% multi-hop coverage** while cutting **83.4%** of tokens (matching Top-k BM25 recall while stripping boilerplate, adding `[file ¶n]` framing, and surfacing conflicts). `auto-elbow` cuts **92.2%** (`~55` tokens) at `75%` fact recall — ideal for quick overviews; use explicit budgets (`220+`) for tight multi-hop queries.
- **Session Ledger (send once):** 8-turn conversation dropped from `1,317 → 506` tokens (**61.6% reduction**).
- **Hook threshold sweep:** `minScore = 5.0` gave **100% on-topic recall / 0% off-topic false injects** on the 52-paragraph vault (lower thresholds `0.35–2.50` triggered on incidental single-word overlaps).
- **`AnswerCheck` verification:** **100%** `FOUND` (exact), **100%** `CLOSE` (1-word altered with diff), **100%** `MISSING` (fabricated), **0** locked-file leaks.
- **Phase 6 — Hybrid `--semantic` (5 paraphrase queries with minimal lexical overlap):** Lifted recall from **60.0% → 80.0%** (`3/5 → 4/5` facts, avg `3.29 ms`, zero external weights; optional loopback `--embed-model all-minilm` upgrades to local Ollama neural vectors).
- **Phase 6 — Append-only `DeltaCompiler`:** Editing 1 of 10 paragraphs preserved **100.0% byte-identical prefix** (vs `21.8%` on fresh recompile) until auto-compaction at 35% churn.
- **Phase 6 — `MerkleTree` (`water prove`):** **10/10** shared paragraphs inclusion-verified; withheld secret paragraph cryptographically proven excluded without revealing prompt contents.

---

## What We Claim — and What We Don't

| We DO say | We DO NOT say |
|---|---|
| "Holds back or seals the secrets it detects" | "Zero-leak" |
| "Byte-identical prefix across a 1-of-10 edit: 100.0% with `DeltaCompiler`" (measured) | "Guaranteed prompt cache hits" or "10× faster LLM" |
| "Flags conflicting versions and disagreeing numbers across files" | "Detects all contradictions" |
| "Guarantees ≥ 31.6% of optimal (≥ 63.2% in `--precise` mode); measured 100% on 100-run suite" | "Optimal" |
| "Source-available (FSL-1.1-MIT), free for personal and professional use" | "Open source" |
| Reproducible numbers from `./bench.sh` and `./eval.sh` with seed & dataset named | Unmeasured percentages |

---

## Development, API Examples & Verification

```zsh
./build.sh                  # hygiene.py + javac --release 21 -Xlint:all -Werror + 291 tests (-ea)
./eval.sh                   # deterministic QA, hook, ledger, AnswerCheck & Phase 6 evaluation
./bench.sh                  # algorithmic benchmarks + SVG chart export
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

See [SECURITY.md](SECURITY.md), [CONTRIBUTING.md](CONTRIBUTING.md), and [NOTICE.md](NOTICE.md) for security boundaries, CLA terms, and pinned font checksums.
