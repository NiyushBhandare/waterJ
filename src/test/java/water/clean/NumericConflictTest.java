package water.clean;

import static water.testkit.Check.equal;
import static water.testkit.Check.isTrue;

import java.util.List;
import water.clean.NumericConflict.Conflict;
import water.clean.NumericConflict.Source;
import water.testkit.Test;

class NumericConflictTest {

    @Test void flagsConflictingNumbersDatesAndVersionsAcrossFiles() {
        List<Source> sources = List.of(
                new Source(0, "ops_v1.md", 0, "The public API rate limit is strictly 100 requests per minute. Request timeout = 30 seconds."),
                new Source(0, "ops_v1.md", 1, "Launch date: 2026-03-01 targeting Java version 17.0."),
                new Source(1, "ops_v2.md", 0, "Our rate limit is 500 req/min and request timeout: 120s."),
                new Source(1, "ops_v2.md", 1, "Launch date is 2026-04-15 targeting Java v21.0.")
        );

        List<Conflict> conflicts = NumericConflict.find(sources);
        equal(4, conflicts.size(), "all 4 disagreements caught (rate limit, timeout, launch date, Java version): " + conflicts);
        isTrue(conflicts.stream().anyMatch(c -> c.subject().equals("rate limit") && c.a().value().equals("100") && c.b().value().equals("500")),
                "rate limit 100 vs 500");
        isTrue(conflicts.stream().anyMatch(c -> c.subject().contains("timeout") && c.a().value().equals("30") && c.b().value().equals("120")),
                "timeout 30s vs 120s normalized");
        isTrue(conflicts.stream().anyMatch(c -> c.unit().equals("date") && c.a().value().equals("2026-03-01") && c.b().value().equals("2026-04-15")),
                "launch date conflict");
        isTrue(conflicts.stream().anyMatch(c -> c.unit().equals("version") && c.a().value().equals("17.0") && c.b().value().equals("21.0")),
                "version conflict");
    }

    @Test void agreesWhenValuesMatchAndIgnoresBareNumbers() {
        List<Source> clean = List.of(
                new Source(0, "a.md", 0, "Timeout is 30 seconds. See chapter 1 for details."),
                new Source(1, "b.md", 0, "Timeout: 30s. See chapter 2 for examples.")
        );
        equal(0, NumericConflict.find(clean).size(), "matching values and bare chapter numbers produce zero conflicts");
    }
}
