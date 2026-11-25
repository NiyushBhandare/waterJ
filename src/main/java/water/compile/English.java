package water.compile;

import java.util.Set;

/**
 * What counts as a topic in English text.
 *
 * <p>Function words ("the", "isn't", "would") carry no topic. Everything else is reduced to a
 * base form so that "river", "rivers" and "river's" are one topic rather than three. The plural
 * rules are Harman's S-stemmer (1991): three suffix rules, chosen because it only ever touches
 * plurals. It is deliberately conservative: "running" and "ran" stay separate, and an odd word
 * like "news" becomes "new". This affects only which topics Compile counts. Search and
 * duplicate detection always use the exact words.
 */
public final class English {

    private static final Set<String> STOPWORDS = Set.of((
            "a about above after again against all also am an and any are as at be because been before "
            + "being below between both but by can cannot could did do does doing down during each either "
            + "few for from further had has have having he her here hers herself him himself his how i if "
            + "in into is it its itself just may me might more most must my myself neither no nor not now "
            + "of off on once only or other our ours ourselves out over own same shall she should so some "
            + "such than that the their theirs them themselves then there these they this those through to "
            + "too under until up upon us very was we were what when where whether which while who whom "
            + "whose why will with would yet you your yours yourself yourselves "
            // Contractions are single tokens, so they need listing too.
            + "i'm i've i'll i'd you're you've you'll you'd he's he'll he'd she's she'll she'd it's it'll "
            + "we're we've we'll we'd they're they've they'll they'd that's there's here's what's who's "
            + "let's isn't aren't wasn't weren't hasn't haven't hadn't doesn't don't didn't won't wouldn't "
            + "can't couldn't shouldn't mustn't mightn't needn't shan't ain't").split(" "));

    private English() {}

    /** The topic a (lowercased) word stands for, or null if it is a function word. */
    public static String topic(String word) {
        if (STOPWORDS.contains(word)) return null;
        String base = word.endsWith("'s") ? word.substring(0, word.length() - 2)
                : word.endsWith("'") ? word.substring(0, word.length() - 1) : word;
        if (base.isEmpty() || STOPWORDS.contains(base)) return null;
        return singular(base);
    }

    /** Harman's S-stemmer. The first rule whose suffix matches decides; exceptions leave the word alone. */
    static String singular(String w) {
        if (w.length() < 4) return w;                       // "gas", "bus", "yes": too short to judge
        if (w.endsWith("ies")) return endsWithAny(w, "eies", "aies") ? w : w.substring(0, w.length() - 3) + "y";
        if (w.endsWith("es")) return endsWithAny(w, "aes", "ees", "oes") ? w : w.substring(0, w.length() - 1);
        if (w.endsWith("s")) return endsWithAny(w, "us", "ss") ? w : w.substring(0, w.length() - 1);
        return w;
    }

    private static boolean endsWithAny(String w, String... suffixes) {
        for (String s : suffixes) if (w.endsWith(s)) return true;
        return false;
    }
}
