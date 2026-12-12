package pro.sketchware.ai;

import java.util.function.BooleanSupplier;

/**
 * Hand-off between the AI agent (background thread) and the project's real build (DesignActivity.BuildTask).
 * The agent calls {@link #arm()} and starts a build; the build reports back with {@link #finish}.
 */
public final class AiBuildBridge {

    public static final class Outcome {
        public final boolean ok;
        public final String log;

        Outcome(boolean ok, String log) {
            this.ok = ok;
            this.log = log == null ? "" : log;
        }
    }

    private static final Object LOCK = new Object();
    private static boolean armed;
    private static Outcome outcome;

    private AiBuildBridge() {
    }

    /** The next build is started by the AI: it must not be installed, and its result is reported to {@link #await}. */
    public static void arm() {
        synchronized (LOCK) {
            armed = true;
            outcome = null;
        }
    }

    public static void disarm() {
        synchronized (LOCK) {
            armed = false;
            LOCK.notifyAll();
        }
    }

    /** Called by the build when it succeeded. @return true if the AI asked for this build (so: don't install) */
    public static boolean finishSuccessIfArmed() {
        synchronized (LOCK) {
            if (!armed) return false;
            armed = false;
            outcome = new Outcome(true, "");
            LOCK.notifyAll();
            return true;
        }
    }

    /** Called by the build when it failed or was cancelled. Does nothing if the AI didn't start this build. */
    public static void finish(boolean ok, String log) {
        synchronized (LOCK) {
            if (!armed) return;
            armed = false;
            outcome = new Outcome(ok, log);
            LOCK.notifyAll();
        }
    }

    /** Waits for the armed build to end. Returns null on timeout or cancel. */
    public static Outcome await(long timeoutMs, BooleanSupplier cancelled) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        synchronized (LOCK) {
            while (outcome == null) {
                if (cancelled != null && cancelled.getAsBoolean()) return null;
                long left = deadline - System.currentTimeMillis();
                if (left <= 0) return null;
                LOCK.wait(Math.min(left, 500));
            }
            Outcome o = outcome;
            outcome = null;
            return o;
        }
    }
}
