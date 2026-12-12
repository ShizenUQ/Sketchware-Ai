package pro.sketchware.ai;

import java.util.Locale;

/** Decides which AI errors are worth retrying (busy server, rate limit, flaky network). Pure Java. */
public final class AiRetry {

    public static final int MAX_RETRIES = 5;
    private static final long[] DELAYS_MS = {3000, 6000, 12000, 20000, 30000};

    /** Tests set this to 0 to skip the waiting. */
    public static volatile double delayScale = 1.0;

    private AiRetry() {
    }

    public static boolean isTransient(String error) {
        if (error == null) return false;
        String e = error.toLowerCase(Locale.ROOT);
        if (e.contains("http 429") || e.contains("http 500") || e.contains("http 502") || e.contains("http 503")
                || e.contains("http 504") || e.contains("http 529") || e.contains("http 408")) return true;
        return e.contains("overloaded") || e.contains("high demand") || e.contains("try again later")
                || e.contains("temporarily") || e.contains("rate limit") || e.contains("unavailable")
                || e.contains("timeout") || e.contains("timed out") || e.contains("connection reset")
                || e.contains("unexpected end of stream") || e.contains("failed to connect")
                || e.contains("software caused connection abort") || e.contains("stream was reset")
                || e.contains("unable to resolve host");
    }

    /** @param attempt 1 = first retry */
    public static long delayMs(int attempt) {
        return (long) (DELAYS_MS[Math.max(0, Math.min(attempt - 1, DELAYS_MS.length - 1))] * delayScale);
    }
}
