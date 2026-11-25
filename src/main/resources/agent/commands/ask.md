---
description: Answer from your own notes, with every claim cited as [file ¶n] and checked before you see it.
argument-hint: <question>
---

Answer `$ARGUMENTS` from the person's water library, and only from it.

1. Call the `water` MCP tool `get_paragraphs` with `question: "$ARGUMENTS"`, `askSafely: true` and `format: "xml"`.
2. Write the answer from those paragraphs alone. Cite each claim as `[file ¶n]`, exactly as water labels it.
3. If two paragraphs disagree (a price, a limit, a date), say so and name both. Prefer the newer draft, and say that you did.
4. Before replying, run `check_answer` on your draft. Fix anything not marked `FOUND`:
   - `CLOSE` on a quote: the wording drifted. Quote the file exactly.
   - `CLOSE` on a citation: the cited paragraph does not say what your sentence says, usually a number. Use the number the file has.
   - `MISSING` or `LOCKED`: take it out.
5. If the notes do not answer the question, say that plainly. Do not fill the gap.
