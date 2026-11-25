package water.bench;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.Set;
import java.util.function.Supplier;
import water.clean.BloomFilter;
import water.clean.MinHash;
import water.clean.SipHash;
import water.compile.Coverage;
import water.compile.Diff;
import water.index.RadixTrie;
import water.index.SuffixArray;
import water.index.SuffixIndex;
import water.index.Trie;

/**
 * Benchmarks at three or more sizes, each against a baseline, plus a scaling check.
 *
 * <p>Method: fixed seeds, warm-up runs discarded, median of the timed runs reported.
 * A hand-rolled harness, not JMH, so treat numbers as indicative to about 10%.
 * Every result is checked against the baseline's answer so we never time a wrong program.
 */
public final class Bench {

    private static final int WARMUP = 2, RUNS = 5;
    private static final StringBuilder csv = new StringBuilder("experiment,input,n,method,median_ms\n");

    public static void main(String[] args) {
        System.out.printf("Java %s, %d cores, max heap %d MB%n%n", System.getProperty("java.version"),
                Runtime.getRuntime().availableProcessors(), Runtime.getRuntime().maxMemory() >> 20);
        suffixArrayConstruction();
        lcpConstruction();
        phraseSearch();
        bloomVersusHashSet();
        minHashLsh();
        trieAutocomplete();
        radixTrieVsTrie();
        coverageSpeed();
        coverageQuality();
        preciseCoverage();
        diffSpeed();
        pdfConversion();
        System.out.println("\nCSV\n" + csv);
    }

    /** Prefix doubling vs comparison-sorting suffixes, on random text and on the worst case a^n. */
    static void suffixArrayConstruction() {
        System.out.println("## Suffix array construction (median ms)");
        System.out.println("| input | n | prefix doubling | naive sort | ratio |");
        System.out.println("|---|---:|---:|---:|---:|");
        for (String input : new String[] {"random-26", "a^n"}) {
            int[] sizes = input.equals("a^n") ? new int[] {2_000, 8_000, 32_000, 1_000_000, 4_000_000}
                                              : new int[] {10_000, 100_000, 1_000_000, 4_000_000};
            for (int n : sizes) {
                int[] s = input.equals("a^n") ? new int[n] : random(n, 26, 1);
                double fast = time("sa", input, n, "prefix-doubling", () -> SuffixArray.build(s));
                boolean naiveFeasible = input.equals("a^n") ? n <= 32_000 : n <= 1_000_000;
                if (naiveFeasible) {
                    if (!Arrays.equals(SuffixArray.build(s), naiveSuffixArray(s))) throw new AssertionError("mismatch");
                    double slow = time("sa", input, n, "naive-sort", () -> naiveSuffixArray(s));
                    row(input, n, fast, slow);
                } else {
                    System.out.printf(Locale.ROOT, "| %s | %,d | %.1f | (skipped: too slow) | |%n", input, n, fast);
                }
            }
        }
        System.out.println();
    }

    /**
     * Kasai is O(n): doubling n should roughly double the time. This is the check that catches
     * a complexity bug that correctness tests cannot (the output stays right, it just gets slow).
     */
    static void lcpConstruction() {
        System.out.println("## LCP (Kasai) scaling on a^n, the input that exposes quadratic behaviour");
        System.out.println("| n | median ms | time(n)/time(n/2) |");
        System.out.println("|---:|---:|---:|");
        double prev = -1;
        for (int n : new int[] {500_000, 1_000_000, 2_000_000, 4_000_000}) {
            int[] s = new int[n];
            int[] sa = SuffixArray.build(s);
            double t = time("lcp", "a^n", n, "kasai", () -> SuffixArray.lcp(s, sa));
            System.out.printf(Locale.ROOT, "| %,d | %.1f | %s |%n", n, t, prev < 0 ? "" : String.format(Locale.ROOT, "%.2f", t / prev));
            if (prev > 0 && t / prev > 3.0) System.out.println("**WARNING: growth faster than linear**");
            prev = t;
        }
        System.out.println();
    }

    /** 200 phrase lookups: suffix-array binary search vs a KMP scan of the whole text per query. */
    static void phraseSearch() {
        System.out.println("## Phrase search, 200 queries of length 8 (median ms for all queries)");
        System.out.println("| n | suffix array | KMP scan | speedup |");
        System.out.println("|---:|---:|---:|---:|");
        for (int n : new int[] {100_000, 1_000_000, 4_000_000}) {
            int[] s = random(n, 4, 2);                       // small alphabet: plenty of hits
            SuffixIndex idx = new SuffixIndex(s);
            Random rng = new Random(3);
            int[][] queries = new int[200][];
            for (int q = 0; q < queries.length; q++) {
                int at = rng.nextInt(n - 8);
                queries[q] = Arrays.copyOfRange(s, at, at + 8);
            }
            long want = 0, got = 0;
            for (int[] q : queries) { want += kmpCount(s, q); got += idx.count(q); }
            if (want != got) throw new AssertionError("search mismatch");
            double fast = time("search", "random-4", n, "suffix-array", () -> { long c = 0; for (int[] q : queries) c += idx.count(q); return c; });
            double slow = time("search", "random-4", n, "kmp-scan", () -> { long c = 0; for (int[] q : queries) c += kmpCount(s, q); return c; });
            System.out.printf(Locale.ROOT, "| %,d | %.2f | %.1f | %.0fx |%n", n, fast, slow, slow / fast);
        }
        System.out.println();
    }

    /** Membership: Bloom (1% target) vs HashSet<Long>. Memory for HashSet is a heap delta, approximate. */
    static void bloomVersusHashSet() {
        System.out.println("## Bloom filter (p = 1%) vs HashSet");
        System.out.println("| n | bloom bytes | hashset bytes (approx) | memory ratio | measured FPR | theory FPR |");
        System.out.println("|---:|---:|---:|---:|---:|---:|");
        for (int n : new int[] {10_000, 100_000, 1_000_000}) {
            long bits = BloomFilter.optimalBits(n, 0.01);
            BloomFilter f = new BloomFilter(bits, BloomFilter.optimalHashes(n, bits), new SipHash.Key(1, 2), new SipHash.Key(3, 4));
            for (long i = 0; i < n; i++) f.add(item(i));
            long fp = 0, probes = 1_000_000;
            for (long i = n; i < n + probes; i++) if (f.mightContain(item(i))) fp++;

            long hashBytes = heapCost(() -> { Set<Long> set = new HashSet<>(); for (long i = 0; i < n; i++) set.add(i); return set; });
            System.out.printf(Locale.ROOT, "| %,d | %,d | %,d | %.1fx | %.4f | %.4f |%n", n, f.memoryBytes(), hashBytes,
                    (double) hashBytes / f.memoryBytes(), (double) fp / probes, f.theoreticalFalsePositiveRate());
            csv.append(String.format(Locale.ROOT, "bloom-memory,longs,%d,bloom,%d%nbloom-memory,longs,%d,hashset,%d%n", n, f.memoryBytes(), n, hashBytes));
        }
        System.out.println();
    }

    /** Near-duplicate discovery: MinHash + LSH banding (exact confirmed) vs O(P^2) pairwise exact Jaccard. */
    static void minHashLsh() {
        System.out.println("## Near-duplicate detection: MinHash + LSH vs pairwise exact Jaccard (median ms)");
        System.out.println("| paragraphs | MinHash LSH | pairwise exact | speedup | pairs found |");
        System.out.println("|---:|---:|---:|---:|---:|");
        for (int n : new int[] {500, 2_000, 6_000}) {
            Random rng = new Random(17);
            List<int[]> docs = new ArrayList<>(n);
            // 95% unique paragraphs + 5% lightly-edited near-duplicate drafts (1-2 words changed out of 36).
            int bases = (int) (n * 0.95);
            for (int i = 0; i < bases; i++) {
                int[] p = new int[36];
                for (int t = 0; t < 36; t++) p[t] = i * 50 + rng.nextInt(35);
                docs.add(p);
            }
            while (docs.size() < n) {
                int[] src = docs.get(rng.nextInt(bases)).clone();
                src[10] = 9_000_000 + docs.size();
                if ((docs.size() & 1) == 0) src[24] = 8_000_000 + docs.size();
                docs.add(src);
            }
            MinHash mh = MinHash.deterministic(31L, 37L);
            MinHash.Result check = mh.findPairs(docs, 0.65);
            long brute = pairwiseJaccardCount(docs, mh, 0.65);
            if (check.matches().size() > brute) throw new AssertionError("MinHash reported false positive");
            double fast = time("minhash", "near-dups", n, "minhash-lsh", () -> mh.findPairs(docs, 0.65).matches().size());
            double slow = time("minhash", "near-dups", n, "pairwise-exact", () -> pairwiseJaccardCount(docs, mh, 0.65));
            System.out.printf(Locale.ROOT, "| %,d | %.1f | %.1f | %.1fx | %,d / %,d |%n",
                    n, fast, slow, slow / fast, check.matches().size(), brute);
        }
        System.out.println();
    }

    private static long pairwiseJaccardCount(List<int[]> docs, MinHash mh, double minJaccard) {
        long[][] shingles = new long[docs.size()][];
        for (int i = 0; i < docs.size(); i++) shingles[i] = mh.signature(docs.get(i)).shingles();
        long count = 0;
        for (int i = 0; i < shingles.length; i++) {
            for (int j = i + 1; j < shingles.length; j++) {
                if (MinHash.exactJaccard(shingles[i], shingles[j]) >= minJaccard) count++;
            }
        }
        return count;
    }

    /** Top-10 completions for 1,000 two-letter prefixes: best-first trie vs filtering every word. */
    static void trieAutocomplete() {
        System.out.println("## Autocomplete, 1,000 prefix queries, top 10 (median ms for all queries)");
        System.out.println("| words | trie (best-first) | scan + sort | speedup |");
        System.out.println("|---:|---:|---:|---:|");
        for (int n : new int[] {10_000, 100_000, 1_000_000}) {
            Random rng = new Random(5);
            Set<String> seen = new HashSet<>();
            List<String> words = new ArrayList<>();
            List<Integer> counts = new ArrayList<>();
            Trie trie = new Trie();
            while (words.size() < n) {
                StringBuilder sb = new StringBuilder();
                for (int i = 3 + rng.nextInt(8); i > 0; i--) sb.append((char) ('a' + rng.nextInt(26)));
                String w = sb.toString();
                if (!seen.add(w)) continue;
                int c = 1 + 1000 / (1 + rng.nextInt(1000));      // skewed, like real word counts
                words.add(w); counts.add(c); trie.add(w, c);
            }
            String[] prefixes = new String[1000];
            for (int i = 0; i < prefixes.length; i++) prefixes[i] = "" + (char) ('a' + rng.nextInt(26)) + (char) ('a' + rng.nextInt(26));
            for (String p : prefixes) if (!trie.top(p, 10).equals(scanTop(words, counts, p, 10))) throw new AssertionError("trie mismatch");
            double fast = time("autocomplete", "random-words", n, "trie", () -> { int c = 0; for (String p : prefixes) c += trie.top(p, 10).size(); return c; });
            double slow = time("autocomplete", "random-words", n, "scan-sort", () -> { int c = 0; for (String p : prefixes) c += scanTop(words, counts, p, 10).size(); return c; });
            System.out.printf(Locale.ROOT, "| %,d | %.2f | %.1f | %.0fx |%n", n, fast, slow, slow / fast);
        }
        System.out.println();
    }

    /** Compressed RadixTrie vs plain Trie: node count, heap memory, and top-10 query time. */
    static void radixTrieVsTrie() {
        System.out.println("## Autocomplete compression: RadixTrie vs plain Trie");
        System.out.println("| words | radix nodes | radix bytes | trie bytes | memory saved | radix ms | trie ms |");
        System.out.println("|---:|---:|---:|---:|---:|---:|---:|");
        for (int n : new int[] {10_000, 100_000, 500_000}) {
            Random rng = new Random(493L);
            Set<String> seen = new HashSet<>();
            List<String> words = new ArrayList<>(n);
            int[] counts = new int[n];
            while (words.size() < n) {
                StringBuilder sb = new StringBuilder();
                for (int i = 5 + rng.nextInt(10); i > 0; i--) sb.append((char) ('a' + rng.nextInt(26)));
                String w = sb.toString();
                if (seen.add(w)) { counts[words.size()] = 1 + 1000 / (1 + rng.nextInt(1000)); words.add(w); }
            }
            RadixTrie[] rtRef = new RadixTrie[1];
            long radixBytes = heapCost(() -> {
                RadixTrie rt = new RadixTrie();
                for (int i = 0; i < n; i++) rt.add(words.get(i), counts[i]);
                rtRef[0] = rt;
                return rt;
            });
            Trie[] tRef = new Trie[1];
            long trieBytes = heapCost(() -> {
                Trie t = new Trie();
                for (int i = 0; i < n; i++) t.add(words.get(i), counts[i]);
                tRef[0] = t;
                return t;
            });
            String[] prefixes = new String[1000];
            for (int i = 0; i < prefixes.length; i++) prefixes[i] = "" + (char) ('a' + rng.nextInt(26)) + (char) ('a' + rng.nextInt(26));
            for (String p : prefixes) if (!rtRef[0].top(p, 10).equals(tRef[0].top(p, 10))) throw new AssertionError("radix mismatch");
            double rMs = time("radix-trie", "random-words", n, "radix-trie", () -> { int c = 0; for (String p : prefixes) c += rtRef[0].top(p, 10).size(); return c; });
            double tMs = time("radix-trie", "random-words", n, "plain-trie", () -> { int c = 0; for (String p : prefixes) c += tRef[0].top(p, 10).size(); return c; });
            double ratio = radixBytes > 0 ? (double) trieBytes / radixBytes : 1.0;
            System.out.printf(Locale.ROOT, "| %,d | %,d | %,d | %,d | %.2fx | %.2f | %.2f |%n",
                    n, rtRef[0].nodeCount(), radixBytes, trieBytes, ratio, rMs, tMs);
        }
        System.out.println();
    }

    /** Lazy greedy vs recomputing every gain every round. Both must cover exactly the same weight. */
    static void coverageSpeed() {
        System.out.println("## Budgeted coverage: lazy greedy vs plain greedy (median ms)");
        System.out.println("| passages | lazy | plain | speedup | picks |");
        System.out.println("|---:|---:|---:|---:|---:|");
        for (int n : new int[] {1_000, 4_000, 16_000}) {
            Random rng = new Random(6);
            int universe = n * 2;
            long[] weight = new long[universe];
            for (int e = 0; e < universe; e++) weight[e] = 1 + rng.nextInt(20);
            int[][] sets = new int[n][];
            int[] cost = new int[n];
            long totalCost = 0;
            for (int i = 0; i < n; i++) {
                sets[i] = rng.ints(0, universe).limit(10 + rng.nextInt(40)).distinct().sorted().toArray();
                cost[i] = 20 + rng.nextInt(180);
                totalCost += cost[i];
            }
            long budget = totalCost / 10;
            Coverage.Result lazy = Coverage.select(sets, weight, cost, budget);
            if (lazy.covered() != plainGreedy(sets, weight, cost, budget)) throw new AssertionError("greedy mismatch");
            double fast = time("coverage", "random", n, "lazy-greedy", () -> Coverage.select(sets, weight, cost, budget));
            double slow = time("coverage", "random", n, "plain-greedy", () -> plainGreedy(sets, weight, cost, budget));
            System.out.printf(Locale.ROOT, "| %,d | %.1f | %.1f | %.0fx | %,d |%n", n, fast, slow, slow / fast, lazy.chosen().length);
        }
        System.out.println();
    }

    /** How far from optimal is the approximation in practice? 500 instances small enough to solve exactly. */
    static void coverageQuality() {
        Random rng = new Random(7);
        int instances = 500, optimal = 0;
        double[] ratios = new double[instances];
        for (int t = 0; t < instances; t++) {
            int n = 16, universe = 24;
            long[] weight = new long[universe];
            for (int e = 0; e < universe; e++) weight[e] = 1 + rng.nextInt(9);
            int[][] sets = new int[n][];
            int[] cost = new int[n];
            for (int i = 0; i < n; i++) {
                sets[i] = rng.ints(0, universe).limit(1 + rng.nextInt(7)).distinct().sorted().toArray();
                cost[i] = 1 + rng.nextInt(12);
            }
            long budget = 10 + rng.nextInt(30);
            long got = Coverage.select(sets, weight, cost, budget).covered(), best = optimum(sets, weight, cost, budget);
            if (got > best || got < Coverage.GUARANTEE * best) throw new AssertionError("outside proven bounds");
            ratios[t] = best == 0 ? 1 : (double) got / best;
            if (got == best) optimal++;
        }
        Arrays.sort(ratios);
        System.out.println("## Budgeted coverage: result / true optimum on 500 exactly-solved instances (16 passages each)");
        System.out.println("| proven lower bound | worst seen | 5th percentile | median | mean | exactly optimal |");
        System.out.println("|---:|---:|---:|---:|---:|---:|");
        System.out.printf(Locale.ROOT, "| %.3f | %.3f | %.3f | %.3f | %.3f | %d of %d |%n%n", Coverage.GUARANTEE, ratios[0],
                ratios[instances / 20], ratios[instances / 2], Arrays.stream(ratios).average().orElse(0), optimal, instances);
        csv.append(String.format(Locale.ROOT, "coverage-quality,random-16,%d,worst-ratio,%.4f%n", instances, ratios[0]));
    }

    /** Precise mode (Khuller-Moss-Naor 3-set partial enumeration, 0.632 bound) vs fast greedy (0.316 bound). */
    static void preciseCoverage() {
        Random rng = new Random(493L);
        int instances = 100, fastOpt = 0, preciseOpt = 0;
        double fastSum = 0, preciseSum = 0, fastWorst = 1, preciseWorst = 1;
        long fastNs = 0, preciseNs = 0;
        for (int t = 0; t < instances; t++) {
            int n = 16, universe = 24;
            long[] weight = new long[universe];
            for (int e = 0; e < universe; e++) weight[e] = 1 + rng.nextInt(9);
            int[][] sets = new int[n][];
            int[] cost = new int[n];
            for (int i = 0; i < n; i++) {
                sets[i] = rng.ints(0, universe).limit(1 + rng.nextInt(7)).distinct().sorted().toArray();
                cost[i] = 1 + rng.nextInt(12);
            }
            long budget = 10 + rng.nextInt(30);
            long opt = optimum(sets, weight, cost, budget);
            long t0 = System.nanoTime();
            long fast = Coverage.select(sets, weight, cost, budget).covered();
            fastNs += System.nanoTime() - t0;
            long t1 = System.nanoTime();
            long precise = Coverage.selectPrecise(sets, weight, cost, budget).covered();
            preciseNs += System.nanoTime() - t1;
            if (precise < Coverage.PRECISE_GUARANTEE * opt - 1e-9) throw new AssertionError("below 0.632 bound");
            double fr = opt == 0 ? 1 : (double) fast / opt;
            double pr = opt == 0 ? 1 : (double) precise / opt;
            fastSum += fr; preciseSum += pr;
            fastWorst = Math.min(fastWorst, fr); preciseWorst = Math.min(preciseWorst, pr);
            if (fast == opt) fastOpt++;
            if (precise == opt) preciseOpt++;
        }
        System.out.println("## Budgeted coverage: precise (0.632 bound) vs fast greedy (0.316 bound) on 100 instances (16 sets)");
        System.out.println("| method | guarantee | worst | mean | exact optimal | total ms |");
        System.out.println("|---|---:|---:|---:|---:|---:|");
        System.out.printf(Locale.ROOT, "| fast greedy | %.3f | %.3f | %.4f | %d / %d | %.2f |%n",
                Coverage.GUARANTEE, fastWorst, fastSum / instances, fastOpt, instances, fastNs / 1e6);
        System.out.printf(Locale.ROOT, "| precise (<=3 seeds) | %.3f | %.3f | %.4f | %d / %d | %.2f |%n%n",
                Coverage.PRECISE_GUARANTEE, preciseWorst, preciseSum / instances, preciseOpt, instances, preciseNs / 1e6);
    }

    // ---- harness -------------------------------------------------------------------------

    /**
     * Myers' O((N+M)D) diff vs the O(NM) longest-common-subsequence table, on similar texts (1% of
     * words changed, the sandbox's case) and on unrelated texts (the worst case for Myers).
     */
    static void diffSpeed() {
        System.out.println("## Word diff: Myers O((N+M)D) vs LCS dynamic programming O(NM) (median ms)");
        System.out.println("| texts | N words | edits D | Myers | LCS table | speedup |");
        System.out.println("|---|---:|---:|---:|---:|---:|");
        for (String input : new String[] {"similar", "unrelated"}) {
            int[] sizes = input.equals("similar") ? new int[] {2_000, 8_000, 32_000} : new int[] {500, 1_000, 2_000};
            for (int n : sizes) {
                int[] a = random(n, 5_000, 7), b = input.equals("similar") ? edit(a, n / 100, 8) : random(n, 5_000, 9);
                List<Diff.Run> runs = Diff.runs(a, b, 2 * n);
                int d = Diff.distance(runs);
                if (d != a.length + b.length - 2 * lcs(a, b)) throw new AssertionError("diff not minimal");
                double fast = time("diff", input, n, "myers", () -> Diff.runs(a, b, 2 * n));
                double slow = time("diff", input, n, "lcs-table", () -> lcs(a, b));
                System.out.printf(Locale.ROOT, "| %s | %,d | %,d | %.2f | %.2f | %s |%n", input, n, d, fast, slow, slow >= fast ? String.format(Locale.ROOT, "%.0fx faster", slow / fast) : String.format(Locale.ROOT, "%.0fx slower", fast / slow));
            }
        }
        System.out.println();
    }

    /** LCS length by dynamic programming, two rows: O(NM) time, O(M) memory. */
    private static int lcs(int[] a, int[] b) {
        int[] prev = new int[b.length + 1], cur = new int[b.length + 1];
        for (int i = 1; i <= a.length; i++) {
            for (int j = 1; j <= b.length; j++) cur[j] = a[i - 1] == b[j - 1] ? prev[j - 1] + 1 : Math.max(prev[j], cur[j - 1]);
            int[] t = prev; prev = cur; cur = t;
        }
        return prev[b.length];
    }

    private static int[] edit(int[] a, int edits, long seed) {
        Random rng = new Random(seed);
        List<Integer> l = new ArrayList<>();
        for (int x : a) l.add(x);
        for (int e = 0; e < edits; e++) {
            int at = rng.nextInt(l.size());
            if (rng.nextBoolean()) l.add(at, 5_000 + rng.nextInt(1000)); else l.remove(at);
        }
        return l.stream().mapToInt(Integer::intValue).toArray();
    }

    /** PDF to Markdown at three sizes: pages of generated text, time per document and per page. */
    static void pdfConversion() {
        System.out.println("## PDF to Markdown (median ms)");
        System.out.println("| pages | file KB | convert | per page |");
        System.out.println("|---:|---:|---:|---:|");
        for (int pages : new int[] {10, 100, 1_000}) {
            byte[] pdf = generatedPdf(pages);
            double ms = time("pdf", "generated", pages, "convert", () -> {
                try {
                    return water.convert.Converter.convert("bench.pdf", pdf);
                } catch (water.convert.Converter.Unsupported e) {
                    throw new AssertionError(e);
                }
            });
            System.out.printf(Locale.ROOT, "| %,d | %,d | %.1f | %.2f |%n", pages, pdf.length / 1024, ms, ms / pages);
        }
        System.out.println();
    }

    /** A PDF of {@code pages} pages, 40 lines of text each, Helvetica, Flate-compressed content streams. */
    private static byte[] generatedPdf(int pages) {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        java.nio.charset.Charset latin = java.nio.charset.StandardCharsets.ISO_8859_1;
        StringBuilder kids = new StringBuilder();
        for (int i = 0; i < pages; i++) kids.append(10 + 2 * i).append(" 0 R ");
        out.writeBytes(("%PDF-1.4\n1 0 obj << /Type /Catalog /Pages 2 0 R >> endobj\n2 0 obj << /Type /Pages /Kids [" + kids + "] /Count " + pages
                + " >> endobj\n3 0 obj << /Type /Font /Subtype /Type1 /BaseFont /Helvetica /Encoding /WinAnsiEncoding >> endobj\n").getBytes(latin));
        Random rng = new Random(3);
        String[] words = {"glacier", "valley", "river", "ice", "carves", "rock", "slowly", "the", "a", "deep", "water", "flows", "into", "sea"};
        for (int p = 0; p < pages; p++) {
            StringBuilder c = new StringBuilder("BT /F1 11 Tf 14 TL 60 780 Td\n");
            for (int line = 0; line < 40; line++) {
                StringBuilder l = new StringBuilder();
                for (int w = 0; w < 12; w++) l.append(words[rng.nextInt(words.length)]).append(' ');
                c.append('(').append(l.toString().strip()).append(line % 8 == 7 ? ".) Tj T* T*\n" : ") Tj T*\n");
            }
            c.append("ET");
            java.util.zip.Deflater d = new java.util.zip.Deflater();
            d.setInput(c.toString().getBytes(latin));
            d.finish();
            java.io.ByteArrayOutputStream z = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            while (!d.finished()) z.write(buf, 0, d.deflate(buf));
            d.end();
            out.writeBytes(((10 + 2 * p) + " 0 obj << /Type /Page /Parent 2 0 R /Resources << /Font << /F1 3 0 R >> >> /Contents " + (11 + 2 * p)
                    + " 0 R >> endobj\n" + (11 + 2 * p) + " 0 obj << /Length " + z.size() + " /Filter /FlateDecode >>\nstream\n").getBytes(latin));
            out.writeBytes(z.toByteArray());
            out.writeBytes("\nendstream\nendobj\n".getBytes(latin));
        }
        out.writeBytes("trailer << /Root 1 0 R >>\n%%EOF\n".getBytes(latin));
        return out.toByteArray();
    }

    private static volatile Object sink;

    private static double time(String exp, String input, int n, String method, Supplier<?> work) {
        for (int i = 0; i < WARMUP; i++) sink = work.get();
        double[] ms = new double[RUNS];
        for (int i = 0; i < RUNS; i++) {
            long t0 = System.nanoTime();
            sink = work.get();
            ms[i] = (System.nanoTime() - t0) / 1e6;
        }
        Arrays.sort(ms);
        double median = ms[RUNS / 2];
        csv.append(String.format(Locale.ROOT, "%s,%s,%d,%s,%.3f%n", exp, input, n, method, median));
        return median;
    }

    private static void row(String input, int n, double fast, double slow) {
        System.out.printf(Locale.ROOT, "| %s | %,d | %.1f | %.1f | %.1fx |%n", input, n, fast, slow, slow / fast);
    }

    private static long heapCost(Supplier<Object> build) {
        Runtime rt = Runtime.getRuntime();
        System.gc();
        long before = rt.totalMemory() - rt.freeMemory();
        Object keep = build.get();
        System.gc();
        long after = rt.totalMemory() - rt.freeMemory();
        sink = keep;
        return Math.max(0, after - before);
    }

    // ---- baselines -----------------------------------------------------------------------

    /** The obvious approach: sort start positions with a suffix comparator. O(n^2 log n) worst case. */
    static int[] naiveSuffixArray(int[] s) {
        Integer[] idx = new Integer[s.length];
        for (int i = 0; i < s.length; i++) idx[i] = i;
        Arrays.sort(idx, (a, b) -> {
            int x = a, y = b, n = s.length;
            while (x < n && y < n) {
                if (s[x] != s[y]) return Integer.compare(s[x], s[y]);
                x++; y++;
            }
            return Integer.compare(n - x, n - y);
        });
        return Arrays.stream(idx).mapToInt(Integer::intValue).toArray();
    }

    /** Knuth-Morris-Pratt: O(n + m) per query, the best a scan without an index can do. */
    static long kmpCount(int[] s, int[] p) {
        int m = p.length;
        int[] fail = new int[m];
        for (int i = 1, k = 0; i < m; i++) {
            while (k > 0 && p[i] != p[k]) k = fail[k - 1];
            if (p[i] == p[k]) k++;
            fail[i] = k;
        }
        long count = 0;
        for (int i = 0, k = 0; i < s.length; i++) {
            while (k > 0 && s[i] != p[k]) k = fail[k - 1];
            if (s[i] == p[k]) k++;
            if (k == m) { count++; k = fail[k - 1]; }
        }
        return count;
    }

    /** Autocomplete without a trie: look at every word, keep the matches, sort them. */
    static List<Trie.Suggestion> scanTop(List<String> words, List<Integer> counts, String prefix, int k) {
        List<Trie.Suggestion> hits = new ArrayList<>();
        for (int i = 0; i < words.size(); i++) if (words.get(i).startsWith(prefix)) hits.add(new Trie.Suggestion(words.get(i), counts.get(i)));
        hits.sort((a, b) -> a.count() != b.count() ? Integer.compare(b.count(), a.count()) : a.word().compareTo(b.word()));
        return new ArrayList<>(hits.subList(0, Math.min(k, hits.size())));
    }

    /** Greedy that recomputes every gain every round, then the best-single-set comparison. Returns covered weight. */
    static long plainGreedy(int[][] sets, long[] weight, int[] cost, long budget) {
        boolean[] covered = new boolean[weight.length];
        boolean[] used = new boolean[sets.length];
        long remaining = budget, total = 0, bestSingle = 0;
        for (int i = 0; i < sets.length; i++) {
            if (cost[i] > budget) continue;
            long w = 0;
            for (int e : sets[i]) w += weight[e];
            bestSingle = Math.max(bestSingle, w);
        }
        while (true) {
            int best = -1;
            long bestGain = 0;
            for (int i = 0; i < sets.length; i++) {
                if (used[i] || cost[i] > remaining) continue;
                long g = 0;
                for (int e : sets[i]) if (!covered[e]) g += weight[e];
                if (g > 0 && (best < 0 || g * cost[best] > bestGain * cost[i])) { best = i; bestGain = g; }
            }
            if (best < 0) break;
            used[best] = true;
            remaining -= cost[best];
            total += bestGain;
            for (int e : sets[best]) covered[e] = true;
        }
        return Math.max(total, bestSingle);
    }

    /** The true optimum by trying all 2^n subsets. */
    static long optimum(int[][] sets, long[] weight, int[] cost, long budget) {
        long best = 0;
        for (int mask = 0; mask < 1 << sets.length; mask++) {
            long c = 0, covered = 0, w = 0;                      // universe <= 64: a bitmask is enough
            for (int i = 0; i < sets.length; i++) if ((mask >> i & 1) == 1) { c += cost[i]; for (int e : sets[i]) covered |= 1L << e; }
            if (c > budget) continue;
            for (int e = 0; e < weight.length; e++) if ((covered >> e & 1) == 1) w += weight[e];
            best = Math.max(best, w);
        }
        return best;
    }

    private static int[] random(int n, int sigma, long seed) {
        Random rng = new Random(seed);
        int[] s = new int[n];
        for (int i = 0; i < n; i++) s[i] = rng.nextInt(sigma);
        return s;
    }

    private static byte[] item(long v) { return ByteBuffer.allocate(8).putLong(v).array(); }
}
