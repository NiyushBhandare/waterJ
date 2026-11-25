# waterj 60-Second Quickstarts

Pick the workflow you actually use every day. Every entry point runs the exact same deterministic Java 21 engine on your local machine.

---

## 1. Install `water` on your PATH (15 seconds)

```zsh
cd /path/to/waterj-v2
./install.sh
echo 'export PATH="$HOME/.local/bin:$PATH"' >> ~/.zshrc && source ~/.zshrc
water config library ~/Notes
```

*(Optional instant ~15 ms cold start with GraalVM: run `./packaging/native-image.sh` to build `dist/water`.)*

---

## 2. Interactive Terminal Workbench (Nordic Live HUD)

Launch the live animated terminal shell from any directory:

```zsh
water
```

- Type any question directly to compile relevant context from your library.
- `/copy` copies the formatted briefing to your clipboard (`pbcopy` / `xclip`).
- `/budget auto` snaps to the Kneedle diminishing-returns elbow.
- `/semantic` turns on hybrid local semantic + BM25 scoring for paraphrased questions.
- `/ask-safely` prepends the `[file ¶n]` citation grounding rule.
- `/check <reply>` verifies quotes and citations in an AI reply against your real files.
- `/animate` pauses or resumes the live flowing water + spectrum HUD.

---

## 3. Claude Code Zero-Paste Setup (Hooks + MCP + SKILL.md)

Inside any project repo:

```zsh
water init-agent
```

What this installs non-destructively (without overwriting your existing settings):
- **`.claude/settings.json`**: `SessionStart` (injects carry-over note) and `UserPromptSubmit` (auto-injects relevant paragraphs, send-once per session, 200 ms fail-safe, *"updated since you saw it"* delta).
- **`.mcp.json`**: Registers the zero-dependency stdio MCP server (`water mcp`) with 7 size-bounded tools (`inspect_corpus`, `get_paragraphs`, `search_phrase`, `check_answer`, `list_briefings`, `compile_briefing`, `verify_ticket`).
- **`SKILL.md`**: Teaches the agent to check `inspect_corpus` first and verify its own quotes with `check_answer`.
- Ends with an **honest first-run preview** on your actual files.

Pause anytime with `water off` (writes `.waterj-off`), inspect what went in with `water why` / `water log`, or remove cleanly with `water uninstall-agent`.

---

## 4. Any Chat App (Claude.ai, ChatGPT, Gemini, Ollama) via Hotkey

### CLI Pipe
```zsh
pbpaste | water ask --ask-safely --format md | pbcopy
```

Add `--seal` to deterministically pseudonymize detected credentials (`<API_KEY_1>`, `<DB_URL_1>`, `<EMAIL_1>`), or `--semantic` for vocabulary-mismatch queries.

### Raycast Script Command
1. Open **Raycast Settings → Extensions → Script Commands → Add Directories**.
2. Point Raycast at `packaging/raycast/`.
3. Assign a global hotkey (for example `⌘⇧W`) to **Water: Compile Context from Clipboard**.
4. Copy any question → hit your hotkey → paste the compiled, cited briefing into any chat box.

### macOS Shortcuts
1. Create a new Shortcut with **Get Clipboard** → **Run Shell Script** (`/Users/<you>/.local/bin/water ask --ask-safely --format md`, Input: Shortcut Input) → **Copy to Clipboard**.
2. Assign a global keyboard shortcut in Shortcut Details.

---

## 5. Local Web Workbench & Obsidian Vault

```zsh
water ui --vault ~/Documents/MyVault
```

- Opens strictly on loopback (`http://127.0.0.1:18015`) with per-session token auth and strict CSP (`script-src 'self'`).
- Watches your Obsidian vault every 2 seconds and writes only inside `Water/` (`converted/`, `contexts/`, `backups/`).
- Supports live **Budget** slider with Auto-Elbow, **Seal secrets** + **Unseal reply**, **Check an AI reply** (exact `FOUND` + approximate `CLOSE` Myers word diff + `MISSING`), **Drafts & versions** (MinHash drift + numeric conflict cards), and **Compare with last** (Context Time Machine).

---

## 6. Rules Linter & Cryptographic Proofs

```zsh
water lint-rules .
water prove "glaciers.txt ¶2" ./samples --question "how do glaciers form valleys?"
water check reply.txt
```
