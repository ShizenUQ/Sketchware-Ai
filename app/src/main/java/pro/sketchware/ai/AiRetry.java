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

    /** Waiting won't help: the daily free quota is used up, the model has no free quota, or the account has no credit. */
    public static boolean isQuotaExhausted(String error) {
        if (error == null) return false;
        String e = error.toLowerCase(Locale.ROOT);
        return e.contains("perday") || e.contains("per day") || e.contains("per_day") || e.contains("daily")
                || e.contains("limit: 0") || e.contains("insufficient_quota");
    }

    /** Seconds the server asked us to wait ("retry in 12.3s", "retryDelay": "12s", "retry after 20 seconds"), or -1. */
    public static long serverDelayMs(String error) {
        if (error == null) return -1;
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("(?i)retry(?:Delay)?\\W{0,4}(?:in|after)?\\W{0,4}(\\d+(?:\\.\\d+)?)\\s*(ms|s|sec|seconds)?")
                .matcher(error);
        if (!m.find()) return -1;
        try {
            double v = Double.parseDouble(m.group(1));
            boolean ms = "ms".equalsIgnoreCase(m.group(2));
            return (long) (ms ? v : v * 1000);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /** Plain advice for a final rate-limit failure. */
    public static String advice(String error) {
        if (error == null) return "";
        String e = error.toLowerCase(Locale.ROOT);
        if (!e.contains("429") && !e.contains("quota") && !e.contains("rate limit")) return "";
        if (e.contains("perday") || e.contains("per day") || e.contains("daily"))
            return "\n\nYour free DAILY limit for this model is used up. Wait until it resets (usually midnight Pacific time) or pick another model (More → Model for this project).";
        if (e.contains("limit: 0"))
            return "\n\nThis model has no free quota on your key. Pick another model (More → Model for this project), for example gemini-2.5-flash.";
        if (e.contains("insufficient_quota"))
            return "\n\nThis key has no credit left. Add credit with your provider or use another key.";
        return "\n\nThe free tier allows only a few requests per minute. Wait a minute and send \"continue\", or pick a model with a bigger limit.";
    }

    public static boolean isTransient(String error) {
        if (error == null) return false;
        if (isQuotaExhausted(error)) return false;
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

    /** Our own back-off, but never shorter than what the server asked for (capped at 65 s). */
    public static long delayMs(int attempt, String error) {
        long ours = delayMs(attempt);
        long server = serverDelayMs(error);
        if (server < 0) return ours;
        return Math.max(ours, (long) (Math.min(server + 1000, 65000) * delayScale));
    }
}
