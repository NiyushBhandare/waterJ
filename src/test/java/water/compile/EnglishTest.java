package water.compile;

import static water.testkit.Check.equal;

import water.testkit.Test;

class EnglishTest {

    @Test void functionWordsAreNotTopics() {
        for (String w : new String[] {"the", "and", "would", "themselves", "isn't", "it's", "they'd", "can't", "cannot", "whose", "let's"})
            equal(null, English.topic(w), w);
    }

    @Test void pluralsAndPossessivesShareATopic() {
        equal("river", English.topic("river"), "base form");
        equal("river", English.topic("rivers"), "plural");
        equal("river", English.topic("river's"), "possessive");
        equal("river", English.topic("rivers'"), "plural possessive");
        equal("story", English.topic("stories"), "-ies");
        equal("wave", English.topic("waves"), "-es keeps the e");
        equal("glacier", English.topic("glaciers"), "-s");
    }

    /** Endings that look plural but are not: the rules' exceptions leave these alone. */
    @Test void wordsThatOnlyLookPluralAreLeftAlone() {
        for (String w : new String[] {"glass", "process", "virus", "campus", "gas", "bus", "yes", "water", "sea"})
            equal(w, English.topic(w), w);
    }

    @Test void possessiveOfAFunctionWordIsStillNotATopic() {
        equal(null, English.topic("who's"), "listed contraction");
        equal(null, English.topic("its'"), "its + apostrophe");
        equal(null, English.topic("'"), "nothing left");
    }

    /** Known, accepted imperfections: the price of rules simple enough to state in three lines. */
    @Test void documentedLimits() {
        equal("new", English.topic("news"), "news loses its s");
        equal("trees", English.topic("trees"), "-ees is an exception, so trees and tree stay apart");
        equal("shoes", English.topic("shoes"), "-oes too");
        equal("ran", English.topic("ran"), "verb forms are not merged");
        equal("running", English.topic("running"), "no -ing stripping");
    }
}
