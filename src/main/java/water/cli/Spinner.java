package water.cli;

import java.io.PrintStream;

/**
 * A one-line activity indicator for work that takes longer than a blink: a ripple ({@code ~ ≈ ≋ ≈})
 * in the accent colour, a verb, and the seconds so far, e.g. {@code ≋ Skimming your library… 1.2s}.
 *
 * <p>It stays invisible for the first {@value #GRACE_MS} ms, so the fast paths (a compile is a
 * few milliseconds) never flash it, and it clears its own line when done. Off when the terminal
 * has no colour (piped output, {@code NO_COLOR}), where nothing should be redrawn.
 */
public final class Spinner implements AutoCloseable {

    private static final String[] FRAMES = {"~", "≈", "≋", "≈"};
    private static final long GRACE_MS = 140;
    private static final long FRAME_MS = 120;

    private final PrintStream out;
    private final Term term;
    private final String verb;
    private final long start = System.nanoTime();
    private final Thread thread;
    private volatile boolean done;
    private volatile boolean drawn;

    private Spinner(PrintStream out, Term term, String verb) {
        this.out = out;
        this.term = term;
        this.verb = verb;
        this.thread = new Thread(this::loop, "water-spinner");
        this.thread.setDaemon(true);
    }

    /** Starts a spinner; use in try-with-resources so it always clears. */
    public static Spinner start(PrintStream out, Term term, String verb) {
        Spinner s = new Spinner(out, term, verb);
        if (term.color()) s.thread.start();
        return s;
    }

    private void loop() {
        try {
            Thread.sleep(GRACE_MS);
            int f = 0;
            while (!done) {
                double secs = (System.nanoTime() - start) / 1e9;
                synchronized (out) {
                    if (done) break;
                    out.print("\r\u001B[2K" + term.accent(FRAMES[f % FRAMES.length]) + " " + verb + "… "
                            + term.dim(String.format("%.1fs", secs)));
                    out.flush();
                    drawn = true;
                }
                f++;
                Thread.sleep(FRAME_MS);
            }
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public void close() {
        done = true;
        thread.interrupt();
        try { thread.join(300); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        synchronized (out) {
            if (drawn) { out.print("\r\u001B[2K"); out.flush(); }
        }
    }
}
