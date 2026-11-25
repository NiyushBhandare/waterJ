---
name: water
description: Local, deterministic context compiler and citation verifier. Use water MCP tools to inspect a document library, list conflicts/secrets, pull public https:// docs locally, compile evidence dossiers, fetch only relevant paragraphs within a token budget, and verify every quote and [file ¶n] citation before replying.
---

# Using water

When answering questions grounded in the user's local notes, docs, PDFs, or repository:

1. **Inspect before reading everything.** Call `inspect_corpus` first to get a compact (~150-token) table of contents, or `list_conflicts` to see clashing numbers, conflicting drafts, held-back secrets, and hidden text.
2. **Fetch only the paragraphs you need.** Call `get_paragraphs` with a focused question and token budget (or specific `[file ¶n]` labels), `compile_dossier` for a full claims/bounds/Merkle dossier, or `search_phrase` for exact lookups. Do not dump entire files when a few paragraphs suffice.
3. **Pull online sources locally when asked.** Call `fetch_url` with a public `https://` URL (arXiv, GitHub, PDF, webpage) so water downloads, cleans, and indexes it strictly on this machine before you cite it.
4. **Cite every factual claim as `[file ¶n]`.** Use the exact filename and 1-based paragraph number returned by water.
5. **Verify your draft before replying.** Call `check_answer` on your draft answer before sending it to the user:
   - Fix any quote marked `CLOSE` (altered wording) so it matches the source verbatim.
   - A citation marked `CLOSE` means the cited paragraph does not say what your sentence says (usually a number). Use the file's number.
   - Remove or correct any quote or citation marked `MISSING` or `LOCKED`.
   - If the answer is not in the provided paragraphs, state that plainly instead of guessing.
6. **When water says its sources disagree** (a `waterj note` under the paragraphs it added), tell the person which value you used and why. Prefer the newer draft.
