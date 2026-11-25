package water;

import static java.nio.charset.StandardCharsets.UTF_8;
import static water.testkit.Check.equal;
import static water.testkit.Check.isTrue;

import java.util.List;
import java.util.Map;
import java.util.Random;
import water.Workspace.CleanReport;
import water.Workspace.CompileReport;
import water.Workspace.Hit;
import water.Workspace.ParagraphInfo;
import water.Workspace.Pick;
import water.Workspace.SearchReport;
import water.index.Trie.Suggestion;
import water.testkit.Test;

class WorkspaceTest {

    private static final String BOILERPLATE =
            "This report is confidential and intended only for the named recipient and nobody else at all.";

    private static Workspace sample() throws Exception {
        Workspace w = new Workspace();
        w.add("rivers.txt", ("Rivers carry fresh water from the mountains to the sea.\n\n" + BOILERPLATE
                + "\n\nGlaciers store most of the planet's fresh water as ice.\n").getBytes(UTF_8));
        w.add("oceans.txt", ("Oceans hold salt water and cover most of the planet.\n\n" + BOILERPLATE
                + "\n\nTides rise and fall because of the moon.\n\n"
                + "Rivers carry fresh water from the mountains to the sea, the old saying goes, and so it is.\n").getBytes(UTF_8));
        return w;
    }

    @Test void stateDescribesWhatWasIngested() throws Exception {
        Workspace.State s = sample().state();
        equal(2, s.docs().size(), "documents");
        equal("rivers.txt", s.docs().get(0).name(), "name");
        equal(3, s.docs().get(0).paragraphs(), "paragraphs in first");
        equal(7, s.paragraphs(), "paragraphs in total");
        equal(64, s.docs().get(0).sha256().length(), "sha256 hex length");
    }

    @Test void cleanFindsExactAndPartialRepeats() throws Exception {
        CleanReport r = sample().clean(8, 0.5, 0, 0);
        List<ParagraphInfo> rivers = r.docs().get(0).paragraphs(), oceans = r.docs().get(1).paragraphs();
        equal(List.of("kept", "kept", "kept"), rivers.stream().map(ParagraphInfo::status).toList(), "first copies are kept");
        equal("duplicate", oceans.get(1).status(), "boilerplate in the second document");
        equal(0, oceans.get(1).ofDoc(), "points at the original document");
        equal(1, oceans.get(1).ofParagraph(), "points at the original paragraph");
        equal("repeated", oceans.get(3).status(), "10 of 18 words were already said");
        equal(1, r.exactDuplicates(), "exact duplicates");
        equal(1, r.mostlyRepeated(), "mostly repeated");
        equal(5, r.kept(), "kept");
        isTrue(r.tokensAfter() < r.tokensBefore(), "cleaning removes tokens");
        equal(16, r.longestRepeat(), "longest repeat is the 16-word boilerplate");
    }

    @Test void repeatSpansHighlightTheRightText() throws Exception {
        Workspace w = sample();
        CleanReport r = w.clean(8, 0.5, 0, 0);
        String oceans = w.text(1);
        List<String> redundant = r.docs().get(1).redundant().stream().map(s -> oceans.substring(s[0], s[1])).toList();
        equal(List.of(BOILERPLATE.substring(0, BOILERPLATE.length() - 1),
                "Rivers carry fresh water from the mountains to the sea"), redundant, "later copies in doc 1");
        isTrue(r.docs().get(0).redundant().isEmpty(), "doc 0 holds the first copies, so nothing in it is redundant");
        String rivers = w.text(0);
        int[] span = r.docs().get(0).repeats().get(0);
        equal(1, r.docs().get(0).repeats().size(), "its two repeated passages sit back to back, so they merge into one span");
        isTrue(rivers.substring(span[0], span[1]).startsWith("Rivers carry") && rivers.substring(span[0], span[1]).endsWith("at all"), "span text");
    }

    @Test void raisingTheThresholdKeepsMore() throws Exception {
        equal("kept", sample().clean(8, 0.9, 0, 0).docs().get(1).paragraphs().get(3).status(), "55% repeated < 90%");
        equal(0, sample().clean(50, 0.5, 0, 0).mostlyRepeated(), "no 50-word repeats exist");
    }

    /** A one-bit filter says "maybe" to everything after the first insert. The verdicts must not change. */
    @Test void aTerribleBloomFilterChangesNothingButTheCost() throws Exception {
        CleanReport good = sample().clean(8, 0.5, 0, 0), bad = sample().clean(8, 0.5, 1, 1);
        equal(statuses(good), statuses(bad), "same verdicts");
        isTrue(bad.bloom().confirmations() > good.bloom().confirmations(), "the bad filter costs more confirmations");
        equal(6, bad.bloom().confirmations(), "every paragraph after the first needs confirming");
        isTrue(bad.bloom().probedFpr() == 1.0, "its measured false-positive rate is 100%: " + bad.bloom().probedFpr());
        isTrue(good.bloom().probedFpr() < 0.05, "the default one is near its 1% target: " + good.bloom().probedFpr());
    }

    private static List<String> statuses(CleanReport r) {
        return r.docs().stream().flatMap(d -> d.paragraphs().stream()).map(ParagraphInfo::status).toList();
    }

    @Test void searchIgnoresCaseAndPunctuation() throws Exception {
        Workspace w = sample();
        SearchReport r = w.search("FRESH   water!", 50);
        equal(List.of("fresh", "water"), r.words(), "normalised query");
        equal(3, r.count(), "occurrences");
        for (Hit h : r.hits()) {
            equal("fresh water", h.match(), "matched text");
            equal(h.match(), w.text(h.doc()).substring(h.start(), h.end()), "offsets index the original text");
        }
        equal(0, w.search("lava", 50).count(), "unknown word");
        equal(0, w.search("water fresh", 50).count(), "order matters");
        equal(0, w.search("?!", 50).count(), "nothing to search for");
        equal(1, w.search("water", 1).hits().size(), "hit list is capped");
        equal(4, w.search("water", 1).count(), "but the count stays exact");
    }

    @Test void autocompleteRanksByFrequency() throws Exception {
        Workspace w = sample();
        List<Suggestion> s = w.complete("  WA", 3);
        equal("water", s.get(0).word(), "most frequent word starting with wa");
        equal(4, s.get(0).count(), "its count");
        isTrue(w.complete("zzz", 5).isEmpty(), "no match");
    }

    @Test void compileStaysInBudgetAndUsesOnlyKeptParagraphs() throws Exception {
        Workspace w = sample();
        for (long budget : new long[] {1, 10, 15, 25, 40, 1000}) {
            CompileReport r = w.compile(budget, 8, 0.5, "", false);
            long used = r.picks().stream().mapToLong(Pick::tokens).sum();
            equal(used, r.used(), "reported cost at budget " + budget);
            isTrue(used <= budget, "within budget " + budget);
            isTrue(r.coveredWeight() <= r.totalWeight(), "coverage bounded");
            equal(r.picks().stream().mapToLong(Pick::gain).sum(), r.coveredWeight(), "gains add up at budget " + budget);
            for (Pick p : r.picks()) {
                isTrue(r.text().contains(w.text(p.doc()).substring(p.start(), p.end())), "text contains each pick");
                isTrue(!(p.doc() == 1 && (p.paragraph() == 1 || p.paragraph() == 3)), "never picks a dropped paragraph");
            }
        }
        equal(5, w.compile(1000, 8, 0.5, "", false).picks().size(), "a generous budget takes every kept paragraph");
        equal(0, w.compile(1, 8, 0.5, "", false).picks().size(), "a budget of one word takes nothing");
        equal(w.compile(25, 8, 0.5, "", false).text(), w.compile(25, 8, 0.5, "", false).text(), "deterministic");
    }

    /** "Rivers", "river" and "river's" are one topic, so a paragraph that only restates them adds nothing. */
    @Test void compileTreatsWordFormsAsOneTopic() throws Exception {
        Workspace w = new Workspace();
        w.add("a.txt", "Rivers and glaciers shape valleys.\n\nThe river's glacier, the valley.\n\nIsn't it? It's what they'd do.\n".getBytes(UTF_8));
        CompileReport r = w.compile(1000, 30, 0.5, "", false);
        equal(1, r.picks().size(), "the second paragraph repeats topics, the third has none");
        equal(0, r.picks().get(0).paragraph(), "the first paragraph is the one picked");
        equal(7, r.totalWeight(), "river, glacier, valley appear in 2 paragraphs each and shape in 1: 2+2+2+1");
        equal(7, r.coveredWeight(), "all of it covered by one paragraph");
    }

    // ---- control over what leaves -------------------------------------------------------

    @Test void lockedDocumentsNeverReachCompile() throws Exception {
        Workspace w = sample();
        equal(true, w.setLocked(0, true).locked(), "lock reported");
        CompileReport r = w.compile(1000, 8, 0.5, "", false);
        isTrue(r.picks().stream().allMatch(p -> p.doc() == 1), "every pick comes from the unlocked document");
        isTrue(!r.text().contains("Glaciers store"), "text unique to the locked document is absent");
        equal(1, r.lockedDocuments(), "locked count reported");
        equal(List.of(1), r.sources().stream().map(Workspace.SourceUse::doc).toList(), "sources list only what was used");
        equal(1, w.clean(8, 0.5, 0, 0).docs().size(), "Clean covers unlocked documents only");
        equal(2, w.search("glaciers store", 10).count() + w.search("fresh water", 10).count() - 2, "search still sees locked text: it stays local");
        equal(null, w.setLocked(7, true), "no such document");
    }

    /**
     * The subtle one. The second document's boilerplate used to be dropped as a duplicate of the
     * first document's. Once the first is locked, that copy is the only shareable one, so it
     * must come back. Otherwise locking a file would silently delete content from another.
     */
    @Test void lockingADocumentDoesNotEraseSharedContentElsewhere() throws Exception {
        Workspace w = sample();
        isTrue(!w.compile(1000, 8, 0.5, "", false).picks().stream().anyMatch(p -> p.doc() == 1 && p.paragraph() == 1), "before: dropped as a duplicate");
        w.setLocked(0, true);
        CompileReport r = w.compile(1000, 8, 0.5, "", false);
        isTrue(r.text().contains(BOILERPLATE), "after locking the original, the remaining copy is kept");
        equal(0, r.exactDuplicates(), "nothing is a duplicate among shareable documents any more");
        w.setLocked(0, false);
        equal(1, w.compile(1000, 8, 0.5, "", false).exactDuplicates(), "unlocking restores the original verdicts");
    }

    @Test void removingADocumentForgetsItCompletely() throws Exception {
        Workspace w = sample();
        int vocabularyBefore = w.state().vocabulary();
        isTrue(w.remove(0), "removed");
        Workspace.State s = w.state();
        equal(1, s.docs().size(), "one document left");
        equal(0, s.docs().get(0).id(), "renumbered from 0");
        equal("oceans.txt", s.docs().get(0).name(), "the right one stayed");
        isTrue(s.vocabulary() < vocabularyBefore, "its words left the vocabulary");
        equal(0, w.search("glaciers", 10).count(), "not searchable");
        isTrue(w.complete("glac", 5).isEmpty(), "not suggested");
        isTrue(w.text(0).startsWith("Oceans"), "ids point at the remaining document");
        isTrue(!w.remove(1) && !w.remove(-1), "no such document");
        equal(4, w.compile(1000, 8, 0.5, "", false).picks().size(), "the remaining document compiles on its own");
    }

    private static Workspace topics() throws Exception {
        Workspace w = new Workspace();
        w.add("earth.txt", ("Glaciers carve wide valleys from solid rock.\n\nTides follow the moon around the ocean.\n\n"
                + "A glacier melts into rivers every summer.\n\nVolcanoes build new islands from lava.\n").getBytes(UTF_8));
        return w;
    }

    @Test void aPurposeKeepsOnlyWhatIsOnTopic() throws Exception {
        CompileReport r = topics().compile(1000, 30, 0.5, "Tell me about glaciers", false);
        equal(List.of("tell", "glacier"), r.purposeTopics(), "topic words read from the purpose");
        equal(List.of("tell"), r.purposeMissing(), "words nothing mentions are reported, not hidden");
        equal(List.of(0, 2), r.picks().stream().map(Pick::paragraph).sorted().toList(), "both glacier paragraphs, singular and plural");
        isTrue(r.picks().stream().allMatch(p -> p.matched() == 1), "each matched one purpose topic");
        equal(2, r.candidates(), "off-topic paragraphs were never candidates");
        isTrue(!r.text().contains("Tides") && !r.text().contains("Volcanoes"), "nothing off-topic in the text");
    }

    @Test void aPurposeNothingMatchesGivesNothing() throws Exception {
        CompileReport r = topics().compile(1000, 30, 0.5, "comets", false);
        equal(0, r.picks().size(), "no picks");
        equal("", r.text(), "empty text, not a fallback to everything");
        equal(List.of("comet"), r.purposeMissing(), "and the reason is stated");
    }

    @Test void aPurposeOfOnlyFunctionWordsMeansNoPurpose() throws Exception {
        CompileReport r = topics().compile(1000, 30, 0.5, "what is it about?", false);
        equal(List.of(), r.purposeTopics(), "no topic words");
        equal(4, r.picks().size(), "so everything is a candidate, as with no purpose");
        equal(4, topics().compile(1000, 30, 0.5, null, false).picks().size(), "null purpose too");
    }

    /**
     * Relevance must outweigh variety. A matches three purpose words but says little else;
     * B matches one and is full of other topics. Only one fits the budget, and it must be A.
     */
    @Test void moreRelevantBeatsMoreVaried() throws Exception {
        Workspace w = new Workspace();
        w.add("a.txt", "Glaciers carve valleys, glaciers carve valleys.\n\nA glacier feeds rivers, lakes, farms, towns.\n".getBytes(UTF_8));
        CompileReport focused = w.compile(7, 30, 0.5, "glacier carve valleys", false);
        equal(List.of(0), focused.picks().stream().map(Pick::paragraph).toList(), "with the purpose: the on-topic paragraph");
        equal(3, focused.picks().get(0).matched(), "which matched all three words");
        equal(List.of(1), w.compile(7, 30, 0.5, "", false).picks().stream().map(Pick::paragraph).toList(), "without one: the varied paragraph");
    }

    @Test void thePurposeIsCleanedBeforeUse() throws Exception {
        CompileReport r = topics().compile(1000, 30, 0.5, "  glaciers\n\tand\u0000 \u202evalleys  ", false);
        equal("glaciers  and valleys", r.purpose(), "one line, no control or direction-override characters");
        equal(List.of("glacier", "valley"), r.purposeTopics(), "topics");
    }

    private static final String KEY_LINE = "The gateway uses api_key = " + "q9w8e7r6" + "t5y4u3i2 for the river sensor.";

    private static Workspace withSecret() throws Exception {
        Workspace w = new Workspace();
        w.add("ops.txt", ("Deploy notes for the river sensor.\n\n" + KEY_LINE + "\n\nContact ops@example.com about the gateway.\n").getBytes(UTF_8));
        return w;
    }

    @Test void credentialsAreHeldBackUnlessAskedFor() throws Exception {
        Workspace w = withSecret();
        equal(1, w.state().docs().get(0).secrets(), "the document reports one credential");
        equal(1, w.state().docs().get(0).personal(), "and one email address");

        CompileReport safe = w.compile(1000, 30, 0.5, "", false);
        isTrue(!safe.text().contains("q9w8e7r6"), "the key is not in the text");
        equal(1, safe.heldBack(), "one paragraph held back");
        equal(2, safe.picks().size(), "the other two are shared");
        equal(1, safe.personal(), "the email address is counted so the user can see it");

        isTrue(!w.compile(1000, 30, 0.5, "gateway api key", false).text().contains("q9w8e7r6"), "asking for it by topic does not release it");

        CompileReport all = w.compile(1000, 30, 0.5, "", true);
        isTrue(all.text().contains(KEY_LINE), "included only when explicitly requested");
        equal(0, all.heldBack(), "nothing held back then");
        isTrue(all.secretsIncluded(), "and the report says so");
        equal(1, w.clean(30, 0.5, 0, 0).docs().get(0).paragraphs().get(1).secrets(), "Clean marks which paragraph it is");
    }

    @Test void searchResultsNeverShowACredential() throws Exception {
        Workspace w = withSecret();
        w.setLocked(0, true);                                     // search covers locked files too
        Hit beside = w.search("gateway uses", 10).hits().get(0);
        String shown = beside.before() + beside.match() + beside.after();
        isTrue(!shown.contains("q9w8e7r6") && !shown.contains("t5y4u3i2"), "the key is not on screen: " + shown);
        isTrue(shown.contains("The gateway uses " + "\u2022".repeat(26) + " for the river"), "the whole finding, name and value, is dotted out at the same length: " + shown);
        equal("gateway uses", w.text(0).substring(beside.start(), beside.end()).toLowerCase(), "offsets still index the real text");

        Hit inside = w.search("q9w8e7r6t5y4u3i2", 10).hits().get(0);
        equal("\u2022".repeat(16), inside.match(), "even when the search is for the secret itself");
        isTrue(w.search("ops example com", 10).hits().get(0).match().contains("ops@example.com"), "email addresses are not hidden");
    }

    // ---- smarter selection ---------------------------------------------------------------

    /**
     * Ten paragraphs. "ice" is in every glacier paragraph and two others; every other word near
     * "glacier" appears with it only once. So the files themselves say ice belongs with glacier.
     */
    private static Workspace iceAndGlaciers() throws Exception {
        Workspace w = new Workspace();
        w.add("ice.txt", String.join("\n\n",
                "The glacier holds old ice under fresh snow.",
                "A glacier grinds rock with ice at its base.",
                "Ice cores drilled from the glacier record past climates.",
                "When a glacier retreats, the ice leaves moraines behind.",
                "Ice can be harvested from frozen lakes in deep winter.",
                "Pack ice drifts south when the currents turn.",
                "Volcanoes build new islands out of lava.",
                "Tides follow the moon around the ocean.",
                "Deserts receive almost no rain in a year.",
                "Forests store carbon in wood and soil.").getBytes(UTF_8));
        return w;
    }

    @Test void relatedWordsAreLearnedFromTheFiles() throws Exception {
        CompileReport r = iceAndGlaciers().compile(1000, 30, 0.5, "glacier", false);
        equal(1, r.related().size(), "one related word: " + r.related());
        Workspace.RelatedWord ice = r.related().get(0);
        equal("ice", ice.word(), "learned word");
        equal("glacier", ice.via(), "learned from");
        equal(4, ice.together(), "they share four paragraphs");
        isTrue(ice.strength() > 0.3 && ice.strength() <= 1, "strength " + ice.strength());
        List<Integer> picked = r.picks().stream().map(Pick::paragraph).sorted().toList();
        equal(List.of(0, 1, 2, 3, 4, 5), picked, "the four glacier paragraphs and, through ice, the two ice paragraphs");
        for (Pick p : r.picks()) {
            if (p.paragraph() < 4) isTrue(p.matched() == 1, "glacier paragraph " + p.paragraph() + " matches the purpose word");
            else isTrue(p.matched() == 0 && p.also().equals(List.of("ice")), "ice paragraph " + p.paragraph() + " comes in through the related word");
        }
    }

    @Test void directMatchesOutrankRelatedOnes() throws Exception {
        Map<Integer, Double> score = new java.util.HashMap<>();
        for (Pick p : iceAndGlaciers().compile(1000, 30, 0.5, "glacier", false).picks()) score.put(p.paragraph(), p.score());
        for (int g = 0; g < 4; g++) for (int i = 4; i < 6; i++)
            isTrue(score.get(g) > score.get(i), "glacier paragraph " + g + " scores above ice paragraph " + i + ": " + score);
        // With room for only one paragraph, it must be a glacier paragraph.
        List<Pick> one = iceAndGlaciers().compile(9, 30, 0.5, "glacier", false).picks();
        isTrue(one.size() == 1 && one.get(0).paragraph() < 4, "tight budget takes a direct match: " + one);
    }

    /**
     * A learned word counts for less than the purpose's own. A paragraph that says "ice" four
     * times must still rank below a two-word paragraph that names the glacier once.
     */
    @Test void aLearnedWordCountsForLessThanThePurposeWord() throws Exception {
        Workspace w = new Workspace();
        w.add("d.txt", String.join("\n\n",
                "The glacier holds old ice under fresh snow.",
                "A glacier grinds rock with ice at its base.",
                "Ice cores drilled from the glacier record past climates.",
                "A glacier.",
                "Ice, ice, ice and more ice everywhere.",
                "Volcanoes build new islands out of lava.",
                "Tides follow the moon around the ocean.",
                "Deserts receive almost no rain in a year.",
                "Forests store carbon in wood and soil.",
                "Cities grow outward along their rivers.").getBytes(UTF_8));
        CompileReport r = w.compile(1000, 30, 0.5, "glacier", false);
        equal(List.of("ice"), r.related().stream().map(Workspace.RelatedWord::word).toList(), "ice is learned");
        Map<Integer, Double> score = new java.util.HashMap<>();
        for (Pick p : r.picks()) score.put(p.paragraph(), p.score());
        isTrue(score.get(3) > score.get(4), "\"A glacier.\" outranks four mentions of ice: " + score);
    }

    @Test void expansionCanBeSwitchedOff() throws Exception {
        CompileReport r = iceAndGlaciers().compile(1000, 30, 0.5, "glacier", false, false, false);
        equal(List.of(), r.related(), "no related words");
        equal(List.of(0, 1, 2, 3), r.picks().stream().map(Pick::paragraph).sorted().toList(), "only the paragraphs that say glacier");
    }

    /** A single shared paragraph is a coincidence, not a relationship, so small corpora learn nothing. */
    @Test void oneSharedParagraphTeachesNothing() throws Exception {
        equal(List.of(), topics().compile(1000, 30, 0.5, "glacier", false).related(), "no related words from one co-occurrence");
    }

    /** BM25: the paragraph that says the rare purpose word twice beats one that says the common word once. */
    @Test void rareWordsAndRepetitionRankHigher() throws Exception {
        Workspace w = new Workspace();
        w.add("v.txt", ("Moraines mark where moraines were dropped by the ice.\n\nThe valley is green.\n\n"
                + "The valley is wide.\n\nThe valley floor is flat.\n").getBytes(UTF_8));
        Map<Integer, Double> score = new java.util.HashMap<>();
        for (Pick p : w.compile(1000, 30, 0.5, "moraine valley", false).picks()) score.put(p.paragraph(), p.score());
        isTrue(score.get(0) > score.get(1) && score.get(0) > score.get(2), "the rare word wins: " + score);
    }

    @Test void themesDescribeTheShareableFiles() throws Exception {
        Workspace w = iceAndGlaciers();
        List<Workspace.Theme> themes = w.compile(1000, 30, 0.5, "", false).themes();
        // df * ln(N/df): glacier (4 of 10) scores 3.67, ice (6 of 10) 3.06. A word in most
        // paragraphs tells you a little less about the files than one in a good share of them.
        equal(List.of("glacier", "ice"), themes.stream().map(Workspace.Theme::word).toList(), "the two words that recur");
        equal(List.of(4, 6), themes.stream().map(Workspace.Theme::paragraphs).toList(), "their paragraph counts");
        isTrue(themes.stream().noneMatch(t -> t.word().equals("the")), "function words are never themes");
        w.setLocked(0, true);
        equal(List.of(), w.compile(1000, 30, 0.5, "", false).themes(), "locked files contribute no themes");
    }

    // ---- showing what happened -----------------------------------------------------------

    @Test void everyParagraphHasAFate() throws Exception {
        Workspace w = withSecret();
        w.add("copy.txt", "Deploy notes for the river sensor.\n\nSomething about volcanoes.\n\n***\n".getBytes(UTF_8));
        w.add("private.txt", "Locked away.\n".getBytes(UTF_8));
        w.setLocked(2, true);
        CompileReport r = w.compile(1000, 30, 0.5, "river sensor gateway", false, true, true);
        equal(3, r.fates().size(), "one entry per document");
        equal(List.of("picked", "secret", "picked"), fates(r, 0), "ops.txt");
        equal(List.of("duplicate", "off-topic", "empty"), fates(r, 1), "copy.txt");
        Workspace.Fate dup = r.fates().get(1).paragraphs().get(0);
        isTrue(dup.ofDoc() == 0 && dup.ofParagraph() == 0, "the duplicate points at its original");
        isTrue(r.fates().get(2).locked() && r.fates().get(2).paragraphs().isEmpty(), "a locked file shows nothing");
        String secret = r.fates().get(0).paragraphs().get(1).text();
        isTrue(!secret.contains("q9w8e7r6") && secret.contains("•"), "a held-back paragraph is shown with the key dotted out: " + secret);
        equal(null, w.compile(1000, 30, 0.5, "", false).fates(), "fates only when asked for");
    }

    @Test void unpickedMeansItDidNotFit() throws Exception {
        CompileReport r = iceAndGlaciers().compile(9, 30, 0.5, "glacier", false, true, true);
        List<String> f = fates(r, 0);
        equal(1, java.util.Collections.frequency(f, "picked"), "one fits");
        equal(5, java.util.Collections.frequency(f, "unpicked"), "the other on-topic ones did not");
        equal(4, java.util.Collections.frequency(f, "off-topic"), "the rest are off-topic");
        equal(r.unpicked(), java.util.Collections.frequency(f, "unpicked"), "matches the summary count");
    }

    private static List<String> fates(CompileReport r, int doc) {
        return r.fates().get(doc).paragraphs().stream().map(Workspace.Fate::fate).toList();
    }

    @Test void theEngineReportsItsOwnNumbers() throws Exception {
        CompileReport r = sample().compile(1000, 8, 0.5, "", false);
        Workspace.Engine e = r.engine();
        equal(sample().state().tokens() + 2, e.tokensIndexed(), "every word plus one separator per file");
        equal(16, e.longestRepeat(), "the 16-word boilerplate");
        isTrue(e.bloom().bits() > 0 && e.bloom().probedFpr() < 0.05, "Bloom filter measured: " + e.bloom());
        equal(5, e.pool(), "five paragraphs survived cleaning");
        isTrue(e.indexMs() >= 0 && e.cleanMs() >= 0 && e.selectMs() >= 0, "timings present");
    }

    @Test void emptyWorkspaceIsFine() {
        Workspace w = new Workspace();
        equal(0, w.clean(30, 0.5, 0, 0).paragraphs(), "clean");
        equal(0, w.search("anything", 10).count(), "search");
        isTrue(w.complete("a", 5).isEmpty(), "complete");
        equal("", w.compile(100, 30, 0.5, "", false).text(), "compile");
        equal(null, w.text(0), "no document 0");
    }

    @Test void clearForgetsEverything() throws Exception {
        Workspace w = sample();
        w.clear();
        equal(0, w.state().docs().size(), "documents");
        equal(0, w.state().vocabulary(), "vocabulary");
        equal(0, w.search("water", 10).count(), "old text is not searchable");
        w.add("new.txt", "water again".getBytes(UTF_8));
        equal(0, w.state().docs().get(0).id(), "ids restart");
    }

    @Test void limitsAreEnforced() throws Exception {
        Workspace w = new Workspace();
        boolean refused = false;
        try {
            w.add("big", new byte[Workspace.MAX_DOCUMENT_BYTES + 1]);
        } catch (Workspace.LimitExceeded e) {
            refused = true;
        }
        isTrue(refused, "oversized document");
        for (int i = 0; i < Workspace.MAX_DOCUMENTS; i++) w.add("d" + i, ("doc " + i).getBytes(UTF_8));
        refused = false;
        try {
            w.add("one too many", "x".getBytes(UTF_8));
        } catch (Workspace.LimitExceeded e) {
            refused = true;
        }
        isTrue(refused, "too many documents");
    }

    /** Random corpora: reports must be internally consistent whatever the input. */
    @Test void randomCorporaKeepInvariants() throws Exception {
        String[] vocab = {"water", "river", "sea", "ice", "rain", "the", "of", "cloud", "salt", "flows"};
        Random rng = new Random(77L);
        for (int trial = 0; trial < 300; trial++) {
            Workspace w = new Workspace();
            for (int d = 1 + rng.nextInt(4); d > 0; d--) {
                StringBuilder sb = new StringBuilder();
                for (int p = rng.nextInt(8); p > 0; p--) {
                    for (int t = 1 + rng.nextInt(12); t > 0; t--) sb.append(vocab[rng.nextInt(vocab.length)]).append(' ');
                    sb.append("\n\n");
                }
                if (sb.length() == 0) sb.append("\n");
                w.add("d", sb.toString().getBytes(UTF_8));
            }
            java.util.Set<Integer> locked = new java.util.HashSet<>();
            for (int d = 0; d < w.state().docs().size(); d++) if (rng.nextInt(4) == 0) { w.setLocked(d, true); locked.add(d); }
            int min = 2 + rng.nextInt(5);
            CleanReport c = w.clean(min, 0.5, 0, 0);
            equal(c.paragraphs(), c.kept() + c.exactDuplicates() + c.mostlyRepeated(), "trial " + trial + ": every paragraph has one status");
            long openTokens = w.state().docs().stream().filter(d -> !d.locked()).mapToLong(Workspace.DocInfo::tokens).sum();
            equal(openTokens, c.tokensBefore(), "trial " + trial + ": tokens before = all unlocked tokens");
            equal(locked.size(), c.lockedDocuments(), "trial " + trial + ": locked count");
            for (Workspace.DocClean dc : c.docs()) {
                for (ParagraphInfo p : dc.paragraphs()) isTrue(p.repeated() >= 0 && p.repeated() <= 1, "fraction in [0,1]");
                for (int[] span : dc.redundant()) isTrue(covers(dc.repeats(), span), "trial " + trial + ": redundant text lies inside repeated text");
            }
            long budget = rng.nextInt(60);
            CompileReport r = w.compile(budget, min, 0.5, "", false);
            isTrue(r.used() <= budget, "trial " + trial + ": within budget");
            isTrue(r.picks().size() <= c.kept(), "trial " + trial + ": picks come from kept paragraphs");
            for (Pick p : r.picks()) isTrue(!locked.contains(p.doc()), "trial " + trial + ": a locked document was shared");
            String word = vocab[rng.nextInt(vocab.length)];
            CompileReport focused = w.compile(budget, min, 0.5, word, false);
            isTrue(focused.used() <= budget, "trial " + trial + ": focused compile within budget");
            for (Pick p : focused.picks()) {
                isTrue(!locked.contains(p.doc()), "trial " + trial + ": a locked document was shared (focused)");
                isTrue(focused.purposeTopics().isEmpty() || p.matched() >= 1 || !p.also().isEmpty(),
                        "trial " + trial + ": a paragraph matching neither a purpose word nor a related one was picked");
            }
        }
    }

    private static boolean covers(List<int[]> spans, int[] inner) {
        return spans.stream().anyMatch(s -> s[0] <= inner[0] && inner[1] <= s[1]);
    }

    // ---- the sandbox: edit, pin and drop without touching the files -----------------------

    private static CompileReport glacierContext(Workspace w) {
        return w.compile(1000, 30, 0.5, "glacier", false, true, true);
    }

    @Test void editsChangeTheSandboxCopyOnly() throws Exception {
        Workspace w = iceAndGlaciers();
        String original = w.text(0);
        CompileReport before = glacierContext(w);
        isTrue(before.sandbox() == null, "no sandbox, nothing to compare");

        Workspace.DocInfo info = w.edit(0, 1, "A glacier grinds bedrock into fine flour with the ice at its base.");
        isTrue(info.edited(), "the document reports an edit");
        equal(original, w.originalText(0), "the file's own text is untouched");
        isTrue(w.text(0).contains("fine flour"), "Water now reads the edited copy");

        CompileReport after = glacierContext(w);
        isTrue(after.text().contains("fine flour"), "the context uses the edit");
        isTrue(after.picks().stream().anyMatch(p -> p.changed() && p.text().contains("flour")), "and marks the edited paragraph as changed");
        Workspace.Sandbox sb = after.sandbox();
        isTrue(sb != null && sb.edited() == 1, "the sandbox reports one edited file: " + sb);
        equal(before.used(), sb.baselineUsed(), "the baseline is exactly what Compile gave before the edit");
        String inserted = String.join("", sb.changes().stream().filter(c -> c.op() == water.compile.Diff.Op.INSERT).map(c -> c.text()).toList());
        String deleted = String.join("", sb.changes().stream().filter(c -> c.op() == water.compile.Diff.Op.DELETE).map(c -> c.text()).toList());
        isTrue(inserted.contains("bedrock") && inserted.contains("flour") && !inserted.contains("glacier"), "only the new words show as inserted: " + inserted);
        isTrue(deleted.contains("rock") && !deleted.contains("glacier"), "only the replaced words show as deleted: " + deleted);

        w.revert(0);
        equal(original, w.text(0), "revert brings the file's text back");
        CompileReport reverted = glacierContext(w);
        equal(before.text(), reverted.text(), "and the same context");
        isTrue(reverted.sandbox() == null, "with nothing left to compare");
    }

    @Test void editsCanSplitRemoveAndRestoreParagraphs() throws Exception {
        Workspace w = iceAndGlaciers();
        String original = w.text(0);
        w.edit(0, 0, "The glacier holds old ice.\n\nFresh snow falls on top of it every winter.");
        equal(11, w.state().docs().get(0).paragraphs(), "a blank line in an edit makes two paragraphs");
        List<Workspace.Fate> fates = glacierContext(w).fates().get(0).paragraphs();
        equal(List.of(true, true, false, false), fates.subList(0, 4).stream().map(Workspace.Fate::changed).toList(),
                "only the two new paragraphs count as changed");
        w.edit(0, 1, "");
        equal(10, w.state().docs().get(0).paragraphs(), "an empty edit removes the paragraph");
        isTrue(!w.text(0).contains("\n\n\n"), "and leaves no gap behind");
        Workspace.DocInfo back = w.edit(0, 0, "The glacier holds old ice under fresh snow.");
        isTrue(!back.edited(), "editing it back to the original drops the sandbox copy");
        equal(original, w.text(0), "exactly");
    }

    @Test void pinsAlwaysGoInAndDropsNeverDo() throws Exception {
        Workspace w = iceAndGlaciers();
        isTrue(w.mark(0, 6, "pin"), "pin the volcano paragraph, which has nothing to do with glaciers");
        isTrue(w.mark(0, 0, "drop"), "drop the first glacier paragraph");
        CompileReport r = glacierContext(w);
        isTrue(r.text().contains("Volcanoes"), "the pinned paragraph is in, off-topic or not");
        isTrue(!r.text().contains("old ice under fresh snow"), "the dropped one is out, however relevant");
        List<Workspace.Fate> fates = r.fates().get(0).paragraphs();
        equal("picked", fates.get(6).fate(), "pinned fate");
        equal("pin", fates.get(6).mark(), "pinned mark");
        equal("dropped", fates.get(0).fate(), "dropped fate");
        equal(1, r.sandbox().pinned(), "counted");
        equal(1, r.sandbox().dropped(), "counted");
        equal(1, r.sandbox().added(), "one paragraph in that the files alone would not give");
        equal(1, r.sandbox().removed(), "and one out");

        CompileReport tight = w.compile(3, 30, 0.5, "glacier", false, true, false);
        equal(1, tight.picks().size(), "a size limit smaller than the pin: the pin still goes in, alone");
        isTrue(tight.picks().get(0).text().startsWith("Volcanoes"), "it is the pin");

        w.mark(0, 6, "none");
        w.mark(0, 0, "none");
        isTrue(glacierContext(w).sandbox() == null, "clearing the marks empties the sandbox");
    }

    @Test void aPinNeverReleasesACredential() throws Exception {
        Workspace w = new Workspace();
        w.add("k.txt", "The glacier report is due.\n\nThe glacier api_key = sk_live_51HxYzAbCdEfGhIjKlMnOpQr\n".getBytes(UTF_8));
        w.mark(0, 1, "pin");
        CompileReport r = w.compile(1000, 30, 0.5, "glacier", false, true, false);
        isTrue(!r.text().contains("sk_live"), "held back, pinned or not");
        equal(1, r.heldBack(), "and reported as held back");
    }

    @Test void clearingTheSandboxRestoresEverything() throws Exception {
        Workspace w = iceAndGlaciers();
        String before = glacierContext(w).text();
        long v0 = w.version();
        w.edit(0, 2, "Ice cores are old.");
        w.mark(0, 7, "pin");
        w.mark(0, 3, "drop");
        Workspace.State st = w.state();
        isTrue(st.version() > v0, "every change moves the version");
        equal(1, st.edited(), "edited files");
        equal(1, st.pinned(), "pins");
        equal(1, st.dropped(), "drops");
        w.clearSandbox();
        equal(before, glacierContext(w).text(), "discarding the sandbox gives back the original context exactly");
        equal(0, w.state().edited() + w.state().pinned() + w.state().dropped(), "nothing left");
    }

    @Test void vaultNotesRefreshInPlace() throws Exception {
        Workspace w = new Workspace();
        isTrue(w.upsert("Notes/ice.md", "Ice is frozen water.\n\nGlaciers are rivers of ice.".getBytes(UTF_8)), "a new note is added");
        isTrue(!w.upsert("Notes/ice.md", "Ice is frozen water.\n\nGlaciers are rivers of ice.".getBytes(UTF_8)), "the same bytes change nothing");
        equal("Notes/ice.md", w.state().docs().get(0).origin(), "it remembers where it came from");
        equal(null, w.applicable(0), "nothing to write back yet");

        w.edit(0, 1, "Glaciers are slow rivers of ice.");
        Workspace.Applicable a = w.applicable(0);
        isTrue(a != null && a.origin().equals("Notes/ice.md") && a.text().contains("slow rivers"), "an edit of a note can be written back");
        equal(w.origins().get("Notes/ice.md"), a.baseSha256(), "against the version it was made on");

        w.upsert("Notes/ice.md", "Ice is frozen water, and it floats.\n\nGlaciers are rivers of ice.".getBytes(UTF_8));
        isTrue(w.state().docs().get(0).stale(), "the note changed under the edit: the edit is kept, marked stale");
        isTrue(w.text(0).contains("slow rivers"), "and still in use until you decide");
        w.upsert("Notes/ice.md", w.text(0).getBytes(UTF_8));
        isTrue(!w.state().docs().get(0).edited(), "once the note says what the edit said, the edit is done");

        w.add("upload.txt", "Uploaded text.".getBytes(UTF_8));
        w.edit(1, 0, "Uploaded and edited.");
        equal(null, w.applicable(1), "an uploaded file has no note to write back to");
        isTrue(w.removeOrigin("Notes/ice.md"), "a deleted note leaves");
        equal(List.of("upload.txt"), w.state().docs().stream().map(Workspace.DocInfo::name).toList(), "the upload stays");
    }

    @Test void convertedFilesKeepBothFingerprints() throws Exception {
        Workspace w = new Workspace();
        byte[] docx;
        try (var in = WorkspaceTest.class.getResourceAsStream("/convert/pandoc.docx")) { docx = in.readAllBytes(); }
        Workspace.DocInfo d = w.add("glaciers.docx", docx);
        equal("docx", d.format(), "converted from Word");
        isTrue(!d.sha256().equals(d.sourceSha256()), "the text's hash and the file's hash differ");
        equal(java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(docx)), d.sourceSha256(),
                "the file's hash matches sha256sum of the .docx");
        isTrue(w.text(0).startsWith("# Glaciers and valleys"), "Water reads the Markdown");
        equal(null, w.applicable(0), "a converted file is never written back");
    }

    @Test void sandboxUndoRestoresEditsAndMarks() throws Exception {
        Workspace w = sample();
        isTrue(!w.canUndo(), "nothing to undo initially");
        String orig = w.text(0);

        w.edit(0, 0, "Modified river sentence.");
        isTrue(w.canUndo(), "undo available after edit");
        isTrue(w.text(0).startsWith("Modified river"), "edit applied");

        w.mark(0, 2, "pin");
        equal(1, w.state().pinned(), "pin applied");

        isTrue(w.undo(), "undo pin");
        equal(0, w.state().pinned(), "pin undone");
        isTrue(w.text(0).startsWith("Modified river"), "edit still present");

        isTrue(w.undo(), "undo edit");
        equal(orig, w.text(0), "original text restored");
        isTrue(!w.canUndo(), "undo stack empty");
        isTrue(!w.undo(), "extra undo returns false");
    }

    @Test void compileV2UsesTokenBudgetAutoElbowAndFrontier() throws Exception {
        Workspace w = sample();
        var opts = Workspace.CompileOptions.defaults("");
        Workspace.CompileV2Report r = w.compileV2(opts);
        isTrue(r.autoBudget(), "auto-elbow active when budgetTokens <= 0");
        isTrue(r.elbowTokens() > 0 && r.usedTokens() <= r.budgetTokens(), "used tokens within resolved elbow budget");
        isTrue(!r.frontier().isEmpty(), "frontier trace populated");
        isTrue(r.elbowIndex() >= 0 && r.elbowIndex() < r.frontier().size(), "elbow index in range");
        // Frontier cumulative weights and costs are strictly non-decreasing.
        long prevCost = 0, prevWeight = 0;
        for (Workspace.FrontierStep step : r.frontier()) {
            isTrue(step.cumulativeTokens() > prevCost, "frontier tokens strictly grow");
            isTrue(step.cumulativeWeight() >= prevWeight, "frontier coverage monotonic");
            prevCost = step.cumulativeTokens();
            prevWeight = step.cumulativeWeight();
        }
    }

    @Test void cleanAnalysisCacheReusesCleanWorkAcrossCompiles() throws Exception {
        Workspace w = sample();
        CompileReport first = w.compile(200, 8, 0.5, "rivers", false);
        CompileReport second = w.compile(400, 8, 0.5, "oceans", false);
        // Same underlying cached Bloom filter metadata across different budgets/purposes!
        equal(first.engine().bloom().probedFpr(), second.engine().bloom().probedFpr(), "cached clean analysis reused");
    }

    @Test void driftRadarFindsAndResolvesConflictingDraftsWithUndo() throws Exception {
        Workspace w = new Workspace();
        w.add("spec_v1.md", "The public API rate limit is strictly 100 requests per minute for every standard account tier.\n".getBytes(UTF_8));
        w.add("spec_v2.md", "The public API rate limit is strictly 500 requests per minute for every standard account tier.\n".getBytes(UTF_8));
        w.add("secret.md", "The public API rate limit is strictly 900 requests per minute for every standard account tier.\n".getBytes(UTF_8));
        w.setLocked(2, true); // locked documents must never appear in drift reports

        Workspace.DriftReport before = w.drift();
        equal(1, before.conflicts(), "one conflict between unlocked specs");
        equal(0, before.pairs().get(0).docA(), "doc 0");
        equal(1, before.pairs().get(0).docB(), "doc 1");

        // Resolve by keeping v2 (drops v1 in sandbox).
        isTrue(w.resolveDrift(0, 0, 1, 0, "keepB"), "resolved");
        equal(0, w.drift().conflicts(), "conflict cleared after keeping v2");
        CompileReport compiled = w.compile(200, 30, 0.5, "", false);
        isTrue(compiled.text().contains("500") && !compiled.text().contains("100"), "only v2 enters compiled context");

        // Undo restores the dropped paragraph cleanly.
        isTrue(w.undo(), "undo resolution");
        equal(1, w.drift().conflicts(), "conflict returns after undo");
    }

    /** Phase 0 concurrency proof: parallel compiles + searches stay safe alongside live edits. */
    @Test void parallelCompilesAndEditsStaySafe() throws Exception {
        Workspace w = sample();
        java.util.concurrent.ExecutorService exec = java.util.concurrent.Executors.newFixedThreadPool(4);
        java.util.concurrent.atomic.AtomicReference<Throwable> error = new java.util.concurrent.atomic.AtomicReference<>();
        java.util.List<java.util.concurrent.Future<?>> tasks = new java.util.ArrayList<>();
        for (int t = 0; t < 3; t++) {
            final int reader = t;
            tasks.add(exec.submit(() -> {
                try {
                    for (int i = 0; i < 40; i++) {
                        CompileReport cr = w.compile(25 + (i % 4) * 15, 8, 0.5, reader == 0 ? "water" : "", false);
                        isTrue(cr.used() <= cr.budget(), "budget invariant under concurrency");
                        w.search("water", 10);
                        w.checkAnswer("Notes say \"Rivers carry fresh water from the mountains\".");
                    }
                } catch (Throwable ex) { error.compareAndSet(null, ex); }
            }));
        }
        tasks.add(exec.submit(() -> {
            try {
                for (int i = 0; i < 15; i++) {
                    w.mark(0, 0, (i & 1) == 0 ? "pin" : "none");
                    w.edit(0, 2, "Glaciers store fresh water as ancient ice revision " + i + ".");
                    w.undo();
                }
            } catch (Throwable ex) { error.compareAndSet(null, ex); }
        }));
        for (var f : tasks) f.get();
        exec.shutdownNow();
        if (error.get() != null) throw new AssertionError("concurrency failure", error.get());
    }

    @Test void queryScopeFiltersFilesInCompileAndCompileV2() throws Exception {
        Workspace w = new Workspace();
        w.add("spec_v1.md", "The rate limit is 100 requests per minute for standard users.\n".getBytes(UTF_8));
        w.add("spec_v2.md", "The rate limit is 500 requests per minute for standard users.\n".getBytes(UTF_8));
        w.add("notes.txt", "Rate limit metrics are logged every hour.\n".getBytes(UTF_8));

        CompileReport onlyV2 = w.compile(500, 30, 0.5, "@spec_v2.md what is the rate limit?", false);
        isTrue(onlyV2.text().contains("500") && !onlyV2.text().contains("100") && !onlyV2.text().contains("logged"),
                "only @spec_v2.md included: " + onlyV2.text());
        equal("what is the rate limit?", onlyV2.purpose(), "@file stripped from question");

        CompileReport excludeV1 = w.compile(500, 30, 0.5, "-@spec_v1 what is the rate limit?", false);
        isTrue(!excludeV1.text().contains("100") && excludeV1.text().contains("500"),
                "-@spec_v1 excluded: " + excludeV1.text());

        Workspace.CompileV2Report v2Only = w.compileV2(Workspace.CompileOptions.defaults("@notes.txt rate limit"));
        isTrue(v2Only.base().text().contains("logged") && !v2Only.base().text().contains("500"),
                "compileV2 honors @file scope: " + v2Only.base().text());
    }

    @Test void secretLocationsReportLineNumbersWithoutExposingValues() throws Exception {
        Workspace w = new Workspace();
        w.add("env.txt", "line one safe\nline two safe\napi_key = sk_live_51HxYzAbCdEfGhIjKlMnOpQr\nline four safe\n".getBytes(UTF_8));
        w.add("locked.txt", "api_key = sk_live_99ZzYyXxWwVvUuTtSsRrQqPp\n".getBytes(UTF_8));
        w.setLocked(1, true);

        List<Workspace.SecretHint> hints = w.secretLocations();
        equal(1, hints.size(), "only unlocked doc secrets listed");
        equal("env.txt", hints.get(0).docName(), "doc name");
        equal(3, hints.get(0).line(), "1-based line number");
        isTrue(!hints.get(0).kind().contains("sk_live"), "kind never contains raw secret value");
        equal("keepB", water.clean.DriftRadar.suggestNewer("spec_v1.md", 0, "spec_v2.md", 1), "v2 suggested over v1");
        equal("keepA", water.clean.DriftRadar.suggestNewer("report_final.md", 0, "report_draft.md", 1), "final suggested over draft");
    }
}
