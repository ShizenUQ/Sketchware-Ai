package pro.sketchware.ai;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Instant sanity check before a real build (a build takes ~40 s, this takes milliseconds):
 * every {@code R.id.x}, {@code R.layout.x}, {@code R.string.x}, ... used in the Java code must exist in res/.
 * Pure Java.
 */
public final class AiPrecheck {
    private static final Pattern USE = Pattern.compile(
            "(?<![\\w.])R\\.(id|layout|string|color|drawable|mipmap|menu|dimen|raw|xml)\\.(\\w+)");
    private static final Pattern ID_DEF = Pattern.compile("@\\+?id/(\\w+)");
    private static final Pattern VALUE_DEF = Pattern.compile(
            "<(string|color|dimen|integer|bool|item|string-array|array|style)\\b[^>]*?\\bname\\s*=\\s*\"([\\w.]+)\"([^>]*)>");
    private static final String[] LIB_PREFIX = {"abc_", "mtrl_", "m3_", "material_", "design_", "notification_", "mr_", "exo_"};

    private AiPrecheck() {
    }

    /** @return "" if everything referenced exists, otherwise a readable list of problems. */
    public static String run(AiWorkspace ws) {
        File res = ws.dir("res");
        File java = ws.dir("java");
        if (java == null || !java.isDirectory()) return "";

        Map<String, Set<String>> defined = new TreeMap<>();
        for (String k : new String[]{"id", "layout", "string", "color", "drawable", "mipmap", "menu", "dimen", "raw", "xml"})
            defined.put(k, new LinkedHashSet<>());
        if (res != null && res.isDirectory()) scanRes(res, defined);

        List<String> problems = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        scanJava(java, java, defined, problems, seen);
        if (problems.isEmpty()) return "";

        StringBuilder sb = new StringBuilder();
        int shown = 0;
        for (String p : problems) {
            if (shown++ >= 12) break;
            sb.append("- ").append(p).append('\n');
        }
        if (problems.size() > 12) sb.append("- … and ").append(problems.size() - 12).append(" more\n");
        for (String kind : new String[]{"id", "layout"}) {
            Set<String> have = defined.get(kind);
            if (hasKind(problems, kind)) {
                sb.append("Existing ").append(kind).append("s: ").append(have.isEmpty() ? "(none)" : join(have, 30)).append('\n');
            }
        }
        return sb.toString().trim();
    }

    private static boolean hasKind(List<String> problems, String kind) {
        for (String p : problems) if (p.contains("R." + kind + ".")) return true;
        return false;
    }

    private static String join(Set<String> s, int max) {
        StringBuilder b = new StringBuilder();
        int i = 0;
        for (String x : s) {
            if (i++ >= max) {
                b.append(", …");
                break;
            }
            if (b.length() > 0) b.append(", ");
            b.append(x);
        }
        return b.toString();
    }

    private static void scanRes(File res, Map<String, Set<String>> defined) {
        File[] dirs = res.listFiles();
        if (dirs == null) return;
        for (File dir : dirs) {
            if (!dir.isDirectory()) continue;
            String type = dir.getName().split("-")[0];
            File[] files = dir.listFiles();
            if (files == null) continue;
            for (File f : files) {
                if (f.isDirectory()) continue;
                String name = f.getName();
                int dot = name.indexOf('.');
                String base = dot > 0 ? name.substring(0, dot) : name;
                if (defined.containsKey(type) && !type.equals("id") && !type.equals("string") && !type.equals("color")
                        && !type.equals("dimen")) {
                    defined.get(type).add(base);
                }
                if (type.equals("mipmap")) defined.get("drawable").add(base);
                if (!name.toLowerCase(Locale.ROOT).endsWith(".xml")) continue;
                String text;
                try {
                    text = AiFileTools.readText(f);
                } catch (Exception e) {
                    continue;
                }
                Matcher m = ID_DEF.matcher(text);
                while (m.find()) defined.get("id").add(m.group(1));
                if (type.equals("values")) {
                    Matcher v = VALUE_DEF.matcher(text);
                    while (v.find()) {
                        String kind = v.group(1), nm = v.group(2);
                        if (kind.equals("item") && v.group(3).contains("type=\"id\"")) defined.get("id").add(nm);
                        else if (kind.equals("string") || kind.equals("string-array")) defined.get("string").add(nm);
                        else if (kind.equals("color")) {
                            defined.get("color").add(nm);
                            defined.get("drawable").add(nm);
                        } else if (kind.equals("dimen")) defined.get("dimen").add(nm);
                    }
                }
            }
        }
    }

    private static void scanJava(File root, File dir, Map<String, Set<String>> defined, List<String> problems, Set<String> seen) {
        File[] kids = dir.listFiles();
        if (kids == null) return;
        Arrays.sort(kids);
        for (File k : kids) {
            if (k.isDirectory()) {
                scanJava(root, k, defined, problems, seen);
                continue;
            }
            if (!k.getName().endsWith(".java")) continue;
            String text;
            try {
                text = AiFileTools.readText(k);
            } catch (Exception e) {
                continue;
            }
            String rel = "java/" + root.toURI().relativize(k.toURI()).getPath();
            String[] lines = stripComments(text).split("\n", -1);
            for (int i = 0; i < lines.length; i++) {
                Matcher m = USE.matcher(lines[i]);
                while (m.find()) {
                    String kind = m.group(1), name = m.group(2);
                    if (defined.get(kind).contains(name)) continue;
                    if (isLib(name)) continue;
                    String key = kind + "." + name;
                    if (!seen.add(key)) continue; // report each missing resource once
                    problems.add(rel + " line " + (i + 1) + ": R." + kind + "." + name + " does not exist in res/"
                            + hint(kind, name));
                }
            }
        }
    }

    private static String hint(String kind, String name) {
        switch (kind) {
            case "id":
                return " (add android:id=\"@+id/" + name + "\" to a layout, or fix the name)";
            case "layout":
                return " (create res/layout/" + name + ".xml)";
            case "string":
                return " (add <string name=\"" + name + "\"> to res/values/strings.xml)";
            case "color":
                return " (add <color name=\"" + name + "\"> to res/values/colors.xml)";
            default:
                return "";
        }
    }

    private static boolean isLib(String name) {
        for (String p : LIB_PREFIX) if (name.startsWith(p)) return true;
        return false;
    }

    /** Blanks out // and block comments and string contents (line count stays the same). */
    static String stripComments(String s) {
        StringBuilder out = new StringBuilder(s.length());
        int n = s.length();
        for (int i = 0; i < n; i++) {
            char c = s.charAt(i);
            if (c == '/' && i + 1 < n && s.charAt(i + 1) == '/') {
                while (i < n && s.charAt(i) != '\n') i++;
                if (i < n) out.append('\n');
            } else if (c == '/' && i + 1 < n && s.charAt(i + 1) == '*') {
                i += 2;
                while (i + 1 < n && !(s.charAt(i) == '*' && s.charAt(i + 1) == '/')) {
                    if (s.charAt(i) == '\n') out.append('\n');
                    i++;
                }
                i++;
            } else if (c == '"') {
                out.append('"');
                i++;
                while (i < n && s.charAt(i) != '"' && s.charAt(i) != '\n') {
                    if (s.charAt(i) == '\\') i++;
                    i++;
                }
                out.append('"');
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }
}
