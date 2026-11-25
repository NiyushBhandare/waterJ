package water.api;

import static water.testkit.Check.equal;
import static water.testkit.Check.isTrue;
import static water.testkit.Check.throwsA;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import water.testkit.Test;

class JsonTest {

    public record Point(int x, double y, String label, List<int[]> spans) {}

    @Test void scalars() {
        equal("null", Json.write(null), "null");
        equal("true", Json.write(true), "boolean");
        equal("-42", Json.write(-42), "int");
        equal("9007199254740993", Json.write(9007199254740993L), "long keeps every digit");
        equal("0.5", Json.write(0.5), "double");
        equal("null", Json.write(Double.NaN), "NaN has no JSON form");
        equal("null", Json.write(Double.POSITIVE_INFINITY), "nor has infinity");
    }

    @Test void stringsAreEscaped() {
        equal("\"a\\\"b\\\\c\"", Json.write("a\"b\\c"), "quote and backslash");
        equal("\"\\n\\r\\t\\u0000\\u001f\"", Json.write("\n\r\t\u0000\u001f"), "control characters");
        equal("\"\\u2028\\u2029\"", Json.write("\u2028\u2029"), "line separators that break JavaScript");
        equal("\"caf\u00e9 \u2014 \ud83c\udf0a\"", Json.write("caf\u00e9 \u2014 \ud83c\udf0a"), "ordinary Unicode passes through");
        equal("\"\\ud83c\"", Json.write("\ud83c"), "a lone surrogate is escaped, not emitted raw");
    }

    /** Even if a response were ever pasted into a page, it could not close a tag or open one. */
    @Test void htmlSignificantCharactersAreEscaped() {
        equal("\"\\u003c/script\\u003e\\u003cimg src=x onerror=alert(1)\\u003e \\u0026amp;\"",
                Json.write("</script><img src=x onerror=alert(1)> &amp;"), "markup");
    }

    @Test void containersAndRecords() {
        equal("[]", Json.write(List.of()), "empty list");
        equal("{}", Json.write(Map.of()), "empty map");
        equal("[1,[2,3],\"x\",null]", Json.write(Arrays.asList(1, new int[] {2, 3}, "x", null)), "mixed list");
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("a\"b", 1);
        m.put("nested", Map.of("k", List.of(true)));
        equal("{\"a\\\"b\":1,\"nested\":{\"k\":[true]}}", Json.write(m), "map keys are escaped too");
        equal("{\"x\":1,\"y\":2.5,\"label\":\"p\",\"spans\":[[0,4]]}",
                Json.write(new Point(1, 2.5, "p", List.of(new int[] {0, 4}))), "record");
    }

    @Test void refusesUnknownTypes() {
        throwsA(IllegalArgumentException.class, () -> Json.write(new Object()), "plain object");
        throwsA(IllegalArgumentException.class, () -> Json.write(List.of(new StringBuilder("ok"), Thread.currentThread())), "nested");
    }

    @Test void parsesValidJsonAndRoundTrips() {
        equal(null, Json.parse("  null "), "null");
        equal(Boolean.TRUE, Json.parse("true"), "true");
        equal(Boolean.FALSE, Json.parse("false"), "false");
        equal(-42L, Json.parse("-42"), "negative int");
        equal(9007199254740993L, Json.parse("9007199254740993"), "exact long");
        equal(1.5e-2, Json.parse("1.5e-2"), "exponent double");
        equal("a\"b\\c\n\t\u00e9\ud83c\udf0a", Json.parse("\"a\\\"b\\\\c\\n\\t\\u00e9\\ud83c\\udf0a\""), "escapes + surrogate pair");

        Map<String, Object> obj = new LinkedHashMap<>();
        obj.put("name", "waterj");
        obj.put("budget", 1500L);
        obj.put("enabled", true);
        obj.put("tags", List.of("local", "deterministic"));
        obj.put("empty", Map.of());
        Object parsed = Json.parse(Json.write(obj));
        equal(obj, parsed, "structured round-trip");
    }

    @Test void parserEnforcesStrictSyntaxAndBounds() {
        // Depth bomb refused cleanly without StackOverflowError
        String deep = "[".repeat(40) + "]".repeat(40);
        throwsA(Json.ParseException.class, () -> Json.parse(deep, 16, 10_000), "depth cap");
        // Byte cap refused
        throwsA(Json.ParseException.class, () -> Json.parse("\"" + "a".repeat(200) + "\"", 16, 100), "byte cap");
        // Malformed inputs
        for (String bad : List.of("", " ", "{", "[", "{\"a\":1", "[1,]", "{\"a\":1,}", "01", "-01", "1.", "1e",
                "\"unterminated", "\"raw\nnewline\"", "\"\\x20\"", "\"\\u123\"", "tru", "true false", "1e999999")) {
            throwsA(Json.ParseException.class, () -> Json.parse(bad), "malformed rejected: " + bad);
        }
    }

    @Test void fuzzParserNeverCrashesAndRoundTripsRandomTrees() {
        Random rng = new Random(493L);
        for (int i = 0; i < 150; i++) {
            Object tree = randomJson(rng, 0);
            String encoded = Json.write(tree);
            equal(tree, Json.parse(encoded), "round-trip random tree " + i);
        }
        // Hostile random byte/char noise must either parse validly or throw ParseException (never crash).
        String alphabet = "{}[]\":,0123456789-eE.tfn\\uab \n\t";
        for (int i = 0; i < 400; i++) {
            int len = rng.nextInt(40);
            StringBuilder sb = new StringBuilder(len);
            for (int j = 0; j < len; j++) sb.append(alphabet.charAt(rng.nextInt(alphabet.length())));
            try {
                Json.parse(sb.toString(), 8, 1024);
            } catch (Json.ParseException expected) {
                isTrue(expected.getMessage() != null && !expected.getMessage().isEmpty(), "clean error");
            }
        }
    }

    private static Object randomJson(Random rng, int depth) {
        int kind = depth >= 3 ? rng.nextInt(4) : rng.nextInt(6);
        return switch (kind) {
            case 0 -> null;
            case 1 -> rng.nextBoolean();
            case 2 -> (long) (rng.nextInt(2000) - 1000);
            case 3 -> "s" + rng.nextInt(100) + (rng.nextBoolean() ? "\n\"<>&" : "");
            case 4 -> {
                List<Object> list = new ArrayList<>();
                for (int i = rng.nextInt(4); i > 0; i--) list.add(randomJson(rng, depth + 1));
                yield list;
            }
            default -> {
                Map<String, Object> map = new LinkedHashMap<>();
                for (int i = rng.nextInt(4); i > 0; i--) map.put("k" + i, randomJson(rng, depth + 1));
                yield map;
            }
        };
    }
}
