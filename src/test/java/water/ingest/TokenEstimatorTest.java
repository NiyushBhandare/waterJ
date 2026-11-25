package water.ingest;

import static water.testkit.Check.equal;
import static water.testkit.Check.isTrue;
import static water.testkit.Check.throwsA;

import water.testkit.Test;

class TokenEstimatorTest {

    @Test void emptyAndNullGiveZero() {
        equal(0, TokenEstimator.estimate(null), "null");
        equal(0, TokenEstimator.estimate(""), "empty");
        equal(0, TokenEstimator.estimate("hello", 3, 3), "empty range");
    }

    @Test void proseTracksBpeDensity() {
        String prose = "Glaciers carve deep valleys from solid rock over thousands of years.";
        int words = prose.split("\\s+").length; // 11 words
        int est = TokenEstimator.estimate(prose);
        isTrue(est >= words && est <= words * 2, "prose tokens (" + est + ") close to 1.2-1.5x words (" + words + ")");
    }

    @Test void codeAndNumbersCostMoreThanWhitespaceWords() {
        String code = "getUserAuthTokenById(1234567890, \"https://api.example.com/v2/users\")";
        // Only 2 whitespace-separated chunks, but many BPE subtokens.
        int est = TokenEstimator.estimate(code);
        isTrue(est >= 12, "code & digits expand into subword tokens: got " + est);
    }

    @Test void rangeMatchesSubstringExactly() {
        String full = "prefix: camelCaseIdentifier 2026-11-20! suffix";
        int start = 8, end = 39;
        equal(TokenEstimator.estimate(full.substring(start, end)), TokenEstimator.estimate(full, start, end), "range matches substring");
    }

    @Test void handlesUnicodeCjkAndEmoji() {
        int cjk = TokenEstimator.estimate("\u6c34\u7cfb\u7edf\u7f16\u8bd1\u5668");
        isTrue(cjk >= 6, "each CJK ideograph counts as at least 1 token: " + cjk);
        isTrue(TokenEstimator.estimate("water \uD83D\uDCA7") >= 2, "emoji counted");
    }

    @Test void rejectsOutOfBoundsRange() {
        throwsA(IndexOutOfBoundsException.class, () -> TokenEstimator.estimate("abc", -1, 2), "negative start");
        throwsA(IndexOutOfBoundsException.class, () -> TokenEstimator.estimate("abc", 0, 5), "end past length");
    }
}
