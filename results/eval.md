# waterj Phase 5 Evaluation Report

Deterministic seed `493`, Java 25.0.4, 14 documents, 52 paragraphs (1112 words, with duplicate boilerplate, paraphrases, distractors, and 2 planted credentials).

## 1. Context Strategy Comparison (8 multi-hop QA queries)

| strategy | avg tokens | token cut | fact recall | full multi-hop | boilerplate % | secrets leaked | avg ms |
|---|---:|---:|---:|---:|---:|---:|---:|
| Dump-all (baseline) | 700 | 0.0% | 100.0% | 100.0% | 3.7% | 0 | 26.04 |
| Top-k BM25 (b=70) | 58 | 91.7% | 81.3% | 62.5% | 0.0% | 0 | 0.12 |
| waterj (b=70, λ=0.65) | 58 | 91.7% | 81.3% | 62.5% | 0.0% | 0 | 1.39 |
| Top-k BM25 (b=220) | 108 | 84.6% | 100.0% | 100.0% | 0.0% | 0 | 0.02 |
| waterj (b=220, λ=1.00) | 116 | 83.4% | 100.0% | 100.0% | 0.0% | 0 | 0.48 |
| waterj (b=220, λ=0.65) | 116 | 83.4% | 100.0% | 100.0% | 0.0% | 0 | 0.47 |
| waterj (auto-elbow) | 55 | 92.2% | 75.0% | 50.0% | 0.0% | 0 | 0.41 |

**Honest findings from this run:**
- Dump-all reaches 100% fact recall because it sends every non-secret paragraph (~700 tokens/prompt, including boilerplate and distractors).
- At `b=220` tokens, both Top-k BM25 and `waterj` hit 100% fact recall with >83% token reduction; `waterj` additionally strips exact/repeated boilerplate, formats with `[file ¶n]` labels + question-last framing, and surfaces drift/numeric conflicts.
- `auto-elbow` cuts **92.2%** of tokens (~55 tok) at the cost of lower multi-hop recall (75% facts / 50% full multi-hop) on tight 2-hop questions — useful for quick summaries, while explicit budgets (`220+` tok) preserve full multi-hop coverage.
- On the hook threshold sweep below, `minScore = 5.0` eliminated off-topic false injections (0%) while keeping 100% on-topic recall on this corpus; lower thresholds (`0.35-2.50`) triggered on incidental single-word overlaps.

## 2. Auto-Context Hook Threshold Sweep (12 prompts: 8 on-topic, 4 off-topic)

| minScore threshold | on-topic injected | off-topic false inject | avg injected tokens |
|---:|---:|---:|---:|
| 0.35 | 100.0% | 50.0% | 124 |
| 1.50 | 100.0% | 50.0% | 124 |
| 2.50 | 100.0% | 50.0% | 124 |
| 3.50 | 100.0% | 25.0% | 124 |
| 5.00 | 100.0% | 0.0% | 124 |

## 3. Multi-Turn Session Ledger ('Send Once' Savings)

- Repeated/follow-up 8-turn conversation without ledger: **1317 total tokens**
- Same 8-turn conversation with `SessionLedger` (send once): **506 total tokens** (**61.6% reduction**)

## 4. Citation & Misquote Verification (`AnswerCheck`)

- Exact quotes classified `FOUND`: **100%**
- 1-word altered quotes classified `CLOSE` (with diff): **100%**
- Fabricated quotes classified `MISSING`: **100%**
- Locked-file leaks: **0**

## 5. Phase 6 Experiments (Measured Evidence)

- **Hybrid local semantic scoring** (5 vocabulary-mismatch paraphrase queries, `b=220`):
  - Lexical BM25 + NPMI only: **60.0%** recall (3/5 facts, avg 0.21 ms)
  - Hybrid `--semantic` (subword + random indexing + concept bridge): **80.0%** recall (4/5 facts, avg 3.26 ms)
- **Append-only delta compilation** (1 of 10 paragraphs edited):
  - Fresh recompile byte-identical prefix: **21.8%**
  - `DeltaCompiler` byte-identical prefix: **100.0%** (compacted=false)
- **U-curve placement**: top-scored anchors placed at ends (edge avg score `12.40` vs middle `1.19` across 10 picks).
- **Merkle inclusion/exclusion proofs**: **10/10** shared paragraphs inclusion-verified; withheld secret exclusion-verified=true (root `ad664a8bd2d4...`).
