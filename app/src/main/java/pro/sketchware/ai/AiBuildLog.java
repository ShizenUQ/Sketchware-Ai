package pro.sketchware.ai;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/** Shrinks a compiler log to the few lines that matter, to save tokens. Pure Java. */
public final class AiBuildLog {

    public static final int MAX_LINES = 45;
    private static final int MAX_LINE_CHARS = 260;
    private static final Pattern PATH_PREFIX = Pattern.compile("(?:/[^\\s:\"'()]*)?/app/src/main/");
    private static final Pattern DATA_PREFIX = Pattern.compile("/[^\\s:\"']*/\\.sketchware/(?:data|mysc)/\\d+/(?:app/src/main/|files/)?");
    private static final Pattern INTERESTING = Pattern.compile(
            "(?i)\\berror\\b|exception|\\.java:\\d+|\\.xml:\\d+|cannot find symbol|not found|aapt|failed|unresolved");

    private AiBuildLog() {
    }

    public static String condense(String log) {
        if (log == null || log.trim().isEmpty()) return "";
        String[] raw = log.replace("\r\n", "\n").split("\n");
        List<String> lines = new ArrayList<>();
        for (String l : raw) {
            String s = PATH_PREFIX.matcher(DATA_PREFIX.matcher(l).replaceAll("")).replaceAll("");
            s = s.replace("\t", "    ");
            if (s.trim().isEmpty()) continue;
            if (s.length() > MAX_LINE_CHARS) s = s.substring(0, MAX_LINE_CHARS) + "…";
            lines.add(s);
        }
        if (lines.size() <= MAX_LINES) return String.join("\n", lines);

        boolean[] keep = new boolean[lines.size()];
        int kept = 0;
        for (int i = 0; i < lines.size() && kept < MAX_LINES; i++) {
            if (!INTERESTING.matcher(lines.get(i)).find()) continue;
            for (int k = i; k <= Math.min(i + 2, lines.size() - 1) && kept < MAX_LINES; k++) {
                if (!keep[k]) {
                    keep[k] = true;
                    kept++;
                }
            }
        }
        if (kept == 0) {
            for (int i = 0; i < MAX_LINES; i++) keep[i] = true;
        }
        StringBuilder sb = new StringBuilder();
        int skipped = 0;
        for (int i = 0; i < lines.size(); i++) {
            if (keep[i]) sb.append(lines.get(i)).append('\n');
            else skipped++;
        }
        sb.append(String.format(Locale.US, "… (%d more log lines hidden; fix these first, then build again)", skipped));
        return sb.toString();
    }
}
