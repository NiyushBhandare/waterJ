package water.compile;

import static water.testkit.Check.equal;
import static water.testkit.Check.isTrue;

import java.util.List;
import water.testkit.Test;

class QueryScopeTest {

    @Test void parsesIncludeAndExcludeDirectivesCleanly() {
        QueryScope s = QueryScope.parse("how do @glaciers.txt valleys form -@old.md, please?");
        equal("how do valleys form please?", s.cleanQuestion(), "directives stripped from clean question");
        equal(List.of("glaciers.txt"), s.include(), "include list");
        equal(List.of("old.md"), s.exclude(), "exclude list");
        isTrue(s.hasFilters(), "has filters");

        isTrue(s.allows("notes/glaciers.txt"), "matches by basename");
        isTrue(s.allows("glaciers.txt"), "matches exact");
        isTrue(!s.allows("old.md"), "excluded");
        isTrue(!s.allows("rivers.txt"), "not in include list");
    }

    @Test void excludeOverridesIncludeAndMatchesStem() {
        QueryScope s = QueryScope.parse("-@draft what is the rate limit?");
        equal("what is the rate limit?", s.cleanQuestion(), "clean question");
        isTrue(s.allows("spec.md"), "non-excluded allowed");
        isTrue(!s.allows("docs/draft.md"), "excluded by stem");

        QueryScope conflict = QueryScope.parse("@spec -@spec rate limit");
        isTrue(!conflict.allows("spec.md"), "exclude always wins over include");
    }

    @Test void plainQuestionHasNoFilters() {
        QueryScope s = QueryScope.parse("What are Bloom filters?");
        equal("What are Bloom filters?", s.cleanQuestion(), "unchanged");
        isTrue(!s.hasFilters(), "no filters");
        isTrue(s.allows("anything.pdf"), "everything allowed");
    }
}
