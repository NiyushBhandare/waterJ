---
description: Check CLAUDE.md, AGENTS.md and other agent rules for dead paths, leaked secrets, clashing numbers and buried rules.
argument-hint: [path]
---

Run `water lint-rules $ARGUMENTS` (the project root if no path is given).

For each finding give the file, the line, what is wrong, and the exact fix. Group them by file. If it comes back clean, say so in one line.
