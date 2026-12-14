package pro.sketchware.ai;

import com.google.gson.JsonObject;

import java.util.Locale;

/** "Thinking" level: how long a model may reason before answering. Pure Java. */
public final class AiThinking {
    public static final String AUTO = "auto", OFF = "off", LOW = "low", HIGH = "high";
    public static final String[] LEVELS = {LOW, OFF, HIGH, AUTO};
    public static final String[] LABELS = {
            "Low (recommended, fast)", "Off / minimum (fastest)", "High (slow, for hard bugs)", "Auto (model decides)"};

    private AiThinking() {
    }

    public static String normalize(String s) {
        if (s == null) return LOW;
        s = s.trim().toLowerCase(Locale.ROOT);
        return s.equals(AUTO) || s.equals(OFF) || s.equals(LOW) || s.equals(HIGH) ? s : LOW;
    }

    public static String label(String level) {
        level = normalize(level);
        for (int i = 0; i < LEVELS.length; i++) if (LEVELS[i].equals(level)) return LABELS[i];
        return LABELS[0];
    }

    /** generationConfig.thinkingConfig for the Gemini API, or null = send nothing. */
    public static JsonObject gemini(String model, String level) {
        level = normalize(level);
        if (model == null) return null;
        String m = model.toLowerCase(Locale.ROOT);
        boolean pro = m.contains("pro");
        JsonObject cfg = new JsonObject();
        java.util.regex.Matcher gv = java.util.regex.Pattern.compile("gemini-(\\d+)").matcher(m);
        int major = gv.find() ? Integer.parseInt(gv.group(1)) : 0;
        if (level.equals(AUTO)) {
            // model decides how long to think, but we still ask it to show its thoughts
            if (major >= 3 || m.contains("gemini-2.5")) cfg.addProperty("includeThoughts", true);
            return cfg.size() == 0 ? null : cfg;
        }
        if (major >= 3) {
            // Gemini 3: levels. Pro can't go below "low".
            cfg.addProperty("thinkingLevel", level.equals(HIGH) ? "high" : level.equals(OFF) && !pro ? "minimal" : "low");
            if (!(level.equals(OFF) && !pro)) cfg.addProperty("includeThoughts", true);
            return cfg;
        }
        if (m.contains("gemini-2.5")) {
            // Gemini 2.5: token budget. Pro can't be switched off (minimum 128).
            int budget = level.equals(HIGH) ? -1 : level.equals(LOW) ? 1024 : (pro ? 128 : 0);
            cfg.addProperty("thinkingBudget", budget);
            if (budget != 0) cfg.addProperty("includeThoughts", true); // short summaries of its reasoning, shown live
            return cfg;
        }
        return null;
    }

    /** reasoning_effort for OpenAI-compatible servers, or null = send nothing. */
    public static String openAiEffort(String level) {
        level = normalize(level);
        if (level.equals(AUTO)) return null;
        return level.equals(OFF) ? "minimal" : level;
    }

    /** true if a server error says it doesn't understand the thinking setting (then we retry without it). */
    public static boolean rejected(String err) {
        if (err == null) return false;
        String l = err.toLowerCase(Locale.ROOT);
        return l.contains("thinking") || l.contains("reasoning") || l.contains("thought") || l.contains("extra_body");
    }
}
