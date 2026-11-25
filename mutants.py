#!/usr/bin/env python3
"""Mutation check: plant one realistic bug at a time, run the suite, expect a failure.

A test suite that still passes on broken code proves nothing. Each entry below swaps one piece
of source text for a broken version. If ./build.sh still succeeds, the mutant "survived" and the
tests have a gap. Standard library only.
"""
import pathlib, shutil, subprocess, sys, tempfile

ROOT = pathlib.Path(__file__).resolve().parent
J = "src/main/java/water/"

# (file, original text, broken text, what the bug is). ALL means replace every occurrence.
ALL = object()
MUTANTS = [
    ("index/SuffixArray.java", "return i + k < n ? rank[i + k] : -1;", "return i + k < n ? rank[i + k] : 0;",
     "empty second key ranks like a real symbol"),
    ("index/SuffixArray.java", "if (h > 0) h--;", "h = 0;",
     "Kasai restarts h (right answer, O(n^2) time)"),
    ("index/SuffixIndex.java", " || (r + 1 < n && lcp[r + 1] >= minLength)", "",
     "repeat check looks at one neighbour only"),
    ("index/SuffixIndex.java", "if (pos + i >= n) return -1;", "if (pos + i >= n) return 1;",
     "search sorts a short suffix as larger"),
    ("index/SuffixIndex.java", "later[sa[t]] = sa[t] != first;", "later[sa[t]] = true;",
     "redundant: the first copy is dropped too"),
    ("index/Corpus.java", "text[pos++] = -1 - d;", "text[pos++] = -1;",
     "all documents share one separator"),
    ("index/Trie.java", "return a.isSubtree() ? -1 : 1;", "return a.isSubtree() ? 1 : -1;",
     "trie emits a word before opening tied subtrees"),
    ("index/Trie.java", "for (Node n : path) n.best = Math.max(n.best, node.count);", "node.best = Math.max(node.best, node.count);",
     "trie bound not pushed up to ancestors"),
    ("clean/SipHash.java", "rotateLeft(v1, 13)", "rotateLeft(v1, 12)",
     "wrong SipHash rotation constant"),
    ("clean/BloomFilter.java", "h1 + i * h2", "h1 + h2",
     "add() sets one bit position k times"),
    ("clean/ParagraphDedup.java", "stats.falsePositives++;", "return new Result(Verdict.DUPLICATE, 0);",
     "Bloom 'maybe' trusted without confirming"),
    ("compile/Coverage.java", "return single.covered() > greedy.covered() ? single : greedy;", "return greedy;",
     "no best-single comparison (guarantee lost)"),
    ("compile/Coverage.java", "if (cost[e.set] > remaining) continue;", "if (cost[e.set] > remaining) break;",
     "greedy stops at the first set that does not fit"),
    ("compile/Coverage.java", "if (e.round != round) {", "if (false) {",
     "stale gains trusted (not lazy, just wrong)"),
    ("compile/English.java", "return singular(base);", "return base;",
     "plurals are separate topics"),
    ("compile/English.java", "if (STOPWORDS.contains(word)) return null;", "",
     "contractions like let's count as topics"),
    ("ingest/Tokenizer.java", "if (!isWordPart(cp) && !innerApostrophe) break;", "if (!Character.isLetterOrDigit(cp) && !innerApostrophe) break;",
     "combining accents split words"),
    ("ingest/Tokenizer.java", "return cp == '\\'' || cp == 0x2019;", "return false;",
     "apostrophes split words (don t)"),
    ("ingest/Document.java", "CodingErrorAction.REPORT", "CodingErrorAction.REPLACE", ALL,
     "malformed UTF-8 silently replaced"),
    ("Workspace.java", "return vocabulary.lookup(word);", "return vocabulary.intern(word);",
     "queries grow the vocabulary"),
    ("Workspace.java", "if (utf8.length > MAX_DOCUMENT_BYTES) throw", "if (false) throw",
     "document size limit not enforced"),
    ("Workspace.java", "if (!entries.get(i).locked) open.add(docs.get(i));", "open.add(docs.get(i));",
     "locked documents are compiled and shared"),
    ("Workspace.java", "if (!includeSecrets && d.findings(Level.SECRET, p.start(), p.end()) > 0) {", "if (false) {",
     "paragraphs with credentials are shared"),
    ("Workspace.java", "weight[topics + i] = (long) n * Math.max(1, Math.round(1000 * score[candidates.get(i)] / top));", "weight[topics + i] = 0;",
     "relevance to the purpose carries no weight"),
    ("Workspace.java", "vocabulary = new Vocabulary();          // rebuilt", "//",
     "a removed document's words linger"),
    ("ingest/Document.java", "Character.getType(cp) != Character.FORMAT && ", "",
     "direction-override characters survive in labels"),
    ("clean/Sensitive.java", "if (luhn(m.group())) ", "",
     "any long digit run is called a card number"),
    ("clean/Sensitive.java", "(?<![A-Za-z0-9._%+-])", "",
     "email scan retries from every position (slow on hostile input)"),
    ("seal/Ticket.java", "if (!Signer.verify(publicKey, payload, signature))", "if (false)",
     "ticket signatures are not checked"),
    ("seal/Ticket.java", "if (!canonicalForm.encodeToString(payload).equals(parts[0]) || !canonicalForm.encodeToString(publicKey).equals(parts[1])", "if (false",
     "look-alike ticket spellings accepted"),
    ("seal/Ticket.java", 'sha256(canonical(text == null ? "" : text))', "t.textSha256",
     "any text matches any ticket"),
    ("seal/Signer.java", "if (!others.isEmpty()) throw", "if (false) throw",
     "a key file other users can read is accepted"),
    ("api/Server.java", 'flag(q, "secrets", false)', "true",
     "credentials are always included over HTTP"),
    ("api/Server.java", 'if (report.picks().isEmpty()) throw new Refusal(400, "nothing to share: no paragraph fits these settings");', "",
     "an empty share gets a signed ticket"),
    ("Workspace.java", "if (f.level() != Level.SECRET) continue;\n            for (int i", "if (true) continue;\n            for (int i",
     "search results show credentials"),
    ("compile/Relevance.java", "if (c < minTogether || c == n) continue;", "if (c == n) continue;",
     "one shared paragraph counts as a relationship"),
    ("compile/Relevance.java", "double norm = K1 * (1 - B + B * length[p] / avgLength), score = 0;", "double norm = K1, score = 0;",
     "BM25 ignores paragraph length"),
    ("compile/Relevance.java", "return Math.log(1 + (size() - df[t] + 0.5) / (df[t] + 0.5));", "return 1;",
     "BM25 treats rare and common words alike"),
    ("compile/Relevance.java", "if (df[t] >= 2 && df[t] < n) out.add", "if (df[t] >= 1) out.add",
     "one-off words and everywhere-words become themes"),
    ("Workspace.java", "allWeights[query.length + i] = 0.5 * learned.get(i).npmi();", "allWeights[query.length + i] = 1;",
     "related words count as much as the purpose's own"),
    ("Workspace.java", "if (!focused || score[i] > 0 || pinned.get(i)) candidates.add(i);", "candidates.add(i);",
     "off-topic paragraphs become candidates"),
    ("api/Json.java", "c == '<' || c == '>' || c == '&' || ", "",
     "JSON leaves < > & unescaped"),
    ("api/Server.java", "if (host == null || !hosts.contains(host)) throw", "if (host == null) throw",
     "any Host header accepted (DNS rebinding)"),
    ("api/Server.java", "if (origin != null && !origins.contains(origin)) throw", "if (false) throw",
     "Origin not checked"),
    ("api/Server.java", "if (given == null || !MessageDigest.isEqual(token, given.getBytes(StandardCharsets.US_ASCII)))", "if (given == null)",
     "any token accepted"),
    ("api/Server.java", "|| Integer.parseInt(declared) > max)) throw", ")) throw",
     "declared upload size not checked"),
    ("api/Server.java", "new byte[] {127, 0, 0, 1}", "new byte[] {0, 0, 0, 0}",
     "listens on every network interface"),
    ("api/Server.java", 'h.set("Content-Security-Policy", CSP);', "",
     "no Content-Security-Policy"),
    # ---- diff, pins, sandbox, converters, vault ----
    ("compile/Diff.java", "while (x < n && y < m && a[aLo + x] == b[bLo + y]) { x++; y++; }", "if (x < n && y < m && a[aLo + x] == b[bLo + y]) { x++; y++; }",
     "diff: the snake stops after one step (not minimal)"),
    ("compile/Diff.java", "boolean down = k == -d || (k != d && at(prev, d, k - 1) < at(prev, d, k + 1));", "boolean down = k == -d;",
     "diff: backtracking picks the wrong neighbour"),
    ("compile/Diff.java", "while (suf < n - pre && suf < m - pre", "while (suf < n && suf < m",
     "diff: the common suffix overlaps the prefix"),
    ("compile/Coverage.java", "for (int el : sets[f]) { forcedCovered += residual[el]; residual[el] = 0; }", "for (int el : sets[f]) { forcedCovered += residual[el]; }",
     "pins: what a pin covers is counted again for the rest"),
    ("compile/Coverage.java", "long residualBudget = Math.max(0, budget - forcedCost);", "long residualBudget = budget;",
     "pins: pinned paragraphs do not use up the size limit"),
    ("Workspace.java", "if (!focused || score[i] > 0 || pinned.get(i))", "if (!focused || score[i] > 0)",
     "sandbox: a pinned off-topic paragraph is left out"),
    ("Workspace.java", 'if ("drop".equals(mark)) { fateOf.put(key(k), "dropped"); continue; }', "",
     "sandbox: drops are ignored"),
    ("Workspace.java", "if (!includeSecrets && d.findings(Level.SECRET, p.start(), p.end()) > 0) {",
     "if (!includeSecrets && marks.get(d.text().substring(p.start(), p.end())) == null && d.findings(Level.SECRET, p.start(), p.end()) > 0) {",
     "sandbox: a pin lets a credential out"),
    ("Workspace.java", "else e.stale = true;", "else dropEdit(e);",
     "sandbox: a changed note silently discards your edit"),
    ("convert/Pdf.java", "if (o instanceof Keyword) { pos = at; return list; }", "",
     "pdf: an unclosed [ swallows the rest of the page"),
    ("convert/Pdf.java", "if (out.size() > MAX_STREAM_BYTES || decoded + out.size() > MAX_DECODED_BYTES)", "if (decoded + out.size() > MAX_DECODED_BYTES)",
     "pdf: no per-stream cap on decompression"),
    ("convert/PdfText.java", "gap > size * 0.17", "gap > size * 0.5",
     "pdf: spaces only at very wide gaps"),
    ("convert/PdfFont.java", "+ (int) (code - from);", "+ 0;",
     "pdf: ToUnicode ranges do not count up"),
    ("convert/Zip.java", "if (size > MAX_ENTRY_BYTES || total > MAX_TOTAL_BYTES)", "if (false)",
     "zip: a bomb is inflated in full"),
    ("convert/Xml.java", "FACTORY.setProperty(XMLInputFactory.SUPPORT_DTD, false);", "FACTORY.setProperty(XMLInputFactory.SUPPORT_DTD, true);",
     "xml: DTD entities are expanded"),
    ("vault/Vault.java", "if (!sha256(current).equals(a.baseSha256())) {", "if (false) {",
     "vault: applying an edit overwrites newer words"),
    ("vault/Vault.java", "boolean ours = dir.getParent().equals(root) && name.equals(FOLDER);", "boolean ours = false;",
     "vault: Water reads its own output back in"),
    ("compile/AnswerCheck.java", "if (locked[docId]) {", "if (false) {",
     "answer check: reveals citations inside locked files"),
    ("compile/AnswerCheck.java", "Tokens q = Tokenizer.tokenize(rc.raw, vocabulary::lookup);", "Tokens q = Tokenizer.tokenize(rc.raw, vocabulary::intern);",
     "answer check: checking a reply grows the vocabulary"),
    ("compile/AnswerCheck.java", "if (q.size() < MIN_QUOTE_WORDS) return null;", "if (false) return null;",
     "answer check: short trivial quotes are checked"),
    ("index/RadixTrie.java", "mid.best = child.best;", "mid.best = 0;",
     "radix trie: split node loses child max-count bound"),
    ("index/RadixTrie.java", "if (common < child.edge.length()) return null;", "if (false) return null;",
     "radix trie: prefix diverging mid-edge still matches"),
    ("compile/Coverage.java", "if (r.covered() > best.covered()) best = r;", "if (false) best = r;",
     "precise coverage: 3-set seeded greedy results ignored"),
    ("compile/AnswerCheck.java", "Claim close = findCloseMatch(rc, q.ids(), docs, locked, masker);", "Claim close = null;",
     "answer check close: altered misquotes are not caught"),
    ("compile/QueryScope.java", "for (String ref : exclude) if (matches(docName, ref)) return false;", "",
     "query scope: -@file exclude directive ignored"),
    ("api/Json.java", "if (depth > maxDepth) throw new ParseException(\"JSON nesting exceeds depth \" + maxDepth);", "", ALL,
     "json parse: nesting depth bound not enforced"),
    ("agent/HookHandler.java", "if (st == SessionLedger.Status.SEEN) {", "if (false) {",
     "hook handler: send-once ledger ignored"),
    ("lint/RulesLinter.java", "if (!Files.exists(resolved, LinkOption.NOFOLLOW_LINKS)) {", "if (false) {",
     "rules linter: dead file paths not flagged"),
    ("clean/HiddenText.java", "if (isZeroWidth(c, i)) {", "if (false) {",
     "hidden text: zero-width characters not flagged"),
    ("clean/Pseudonymizer.java", "if (original != null) {", "if (false) {",
     "pseudonymizer: unseal fails to restore sealed placeholders"),
    ("clean/NumericConflict.java", "else if (prev.doc() != c.doc() && !prev.value().equals(c.value())) {", "else if (false) {",
     "numeric conflict: disagreeing numbers across files ignored"),
    ("clean/SemanticScorer.java", "if (posCos >= MIN_COSINE_ADMIT) {", "if (false) {",
     "phase6 semantic: pure paraphrase candidates never admitted"),
    ("clean/OllamaEmbedder.java", "if (!isLoopbackHost(host)) {", "if (false) {",
     "phase6 ollama: non-loopback embedding host allowed"),
    ("compile/DeltaCompiler.java", "if (churn > ratio && newPatchOps > 0) {", "if (false) {",
     "phase6 delta: high churn never triggers compaction"),
    ("seal/MerkleTree.java", "&& pred.index() + 1 == succ.index()", "&& pred.index() < succ.index()",
     "phase6 merkle: non-adjacent neighbors forge exclusion proof"),
]


def main():
    # Optional arguments pick mutants by words in their description: ./mutants.py credential
    only = [a.lower() for a in sys.argv[1:]]
    chosen = [m for m in MUTANTS if not only or any(a in m[-1].lower() for a in only)]
    survived = 0
    for file, original, broken, *rest in chosen:
        everywhere, what = (rest[0] is ALL), rest[-1]
        with tempfile.TemporaryDirectory() as tmp:
            copy = pathlib.Path(tmp) / "water"
            shutil.copytree(ROOT, copy, ignore=shutil.ignore_patterns("out", ".git", "results"))
            target = copy / J / file
            source = target.read_text(encoding="utf-8")
            if original not in source:
                print(f"  ??        {what} (text not found in {file}: update this script)")
                survived += 1
                continue
            target.write_text(source.replace(original, broken, -1 if everywhere else 1), encoding="utf-8")
            try:
                passed = subprocess.run(["./build.sh"], cwd=copy, capture_output=True, timeout=900).returncode == 0
            except subprocess.TimeoutExpired:
                passed = False                      # a hang is a failure too
        print(f"  {'SURVIVED' if passed else 'caught  '}  {what}", flush=True)
        survived += passed
    print(f"\n{len(chosen) - survived} of {len(chosen)} mutants caught")
    sys.exit(1 if survived else 0)


if __name__ == "__main__":
    main()
