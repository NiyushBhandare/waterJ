package water.cli;

import java.io.PrintStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Live terminal animation driver for the interactive {@link Repl} HUD.
 *
 * <p>Pins a 17-row Nordic 4-widget dashboard above an ANSI scroll region ({@code ESC[18;999r}) and
 * animates two elements at ~9 fps strictly inside the top HUD using DEC cursor save/restore
 * ({@code ESC 7} / {@code ESC 8}):
 * <ol>
 *   <li>A gently flowing ASCII water-ripple emblem in the top-left {@code water} panel.</li>
 *   <li>A living {@code cava}-style vertical bar spectrum in the bottom-left panel that breathes
 *       continuously and surges smoothly whenever a new compilation completes.</li>
 * </ol>
 *
 * <p>Disabled automatically when not on a real TTY, when {@code NO_COLOR} or {@code WATERJ_NO_ANIM}
 * is set, or when toggled off via {@code /animate}. Always restores cursor visibility and full
 * terminal scrolling on exit.
 */
public final class Animator implements AutoCloseable {

    public static final int HUD_ROWS = 17;
    private static final int TICK_MS = 110;
    private static final int BAR_COUNT = 18;

    private final PrintStream out;
    private final Term term;
    private final Object lock = new Object();
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean paused = new AtomicBoolean(false);

    private ScheduledExecutorService exec;
    private Thread shutdownHook;
    private int frame;
    private volatile double[] targetBars = new double[BAR_COUNT];
    private final double[] currentBars = new double[BAR_COUNT];
    private volatile double surge;

    public Animator(PrintStream out, Term term) {
        this.out = out;
        this.term = term;
        for (int i = 0; i < BAR_COUNT; i++) {
            targetBars[i] = 0.45 + 0.35 * Math.sin(i * 0.55);
            currentBars[i] = targetBars[i];
        }
    }

    public static boolean isEnabled(Term term) {
        return term.color() && System.getenv("WATERJ_NO_ANIM") == null;
    }

    /** Updates the target bar heights (normalized to [0.1, 1.0]) and triggers a smooth flow surge. */
    public void setSpectrum(List<Double> values, boolean triggerSurge) {
        double[] next = new double[BAR_COUNT];
        double max = 0.0;
        if (values != null) for (double v : values) if (v > max) max = v;
        for (int i = 0; i < BAR_COUNT; i++) {
            double base;
            if (values == null || values.isEmpty() || max <= 0.0) {
                base = 0.35 + 0.30 * Math.sin(i * 0.6);
            } else {
                double pos = (double) i / Math.max(1, BAR_COUNT - 1) * (values.size() - 1);
                int lo = (int) Math.floor(pos), hi = Math.min(values.size() - 1, lo + 1);
                double frac = pos - lo;
                base = (values.get(lo) * (1.0 - frac) + values.get(hi) * frac) / max;
            }
            next[i] = Math.max(0.14, Math.min(1.0, base));
        }
        targetBars = next;
        if (triggerSurge) surge = 1.0;
    }

    /** Clears screen, sets scroll region below the pinned HUD, and starts background animation. */
    public void start(Runnable drawStaticHud) {
        if (!isEnabled(term) || !running.compareAndSet(false, true)) return;
        synchronized (lock) {
            out.print("\u001B[2J\u001B[H");
            drawStaticHud.run();
            out.print("\u001B[" + (HUD_ROWS + 1) + ";999r");
            out.print("\u001B[" + (HUD_ROWS + 1) + ";1H");
            out.flush();
        }
        shutdownHook = new Thread(this::restoreTerminal);
        try { Runtime.getRuntime().addShutdownHook(shutdownHook); } catch (IllegalStateException ignored) { }

        exec = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "waterj-hud-anim");
            t.setDaemon(true);
            return t;
        });
        exec.scheduleAtFixedRate(this::tick, TICK_MS, TICK_MS, TimeUnit.MILLISECONDS);
    }

    /** Safely redraws the entire pinned top HUD (e.g., after compile, /library, /model, /budget). */
    public void redrawHud(Runnable drawStaticHud) {
        if (!running.get()) {
            drawStaticHud.run();
            return;
        }
        synchronized (lock) {
            out.print("\u001B7\u001B[?25l\u001B[1;1H");
            drawStaticHud.run();
            out.print("\u001B8\u001B[?25h");
            out.flush();
        }
    }

    /** Prints inside the scrolling prompt area synchronized with animation ticks. */
    public void printInScroll(Runnable writer) {
        synchronized (lock) {
            writer.run();
            out.flush();
        }
    }

    /** Toggles live animation pause/resume and returns the new active state. */
    public boolean toggle() {
        boolean nowPaused = !paused.get();
        paused.set(nowPaused);
        return !nowPaused;
    }

    public boolean active() { return running.get() && !paused.get(); }

    private void tick() {
        if (!running.get() || paused.get()) return;
        frame++;
        double[] tgt = targetBars;
        double s = surge;
        surge = Math.max(0.0, s * 0.84 - 0.02);

        List<Double> display = new ArrayList<>(BAR_COUNT);
        for (int i = 0; i < BAR_COUNT; i++) {
            double wave = 0.16 * Math.sin(frame * 0.28 + i * 0.48)
                    + 0.09 * Math.cos(frame * 0.19 - i * 0.31);
            double boost = s * 0.35 * Math.sin(Math.max(0.0, Math.min(Math.PI, (i - (1.0 - s) * BAR_COUNT) * 0.45 + 1.2)));
            double desired = Math.max(0.08, Math.min(1.0, tgt[i] + wave + boost));
            currentBars[i] = currentBars[i] * 0.55 + desired * 0.45;
            display.add(currentBars[i]);
        }

        List<String> art = waterFrame(frame);
        List<String> bars = term.verticalBars(display, 4, BAR_COUNT);

        synchronized (lock) {
            if (!running.get()) return;
            // Save cursor, hide cursor, repaint ONLY the 7-row water art (rows 2..8, col 3)
            // and 4-row vertical spectrum (rows 11..14, col 3), then restore cursor seamlessly.
            StringBuilder sb = new StringBuilder(1024);
            sb.append("\u001B7\u001B[?25l");
            for (int r = 0; r < art.size(); r++) {
                sb.append("\u001B[").append(2 + r).append(";3H").append(art.get(r));
            }
            for (int r = 0; r < bars.size(); r++) {
                sb.append("\u001B[").append(11 + r).append(";3H").append(bars.get(r));
            }
            sb.append("\u001B8\u001B[?25h");
            out.print(sb);
            out.flush();
        }
    }

    /** Generates one 7x16 shimmering Nordic liquid ripple frame using strictly 1-column glyphs. */
    public List<String> waterFrame(int f) {
        String[] phases = {"~ - ~ ", "- ~ - ", "≈ ~ - ", "~ ≈ ~ ", "- ~ ≈ ", "~ - ≈ "};
        String w1 = phases[f % phases.length];
        String w2 = phases[(f + 2) % phases.length];
        String w3 = phases[(f + 4) % phases.length];
        String drop = switch (f % 6) {
            case 0 -> "  .  ";
            case 1 -> "  :  ";
            case 2 -> "  o  ";
            case 3 -> "  ·  ";
            case 4 -> "  :  ";
            default -> "  .  ";
        };
        return List.of(
                term.dim("     " + drop + "      "),
                term.lavender("    .:/++\\:.    "),
                term.cyan("  :/ " + w1 + " \\:  "),
                term.accent("  :+ " + w2 + " +:  "),
                term.ice("  :+ " + w3 + " +:  "),
                term.cyan("  '\\ " + w1 + " /'  "),
                term.dim("     '::::'     "));
    }

    @Override public void close() {
        if (!running.compareAndSet(true, false)) return;
        if (exec != null) exec.shutdownNow();
        if (shutdownHook != null) {
            try { Runtime.getRuntime().removeShutdownHook(shutdownHook); } catch (IllegalStateException ignored) { }
        }
        restoreTerminal();
    }

    private void restoreTerminal() {
        synchronized (lock) {
            out.print("\u001B[r\u001B[?25h");
            out.flush();
        }
    }
}
