# Security Policy

## Local-Only Threat Model

waterj is designed to run **strictly on your local machine** and never sends your files to any remote server:

- **HTTP workbench (`water ui`):** Binds strictly to `127.0.0.1`, validates the `Host` header, blocks cross-origin requests, requires a per-session random bearer token, and sends strict security headers (`Content-Security-Policy: default-src 'none'; script-src 'self'; ...`, `X-Content-Type-Options: nosniff`, `X-Frame-Options: DENY`).
- **Optional local Ollama bridges (`--embed-model`, `--ollama`):** Hard-reject any URI whose host is not loopback (`127.0.0.1`, `localhost`, or `::1`) and fail closed within 1.5 s.
- **Filesystem safety:** `Vault`, `SessionStore`, `BriefingStore`, `SessionLedger`, and `Config` refuse symlinks (`NOFOLLOW_LINKS`), validate canonical paths to prevent traversal, and create private state directories with `0700` permissions on POSIX systems.
- **Secret handling:** Detected credentials (`Sensitive.java`: API keys, PEM blocks, JWTs, bearer tokens, database URLs with credentials, Luhn-valid card numbers, high-entropy `.env` values) are held back from compiled contexts by default, masked in search/check snippets, or deterministically pseudonymized in RAM only (`--seal` / `Pseudonymizer.java`). Raw secret values are never written to audit logs, lint output, or tickets.
- **Hidden-text firewall (`HiddenText.java`):** Surfaces zero-width/bidi characters, white-on-white/tiny/off-page PDF text, and hidden HTML elements as advisory warnings without silently mutating user files.

## Honest Security Boundaries (What waterj Does NOT Claim)

- waterj **seals or holds back the secrets it detects** — it is **not** a "zero-leak" guarantee against arbitrary novel credential formats or secrets paraphrased in prose.
- Advisory hidden-text warnings flag suspicious patterns and invisible styling — they do **not** guarantee immunity against prompt injection inside ordinary visible text.
- Ed25519 receipts (`Ticket`) and Merkle proofs (`MerkleTree`) prove cryptographic integrity of what was or wasn't included under a given signing key/root — they do not control what a third-party AI provider does after you paste text into it.

## Reporting a Vulnerability

If you discover a security bug (for example: host-header bypass, path traversal, symlink escape, secret leakage in logs/HTTP responses, or parser DoS):

1. **Do not** open a public issue with exploit details.
2. Report privately via GitHub Security Advisories (or contact the maintainer directly) with reproduction steps and affected commit hash.
3. Expect an acknowledgement within 72 hours and a coordinated fix with a regression test in `./build.sh` and `./mutants.py`.
