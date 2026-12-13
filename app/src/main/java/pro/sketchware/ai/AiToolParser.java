package pro.sketchware.ai;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Finds tool calls in the AI's text reply.
 * <p>
 * Tool calls are plain XML-style tags, so they work with every provider and model (no native
 * function-calling needed) and file contents never have to be JSON-escaped:
 * <pre>
 *   &lt;read_file path="java/com/x/Main.java"/&gt;
 *   &lt;write_file path="res/layout/main.xml"&gt; ...file... &lt;/write_file&gt;
 *   &lt;patch_file path="..."&gt; &lt;&lt;&lt;&lt;&lt;&lt;&lt; SEARCH ... ======= ... &gt;&gt;&gt;&gt;&gt;&gt;&gt; REPLACE &lt;/patch_file&gt;
 * </pre>
 */
public final class AiToolParser {

    public static final String LIST_FILES = "list_files";
    public static final String READ_FILE = "read_file";
    public static final String WRITE_FILE = "write_file";
    public static final String PATCH_FILE = "patch_file";
    public static final String DELETE_FILE = "delete_file";
    public static final String READ_BUILD_LOG = "read_build_log";
    public static final String BUILD_PROJECT = "build_project";
    public static final String CHECK_UI = "check_ui";

    private static final String[] NAMES = {LIST_FILES, READ_FILE, WRITE_FILE, PATCH_FILE, DELETE_FILE, READ_BUILD_LOG, BUILD_PROJECT, CHECK_UI};
    private static final Pattern OPEN = Pattern.compile(
            "<(list_files|read_file|write_file|patch_file|delete_file|read_build_log|build_project|check_ui)(?=[\\s/>])");
    private static final Pattern ATTR = Pattern.compile("(\\w+)\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)')");

    private AiToolParser() {
    }

    public static final class Call {
        public String name;
        public final Map<String, String> attrs = new LinkedHashMap<>();
        /** File content (write_file) or SEARCH/REPLACE blocks (patch_file); empty for other tools. */
        public String body = "";
        /** True if the reply ended before the closing tag (output cut off). Never executed. */
        public boolean incomplete;
        int start;
        int end;

        public String path() {
            String p = attrs.get("path");
            return p == null ? "" : p;
        }

        public boolean hasBody() {
            return WRITE_FILE.equals(name) || PATCH_FILE.equals(name);
        }

        /** Same call again? Used to stop endless loops. */
        public String signature() {
            return name + "|" + attrs + "|" + body.hashCode();
        }
    }

    public static boolean isToolName(String n) {
        for (String s : NAMES) if (s.equals(n)) return true;
        return false;
    }

    // ------------------------------------------------------------------ parse

    public static List<Call> parse(String text) {
        List<Call> calls = new ArrayList<>();
        if (text == null) return calls;
        int pos = 0;
        Matcher m = OPEN.matcher(text);
        while (pos < text.length() && m.find(pos)) {
            Call c = new Call();
            c.name = m.group(1);
            c.start = m.start();

            // end of the opening tag
            int tagEnd = text.indexOf('>', m.end());
            if (tagEnd < 0) {
                c.incomplete = true;
                c.end = text.length();
                calls.add(c);
                break;
            }
            String attrText = text.substring(m.end(), tagEnd);
            boolean selfClosing = attrText.endsWith("/");
            if (selfClosing) attrText = attrText.substring(0, attrText.length() - 1);
            Matcher am = ATTR.matcher(attrText);
            while (am.find()) c.attrs.put(am.group(1), am.group(2) != null ? am.group(2) : am.group(3));

            int after = tagEnd + 1;
            String closeTag = "</" + c.name + ">";
            if (c.hasBody() && !selfClosing) {
                int close = text.indexOf(closeTag, after);
                if (close < 0) {
                    c.incomplete = true;
                    c.body = text.substring(after);
                    c.end = text.length();
                    calls.add(c);
                    break;
                }
                c.body = text.substring(after, close);
                after = close + closeTag.length();
            } else if (!selfClosing) {
                // <read_file path="x"></read_file> or a stray closing tag
                Matcher tail = Pattern.compile("^\\s*</" + c.name + "\\s*>").matcher(text.substring(after));
                if (tail.find()) after += tail.end();
            }
            c.end = after;
            if (c.hasBody()) c.body = WRITE_FILE.equals(c.name) ? cleanFileBody(c.body) : c.body;
            calls.add(c);
            pos = after;
        }
        return calls;
    }

    /** Removes the newline after the opening tag, and a markdown fence if the model wrapped the file in one. */
    static String cleanFileBody(String body) {
        String b = body;
        if (b.startsWith("\r\n")) b = b.substring(2);
        else if (b.startsWith("\n")) b = b.substring(1);
        String trimmedStart = ltrim(b);
        if (trimmedStart.startsWith("```")) {
            int nl = trimmedStart.indexOf('\n');
            if (nl > 0 && !trimmedStart.substring(3, nl).contains(" ")) {
                String inner = trimmedStart.substring(nl + 1);
                String stripped = rtrim(inner);
                if (stripped.endsWith("```")) {
                    b = stripped.substring(0, stripped.length() - 3);
                } else {
                    b = inner;
                }
            }
        }
        return b;
    }

    static String ltrim(String s) {
        int i = 0;
        while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++;
        return s.substring(i);
    }

    static String rtrim(String s) {
        int i = s.length();
        while (i > 0 && Character.isWhitespace(s.charAt(i - 1))) i--;
        return s.substring(0, i);
    }

    /** Text up to the end of the last tool call. Anything after it is the model imagining results. */
    private static final Pattern FAKE_RESULTS = Pattern.compile("(?i)</?tool_results?\\b|\\[TOOL RESULTS");

    /** Index where the model started writing fake tool results itself (they are only ever written by the IDE), or -1. */
    public static int fakeResultsAt(String text) {
        if (text == null) return -1;
        Matcher m = FAKE_RESULTS.matcher(text);
        return m.find() ? m.start() : -1;
    }

    /** Everything from the first fake tool result on is invented by the model and thrown away. */
    public static String stripFakeResults(String text) {
        int i = fakeResultsAt(text);
        return i < 0 ? text : text.substring(0, i).replaceAll("\\s+$", "");
    }

    public static String cutAfterLastCall(String text, List<Call> calls) {
        if (calls.isEmpty()) return text;
        Call last = calls.get(calls.size() - 1);
        return last.incomplete ? text : text.substring(0, last.end);
    }

    // ----------------------------------------------------------------- display

    /** The reply as shown in the chat: tool calls become one short line each. */
    public static String toDisplay(String text) {
        return rewrite(text, false);
    }

    /** The reply as sent back to the model in later turns: finished tool calls become plain notes. */
    public static String toHistory(String text) {
        return rewrite(text, true);
    }

    private static String rewrite(String text, boolean forHistory) {
        if (text == null || text.isEmpty()) return "";
        text = stripFakeResults(text);
        List<Call> calls = parse(text);
        if (calls.isEmpty()) return text;
        StringBuilder sb = new StringBuilder();
        int pos = 0;
        for (Call c : calls) {
            sb.append(text, pos, c.start);
            sb.append("\n\n").append(summary(c, forHistory)).append("\n\n");
            pos = c.end;
        }
        sb.append(text.substring(Math.min(pos, text.length())));
        return sb.toString().replaceAll("\n{3,}", "\n\n").trim();
    }

    static String summary(Call c, boolean forHistory) {
        String p = c.path();
        switch (c.name) {
            case LIST_FILES:
                return forHistory ? "(listed files" + (p.isEmpty() ? "" : " in " + p) + ")"
                        : "📂 Listing files" + (p.isEmpty() ? "" : " in `" + p + "`");
            case READ_FILE:
                return forHistory ? "(read " + p + ")" : "📄 Reading `" + p + "`";
            case WRITE_FILE: {
                int lines = countLines(c.body);
                if (c.incomplete) return forHistory ? "(started writing " + p + ", cut off)" : "✍️ Writing `" + p + "`…";
                return forHistory ? "(wrote " + p + ", " + lines + " lines)" : "✍️ Writing `" + p + "` (" + lines + " lines)";
            }
            case PATCH_FILE: {
                int blocks = countBlocks(c.body);
                if (c.incomplete) return forHistory ? "(started editing " + p + ", cut off)" : "🩹 Editing `" + p + "`…";
                return forHistory ? "(edited " + p + ")" : "🩹 Editing `" + p + "` (" + blocks + (blocks == 1 ? " change)" : " changes)");
            }
            case DELETE_FILE:
                return forHistory ? "(deleted " + p + ")" : "🗑️ Deleting `" + p + "`";
            case READ_BUILD_LOG:
                return forHistory ? "(read the build log)" : "🔨 Reading the build log";
            case BUILD_PROJECT:
                return forHistory ? "(built the project)" : "🔨 Building the project";
            case CHECK_UI: {
                String sc = c.attrs.get("screen");
                String name = sc == null || sc.isEmpty() ? "main" : sc;
                return forHistory ? "(checked the UI of " + name + ")" : "👀 Checking the UI of `" + name + "`";
            }
            default:
                return "";
        }
    }

    static int countLines(String s) {
        if (s.isEmpty()) return 0;
        int n = 1;
        for (int i = 0; i < s.length() - 1; i++) if (s.charAt(i) == '\n') n++;
        return n;
    }

    static int countBlocks(String body) {
        Matcher m = Pattern.compile("(?m)^\\s*<{5,9}\\s*SEARCH").matcher(body);
        int n = 0;
        while (m.find()) n++;
        return Math.max(n, 1);
    }
}
