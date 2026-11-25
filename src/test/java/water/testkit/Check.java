package water.testkit;

import java.util.Arrays;
import java.util.Objects;

/** Assertions. Each failure message says what was expected, what came back, and the context. */
public final class Check {

    private Check() {}

    public static void isTrue(boolean cond, String what) {
        if (!cond) throw new AssertionError(what);
    }

    public static void equal(Object expected, Object actual, String what) {
        if (!Objects.equals(expected, actual))
            throw new AssertionError(what + ": expected " + expected + ", got " + actual);
    }

    public static void equal(long expected, long actual, String what) {
        if (expected != actual) throw new AssertionError(what + ": expected " + expected + ", got " + actual);
    }

    public static void equal(int[] expected, int[] actual, String what) {
        if (!Arrays.equals(expected, actual))
            throw new AssertionError(what + ":\n  expected " + Arrays.toString(expected)
                    + "\n  got      " + Arrays.toString(actual));
    }

    public static void throwsA(Class<? extends Throwable> type, Runnable body, String what) {
        try {
            body.run();
        } catch (Throwable t) {
            if (type.isInstance(t)) return;
            throw new AssertionError(what + ": expected " + type.getSimpleName() + ", got " + t, t);
        }
        throw new AssertionError(what + ": expected " + type.getSimpleName() + ", nothing thrown");
    }
}
