package pro.sketchware.ai;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Helpers for the model list fetched from a provider. Pure Java. */
public final class AiModels {

    private static final String[] PREFER = {
            "claude-sonnet", "claude-opus", "gpt-5", "gpt-4.1", "gpt-4o", "gemini-3", "gemini-2.5-pro", "gemini-pro",
            "deepseek-chat", "deepseek-v", "llama-3.3", "qwen"};
    private static final String[] AVOID = {
            "-mini", "nano", "lite", "flash", "haiku", "preview", "audio", "realtime", "image", "tts", "transcribe",
            "embed", "vision", "moderation", "search", "whisper", "dall", "instruct", "codex", "thinking-exp"};

    /** Models that can't chat/write code (images, speech, embeddings, research agents…): hidden from the pickers. */
    private static final String[] NOT_CHAT = {
            "image", "imagen", "tts", "audio", "embed", "veo", "deep-research", "computer-use", "antigravity", "robotics",
            "aqa", "native-audio", "live", "transcribe", "whisper", "moderation", "dall", "realtime", "lyria", "learnlm",
            "gemma", "nano-banana", "-vision", "rerank", "guard", "sora", "omni-moderation", "search-preview"};

    private AiModels() {
    }

    /** Only models that can write code, stable ones first, newest first inside each group. */
    public static List<String> chatModels(List<String> all) {
        List<String> stable = new ArrayList<>(), early = new ArrayList<>();
        if (all == null) return stable;
        for (String m : all) {
            String l = m.toLowerCase(Locale.ROOT);
            boolean bad = false;
            for (String n : NOT_CHAT) if (l.contains(n)) { bad = true; break; }
            if (bad) continue;
            boolean preview = l.contains("preview") || l.contains("exp") || l.matches(".*\\d{8}.*") || l.matches(".*-\\d{2}-\\d{4}.*");
            (preview ? early : stable).add(m);
        }
        Collections.sort(stable, Collections.reverseOrder());
        Collections.sort(early, Collections.reverseOrder());
        stable.addAll(early);
        if (stable.isEmpty()) return new ArrayList<>(all); // never hide everything
        return stable;
    }

    /** Puts the recommended model first. */
    public static List<String> recommendedFirst(List<String> models) {
        List<String> out = new ArrayList<>(models);
        String pick = pickDefault(models);
        if (pick != null && out.remove(pick)) out.add(0, pick);
        return out;
    }

    /** A good coding model from the list, or null if the list is empty. */
    public static String pickDefault(List<String> models) {
        if (models == null || models.isEmpty()) return null;
        // Gemini-only key (typical free tier): stable Flash is fast, free, and its thinking can be turned off
        boolean onlyGemini = true;
        for (String m : models) if (!m.toLowerCase(Locale.ROOT).contains("gemini")) { onlyGemini = false; break; }
        if (onlyGemini) {
            String best = null;
            double bestVer = -1;
            for (String m : models) {
                String l = m.toLowerCase(Locale.ROOT);
                if (!l.contains("flash") || l.contains("lite") || l.contains("preview")) continue;
                Matcher vm = Pattern.compile("gemini-(\\d+(?:\\.\\d+)?)").matcher(l);
                if (vm.find()) {
                    double v = Double.parseDouble(vm.group(1));
                    if (v > bestVer) {
                        bestVer = v;
                        best = m;
                    }
                }
            }
            if (best != null) return best;
        }
        for (String want : PREFER) {
            List<String> hits = new ArrayList<>();
            for (String m : models) {
                String l = m.toLowerCase(Locale.ROOT);
                if (!l.contains(want)) continue;
                boolean bad = false;
                for (String a : AVOID) if (l.contains(a)) { bad = true; break; }
                if (!bad) hits.add(m);
            }
            if (!hits.isEmpty()) {
                // newer versions usually sort later; dated snapshots (…-2025xxxx) lose against the plain alias
                Collections.sort(hits, (a, b) -> {
                    boolean da = a.matches(".*\\d{8}.*"), db = b.matches(".*\\d{8}.*");
                    if (da != db) return da ? 1 : -1;
                    return b.compareTo(a);
                });
                return hits.get(0);
            }
        }
        return models.get(0);
    }

    /** One-line, human friendly version of a fetch error. */
    public static String shortError(String message) {
        if (message == null || message.trim().isEmpty()) return "Couldn't reach the API";
        String m = message.trim();
        String l = m.toLowerCase(Locale.ROOT);
        if (l.contains("401") || l.contains("invalid api key") || l.contains("incorrect api key") || l.contains("unauthorized")
                || l.contains("api key not valid") || l.contains("authentication")) return "Key rejected (check the key and provider)";
        if (l.contains("403") || l.contains("permission")) return "Key has no permission for this API";
        if (l.contains("404")) {
            // Google says e.g. "models/x is no longer available" - show that, it is not a URL problem
            if (l.contains("model")) {
                String d = m.replaceFirst("(?s)^HTTP 404:\\s*", "");
                int nl2 = d.indexOf('\n');
                if (nl2 > 0) d = d.substring(0, nl2);
                return "Model problem (404): " + (d.length() > 160 ? d.substring(0, 160) + "…" : d);
            }
            return "Wrong base URL (404)";
        }
        if (l.contains("429") || l.contains("resource_exhausted") || l.contains("quota")) {
            if (l.contains("perday") || l.contains("per day") || l.contains("daily")) return "Daily free limit used up for this model";
            if (l.contains("limit: 0")) return "No free quota for this model";
            return "Rate limit hit (free tier: few requests per minute)";
        }
        if (l.contains("503") || l.contains("overloaded") || l.contains("high demand")) return "The model is busy right now (503)";
        if (l.contains("500") || l.contains("502") || l.contains("504") || l.contains("529")) return "The AI server had a problem (" + (l.contains("500") ? "500" : l.contains("502") ? "502" : l.contains("504") ? "504" : "529") + ")";
        if (l.contains("unable to resolve") || l.contains("timeout") || l.contains("failed to connect"))
            return "No connection to the server";
        int nl = m.indexOf('\n');
        if (nl > 0) m = m.substring(0, nl);
        return m.length() > 120 ? m.substring(0, 120) + "…" : m;
    }
}
