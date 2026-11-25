---
description: Check an AI answer against your notes, so every quote and [file ¶n] citation is shown to be really there.
argument-hint: <answer to check>
---

Run the `water` MCP tool `check_answer` on:

$ARGUMENTS

Then report back in plain words, worst first:

- **Does not match**: a citation whose paragraph says something else (show the file's number next to the answer's).
- **Altered**: a quote that drifted from the file (show the word diff).
- **Not in your files**: quotes or citations that water could not find.
- **Locked**: say only that the file is locked. Never reveal what is in it.
- **Found**: one line with the count is enough.
