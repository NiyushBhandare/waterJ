#!/usr/bin/env python3
"""Refuse invisible characters in source files.

Bidi overrides, zero-width characters and stray control characters can make code read
differently from how it compiles (the "Trojan Source" attack, CVE-2021-42574). Anything
invisible must be written as a visible \\uXXXX escape instead.
"""
import pathlib, sys, unicodedata

SUFFIXES = {".java", ".js", ".css", ".html", ".sh", ".py", ".md", ".yml"}
bad = []
for path in sorted(pathlib.Path(".").rglob("*")):
    if path.suffix not in SUFFIXES or "out" in path.parts or ".git" in path.parts:
        continue
    for line_no, line in enumerate(path.read_text(encoding="utf-8").splitlines(), 1):
        for ch in line:
            if ch == "\t":
                continue
            if unicodedata.category(ch) in ("Cc", "Cf", "Mn", "Me", "Zl", "Zp") or ord(ch) == 0xA0:
                bad.append(f"{path}:{line_no}: U+{ord(ch):04X} {unicodedata.name(ch, 'unnamed')}")
if bad:
    print("Invisible characters found in source:\n  " + "\n  ".join(bad))
    sys.exit(1)
