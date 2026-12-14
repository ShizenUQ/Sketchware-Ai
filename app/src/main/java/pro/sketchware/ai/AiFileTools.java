package pro.sketchware.ai;

import com.google.gson.Gson;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The AI's hands: list / read / write / patch / delete files inside a project, safely.
 * Every method returns a {@link Result} instead of throwing, so the AI always gets feedback it can act on.
 * Every change is recorded in a {@link Journal} so a whole AI turn can be undone.
 */
public final class AiFileTools {

    public static final int MAX_FILE_BYTES = 400_000;
    public static final int MAX_READ_CHARS = 60_000;
    public static final int MAX_LIST_ENTRIES = 250;

    private static final String[] ROOTS = {"AndroidManifest.xml", "PROJECT.md", "java", "res", "assets"};
    private static final Set<String> TEXT_EXT = new HashSet<>(Arrays.asList(
            "java", "kt", "xml", "json", "txt", "md", "properties", "html", "htm", "css", "js", "csv", "pro", "gradle", "cfg", "ini", "svg"));
    private static final Pattern NUMBERED = Pattern.compile("^\\s*\\d+\\|\\s?");
    private static final Pattern BLOCK_START = Pattern.compile("^\\s*<{5,9}\\s*SEARCH\\s*$");
    private static final Pattern BLOCK_MID = Pattern.compile("^\\s*={5,9}\\s*$");
    private static final Pattern BLOCK_END = Pattern.compile("^\\s*>{5,9}\\s*REPLACE\\s*$");

    private final AiWorkspace ws;
    private final Journal journal;

    public AiFileTools(AiWorkspace ws, Journal journal) {
        this.ws = ws;
        this.journal = journal;
    }

    // ------------------------------------------------------------------ types

    public static final class Result {
        public final boolean ok;
        public final String text;

        public Result(boolean ok, String text) {
            this.ok = ok;
            this.text = text;
        }

        public static Result ok(String t) {
            return new Result(true, t);
        }

        public static Result error(String t) {
            return new Result(false, "ERROR: " + t);
        }
    }

    /** Old contents of every file changed during one AI turn, so it can be undone. */
    public static final class Journal {
        public static final class Entry {
            public String path;
            public boolean existed;
            public String old;
        }

        public final List<Entry> entries = new ArrayList<>();

        public boolean isEmpty() {
            return entries.isEmpty();
        }

        boolean has(String path) {
            for (Entry e : entries) if (e.path.equals(path)) return true;
            return false;
        }

        /** One line per file: "• java/Main.java (new)". */
        public String summary() {
            StringBuilder sb = new StringBuilder();
            for (Entry e : entries) {
                sb.append("• ").append(e.path).append(e.existed ? "" : " (new)").append('\n');
            }
            return sb.toString().trim();
        }
    }

    // ------------------------------------------------------------ path rules

    static String normalize(String p) throws IOException {
        if (p == null || p.trim().isEmpty()) throw new IOException("path is empty");
        p = p.trim().replace('\\', '/');
        while (p.startsWith("./")) p = p.substring(2);
        while (p.startsWith("/")) p = p.substring(1);
        // models like Android Studio's layout
        if (p.startsWith("app/src/main/")) p = p.substring("app/src/main/".length());
        else if (p.startsWith("src/main/")) p = p.substring("src/main/".length());
        while (p.endsWith("/")) p = p.substring(0, p.length() - 1);
        if (p.isEmpty()) throw new IOException("path is empty");
        String[] seg = p.split("/", -1);
        for (String s : seg) {
            if (s.isEmpty() || s.equals(".") || s.equals("..")) throw new IOException("invalid path: " + p);
        }
        return p;
    }

    /** Maps a virtual path to a real file. Throws with a message the AI can act on. */
    File resolve(String path) throws IOException {
        String n = normalize(path);
        int slash = n.indexOf('/');
        String top = slash < 0 ? n : n.substring(0, slash);
        String rest = slash < 0 ? null : n.substring(slash + 1);
        File target;
        File base;
        switch (top) {
            case "PROJECT.md":
                if (rest != null) throw new IOException("PROJECT.md is a single file");
                return ws.topFile("PROJECT.md");
            case "AndroidManifest.xml":
                if (rest != null) throw new IOException("AndroidManifest.xml is a single file");
                File mf = ws.topFile("AndroidManifest.xml");
                if (mf == null) {
                    throw new IOException("AndroidManifest.xml can't be edited by tools in a block project. "
                            + "Tell the user which <activity>/<uses-permission> to add in the Manifest manager.");
                }
                return mf;
            case "java":
            case "res":
            case "assets":
                base = ws.dir(top);
                if (base == null) throw new IOException("'" + top + "/' is not available in this project");
                target = rest == null ? base : new File(base, rest);
                break;
            default:
                throw new IOException("unknown folder '" + top + "'. Allowed: java/, res/, assets/, AndroidManifest.xml, PROJECT.md");
        }
        String basePath = base.getCanonicalPath();
        String targetPath = target.getCanonicalPath();
        if (!targetPath.equals(basePath) && !targetPath.startsWith(basePath + File.separator)) {
            throw new IOException("path escapes the project: " + path);
        }
        return target;
    }

    /** For read-only viewers (Files dialog). */
    public static File resolveFor(AiWorkspace ws, String path) throws IOException {
        return new AiFileTools(ws, null).resolve(path);
    }

    private static boolean isTextFile(String name) {
        int dot = name.lastIndexOf('.');
        return dot >= 0 && TEXT_EXT.contains(name.substring(dot + 1).toLowerCase(Locale.ROOT));
    }

    // ------------------------------------------------------------------- list

    public Result listFiles(String path) {
        try {
            List<String> lines = new ArrayList<>();
            if (path == null || path.trim().isEmpty()) {
                for (String root : ROOTS) {
                    File f;
                    if (root.contains(".")) {
                        f = ws.topFile(root);
                        if (f != null && f.isFile()) lines.add(describe(root, f));
                    } else {
                        File d = ws.dir(root);
                        if (d != null && d.isDirectory()) walk(root, d, lines, 0);
                    }
                }
            } else {
                File f = resolve(path);
                String n = normalize(path);
                if (f.isDirectory()) walk(n, f, lines, 0);
                else if (f.isFile()) lines.add(describe(n, f));
                else return Result.error("not found: " + n);
            }
            if (lines.isEmpty()) return Result.ok("(no files)");
            StringBuilder sb = new StringBuilder();
            int shown = Math.min(lines.size(), MAX_LIST_ENTRIES);
            for (int i = 0; i < shown; i++) sb.append(lines.get(i)).append('\n');
            if (lines.size() > shown) {
                sb.append("… ").append(lines.size() - shown).append(" more files. List a subfolder to see them.\n");
            }
            return Result.ok(sb.toString().trim());
        } catch (IOException e) {
            return Result.error(e.getMessage());
        }
    }

    private void walk(String vpath, File dir, List<String> out, int depth) {
        File[] kids = dir.listFiles();
        if (kids == null || depth > 14 || out.size() > MAX_LIST_ENTRIES + 50) return;
        Arrays.sort(kids, (a, b) -> a.getName().compareToIgnoreCase(b.getName()));
        for (File k : kids) {
            if (k.getName().startsWith(".")) continue;
            String child = vpath + "/" + k.getName();
            if (k.isDirectory()) walk(child, k, out, depth + 1);
            else out.add(describe(child, k));
        }
    }

    private static String describe(String vpath, File f) {
        if (!isTextFile(f.getName())) return vpath + " (binary, " + f.length() + " bytes)";
        try {
            return vpath + " (" + AiToolParser.countLines(readText(f)) + " lines)";
        } catch (IOException e) {
            return vpath;
        }
    }

    /** Flat list of virtual file paths (for the Files dialog). */
    public List<String> allFiles() {
        List<String> out = new ArrayList<>();
        for (String root : ROOTS) {
            if (root.contains(".")) {
                File f = ws.topFile(root);
                if (f != null && f.isFile()) out.add(root);
            } else {
                File d = ws.dir(root);
                if (d != null && d.isDirectory()) collect(root, d, out, 0);
            }
        }
        return out;
    }

    private void collect(String vpath, File dir, List<String> out, int depth) {
        File[] kids = dir.listFiles();
        if (kids == null || depth > 14) return;
        Arrays.sort(kids, (a, b) -> a.getName().compareToIgnoreCase(b.getName()));
        for (File k : kids) {
            if (k.getName().startsWith(".")) continue;
            if (k.isDirectory()) collect(vpath + "/" + k.getName(), k, out, depth + 1);
            else out.add(vpath + "/" + k.getName());
        }
    }

    // ------------------------------------------------------------------- read

    public Result readFile(String path, String startAttr, String endAttr) {
        try {
            File f = resolve(path);
            String n = normalize(path);
            if (!f.exists()) return Result.error("file not found: " + n + ". Use list_files to see what exists, or write_file to create it.");
            if (f.isDirectory()) return Result.error(n + " is a folder. Use list_files.");
            if (!isTextFile(f.getName())) return Result.ok(n + " is a binary file (" + f.length() + " bytes), can't show it.");
            String text = readText(f);
            String[] lines = text.split("\n", -1);
            int total = text.endsWith("\n") ? lines.length - 1 : lines.length;
            int start = parseInt(startAttr, 1);
            int end = parseInt(endAttr, total);
            start = Math.max(1, Math.min(start, Math.max(total, 1)));
            end = Math.max(start, Math.min(end, total));

            StringBuilder sb = new StringBuilder();
            sb.append("FILE ").append(n).append(" (").append(total).append(" lines)\n");
            int width = String.valueOf(total).length();
            int shownEnd = start - 1;
            for (int i = start; i <= end; i++) {
                String line = lines[i - 1];
                if (sb.length() + line.length() > MAX_READ_CHARS) break;
                sb.append(String.format(Locale.US, "%" + width + "d| ", i)).append(line).append('\n');
                shownEnd = i;
            }
            if (total == 0) sb.append("(empty file)\n");
            if (shownEnd < end) {
                sb.append("… output cut at line ").append(shownEnd).append(" of ").append(total)
                        .append(". Read the rest with start=\"").append(shownEnd + 1).append("\".\n");
            }
            sb.append("(line numbers are only for reference, they are not part of the file)");
            return Result.ok(sb.toString());
        } catch (IOException e) {
            return Result.error(e.getMessage());
        }
    }

    private static int parseInt(String s, int def) {
        try {
            return s == null ? def : Integer.parseInt(s.trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    // ------------------------------------------------------------------ write

    public Result writeFile(String path, String content) {
        try {
            String n = normalize(path);
            File f = resolve(n);
            if (f.isDirectory()) return Result.error(n + " is a folder");
            if (!isTextFile(f.getName())) return Result.error("only text files can be written (" + n + "). Allowed: " + TEXT_EXT);
            if (content == null) content = "";
            if (content.length() > MAX_FILE_BYTES) return Result.error("file too big (" + content.length() + " chars, max " + MAX_FILE_BYTES + "). Split it into smaller files.");
            if (content.trim().isEmpty()) return Result.error("refusing to write an empty file: " + n + ". Use delete_file to remove files.");
            if (!content.endsWith("\n")) content += "\n";
            boolean existed = f.exists();
            record(n, f);
            File parent = f.getParentFile();
            if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
                return Result.error("couldn't create folder for " + n);
            }
            writeText(f, content);
            StringBuilder sb = new StringBuilder("OK: ").append(existed ? "replaced " : "created ").append(n)
                    .append(" (").append(AiToolParser.countLines(content)).append(" lines)");
            appendWarnings(sb, n, content);
            return Result.ok(sb.toString());
        } catch (IOException e) {
            return Result.error(e.getMessage());
        }
    }

    // ------------------------------------------------------------------ patch

    public Result patchFile(String path, String body) {
        try {
            String n = normalize(path);
            File f = resolve(n);
            if (!f.isFile()) return Result.error("file not found: " + n + ". To create a file use write_file.");
            if (!isTextFile(f.getName())) return Result.error("not a text file: " + n);

            List<String[]> blocks = parseBlocks(body);
            if (blocks == null) {
                return Result.error("couldn't read the SEARCH/REPLACE blocks. Use exactly:\n"
                        + "<<<<<<< SEARCH\n(existing lines)\n=======\n(new lines)\n>>>>>>> REPLACE");
            }
            if (blocks.isEmpty()) return Result.error("no SEARCH/REPLACE block found in patch_file " + n);

            String original = readText(f);
            boolean crlf = original.contains("\r\n");
            List<String> lines = new ArrayList<>(Arrays.asList(original.replace("\r\n", "\n").split("\n", -1)));
            boolean trailingNewline = !lines.isEmpty() && lines.get(lines.size() - 1).isEmpty();
            if (trailingNewline) lines.remove(lines.size() - 1);

            for (int b = 0; b < blocks.size(); b++) {
                String err = applyBlock(lines, blocks.get(b)[0], blocks.get(b)[1], b + 1, blocks.size());
                if (err != null) return Result.error(err + "\nNo changes were made to " + n + ". Fix the block and send the patch again (or use write_file).");
            }

            StringBuilder out = new StringBuilder();
            for (int i = 0; i < lines.size(); i++) {
                out.append(lines.get(i));
                if (i < lines.size() - 1 || trailingNewline) out.append('\n');
            }
            String result = out.toString();
            if (crlf) result = result.replace("\n", "\r\n");
            if (result.length() > MAX_FILE_BYTES) return Result.error("result would be too big");
            record(n, f);
            writeText(f, result);
            StringBuilder sb = new StringBuilder("OK: edited ").append(n).append(" (").append(blocks.size())
                    .append(blocks.size() == 1 ? " change" : " changes").append(")");
            appendWarnings(sb, n, result);
            return Result.ok(sb.toString());
        } catch (IOException e) {
            return Result.error(e.getMessage());
        }
    }

    /** @return list of {search, replace}, or null if the markers are broken */
    static List<String[]> parseBlocks(String body) {
        List<String[]> blocks = new ArrayList<>();
        String[] lines = body.replace("\r\n", "\n").split("\n", -1);
        int state = 0;
        StringBuilder search = new StringBuilder();
        StringBuilder replace = new StringBuilder();
        for (String line : lines) {
            if (state == 0) {
                if (BLOCK_START.matcher(line).matches()) {
                    state = 1;
                    search.setLength(0);
                    replace.setLength(0);
                }
            } else if (state == 1) {
                if (BLOCK_MID.matcher(line).matches()) state = 2;
                else search.append(line).append('\n');
            } else {
                if (BLOCK_END.matcher(line).matches()) {
                    blocks.add(new String[]{search.toString(), replace.toString()});
                    state = 0;
                } else {
                    replace.append(line).append('\n');
                }
            }
        }
        if (state != 0) return null;
        return blocks;
    }

    /** Replaces one block inside the line list. Returns an error message or null. */
    private static String applyBlock(List<String> lines, String search, String replace, int number, int total) {
        List<String> s = toLines(stripLineNumbers(search));
        List<String> r = toLines(stripLineNumbers(replace));
        String label = total > 1 ? "Change " + number + " of " + total + ": " : "";
        // drop empty edges of the search block (models often add blank lines)
        while (!s.isEmpty() && s.get(0).trim().isEmpty()) s.remove(0);
        while (!s.isEmpty() && s.get(s.size() - 1).trim().isEmpty()) s.remove(s.size() - 1);
        if (s.isEmpty()) return label + "the SEARCH part is empty. To add code, SEARCH for a line next to it and include it in REPLACE too.";

        for (int tier = 0; tier < 3; tier++) {
            List<Integer> hits = findLines(lines, s, tier);
            if (hits.size() == 1) {
                int at = hits.get(0);
                for (int i = 0; i < s.size(); i++) lines.remove(at);
                lines.addAll(at, r);
                return null;
            }
            if (hits.size() > 1) {
                StringBuilder where = new StringBuilder();
                for (int i = 0; i < Math.min(hits.size(), 5); i++) where.append(i > 0 ? ", " : "").append(hits.get(i) + 1);
                return label + "the SEARCH text matches " + hits.size() + " places (lines " + where
                        + "). Add more surrounding lines to SEARCH so it matches exactly one place.";
            }
        }
        // one-line SEARCH that is only part of a line
        if (s.size() == 1) {
            String needle = s.get(0).trim();
            int found = -1;
            int count = 0;
            for (int i = 0; i < lines.size(); i++) {
                if (lines.get(i).contains(needle)) {
                    count++;
                    if (found < 0) found = i;
                }
            }
            if (count == 1 && r.size() <= 1) {
                String repl = r.isEmpty() ? "" : r.get(0).trim();
                lines.set(found, lines.get(found).replace(needle, repl));
                return null;
            }
        }
        return label + "the SEARCH text was not found in the file. " + hint(lines, s.get(0));
    }

    private static String hint(List<String> lines, String firstSearchLine) {
        String key = firstSearchLine.trim();
        if (key.length() > 3) {
            for (int i = 0; i < lines.size(); i++) {
                if (lines.get(i).contains(key)) {
                    StringBuilder sb = new StringBuilder("The first line does exist at line " + (i + 1) + ", but the lines after it differ. Actual text there:\n");
                    for (int k = Math.max(0, i - 1); k < Math.min(lines.size(), i + 5); k++) {
                        sb.append(String.format(Locale.US, "%4d| ", k + 1)).append(lines.get(k)).append('\n');
                    }
                    return sb.toString().trim();
                }
            }
        }
        return "Even the first line wasn't found. read_file the file again and copy the lines exactly.";
    }

    private static List<String> toLines(String text) {
        List<String> out = new ArrayList<>(Arrays.asList(text.split("\n", -1)));
        if (!out.isEmpty() && out.get(out.size() - 1).isEmpty()) out.remove(out.size() - 1);
        return out;
    }

    /** If every non-blank line starts with "  12| " (copied from read_file), remove that prefix. */
    static String stripLineNumbers(String text) {
        String[] lines = text.split("\n", -1);
        int numbered = 0, nonBlank = 0;
        for (String l : lines) {
            if (l.trim().isEmpty()) continue;
            nonBlank++;
            if (NUMBERED.matcher(l).find()) numbered++;
        }
        if (nonBlank == 0 || numbered != nonBlank) return text;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < lines.length; i++) {
            Matcher m = NUMBERED.matcher(lines[i]);
            sb.append(m.find() ? lines[i].substring(m.end()) : lines[i]);
            if (i < lines.length - 1) sb.append('\n');
        }
        return sb.toString();
    }

    /** tier 0 = exact, 1 = ignoring trailing spaces, 2 = ignoring indentation */
    private static List<Integer> findLines(List<String> hay, List<String> needle, int tier) {
        List<Integer> hits = new ArrayList<>();
        for (int i = 0; i + needle.size() <= hay.size(); i++) {
            boolean match = true;
            for (int k = 0; k < needle.size() && match; k++) {
                String a = hay.get(i + k);
                String b = needle.get(k);
                if (tier == 0) match = a.equals(b);
                else if (tier == 1) match = AiToolParser.rtrim(a).equals(AiToolParser.rtrim(b));
                else match = a.trim().equals(b.trim());
            }
            if (match) hits.add(i);
        }
        return hits;
    }

    // ----------------------------------------------------------------- delete

    public Result deleteFile(String path) {
        try {
            String n = normalize(path);
            File f = resolve(n);
            if (!f.exists()) return Result.error("file not found: " + n);
            if (f.isDirectory()) return Result.error(n + " is a folder. Delete its files one by one.");
            if (n.equals("AndroidManifest.xml")) return Result.error("AndroidManifest.xml can't be deleted. Edit it instead.");
            if (!isTextFile(f.getName())) return Result.error("only text files can be deleted by tools: " + n);
            record(n, f);
            if (!f.delete()) return Result.error("couldn't delete " + n);
            pruneEmptyDirs(f.getParentFile(), n);
            return Result.ok("OK: deleted " + n);
        } catch (IOException e) {
            return Result.error(e.getMessage());
        }
    }

    private void pruneEmptyDirs(File dir, String vpath) {
        int slash = vpath.indexOf('/');
        if (slash < 0) return;
        File base = ws.dir(vpath.substring(0, slash));
        try {
            while (dir != null && base != null && !dir.getCanonicalPath().equals(base.getCanonicalPath())) {
                String[] kids = dir.list();
                if (kids == null || kids.length > 0 || !dir.delete()) break;
                dir = dir.getParentFile();
            }
        } catch (IOException ignored) {
        }
    }

    // -------------------------------------------------------------- build log

    public Result readBuildLog() {
        String log = ws.lastBuildLog();
        if (log == null || log.trim().isEmpty()) {
            return Result.ok("No build errors are saved. Either the project hasn't been built yet or the last build succeeded.");
        }
        if (log.length() > 12_000) log = log.substring(0, 12_000) + "\n… (log cut, " + log.length() + " chars total)";
        return Result.ok("LAST BUILD LOG:\n" + log);
    }

    // ------------------------------------------------------------ run a call

    /** Runs one parsed tool call. */
    public Result run(AiToolParser.Call c) {
        if (c.incomplete && c.hasBody()) {
            return Result.error(c.name + " for '" + c.path() + "' was cut off before its closing tag, so nothing was changed. "
                    + "Your reply hit the output limit. Send ONLY this one file again, with no explanation text. If it is very long (300+ lines), split it into two files or write a short version first and extend it with patch_file.");
        }
        if (!c.hasBody() && !AiToolParser.LIST_FILES.equals(c.name) && !AiToolParser.READ_BUILD_LOG.equals(c.name) && c.path().isEmpty()) {
            return Result.error(c.name + " needs a path=\"...\" attribute");
        }
        if (c.hasBody() && c.path().isEmpty()) return Result.error(c.name + " needs a path=\"...\" attribute");
        switch (c.name) {
            case AiToolParser.LIST_FILES:
                return listFiles(c.attrs.get("path"));
            case AiToolParser.READ_FILE:
                return readFile(c.path(), c.attrs.get("start"), c.attrs.get("end"));
            case AiToolParser.WRITE_FILE:
                return writeFile(c.path(), c.body);
            case AiToolParser.PATCH_FILE:
                return patchFile(c.path(), c.body);
            case AiToolParser.DELETE_FILE:
                return deleteFile(c.path());
            case AiToolParser.READ_BUILD_LOG:
                return readBuildLog();
            default:
                return Result.error("unknown tool " + c.name);
        }
    }

    private void appendWarnings(StringBuilder sb, String vpath, String content) {
        List<String> warnings = AiLint.check(vpath, content);
        for (String w : warnings) sb.append("\nWARNING: ").append(w);
    }

    // ------------------------------------------------------------------- undo

    private void record(String vpath, File f) throws IOException {
        if (journal == null || journal.has(vpath)) return;
        Journal.Entry e = new Journal.Entry();
        e.path = vpath;
        e.existed = f.isFile();
        if (e.existed) {
            if (f.length() > MAX_FILE_BYTES * 2L) throw new IOException(vpath + " is too big to change safely");
            e.old = readText(f);
        }
        journal.entries.add(e);
    }

    /** Puts every file in the journal back as it was. @return how many files were restored */
    public int undo(Journal j) {
        int restored = 0;
        for (int i = j.entries.size() - 1; i >= 0; i--) {
            Journal.Entry e = j.entries.get(i);
            try {
                File f = resolve(e.path);
                if (e.existed) {
                    File parent = f.getParentFile();
                    if (parent != null) parent.mkdirs();
                    writeText(f, e.old == null ? "" : e.old);
                } else if (f.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    f.delete();
                    pruneEmptyDirs(f.getParentFile(), e.path);
                }
                restored++;
            } catch (IOException ignored) {
            }
        }
        return restored;
    }

    private static final Gson GSON = new Gson();

    public static void saveJournal(File dir, String id, Journal j) throws IOException {
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("can't create " + dir);
        writeText(new File(dir, id + ".json"), GSON.toJson(j));
        // keep the last 30
        File[] all = dir.listFiles((d, name) -> name.endsWith(".json"));
        if (all != null && all.length > 30) {
            Arrays.sort(all, (a, b) -> Long.compare(a.lastModified(), b.lastModified()));
            for (int i = 0; i < all.length - 30; i++) {
                //noinspection ResultOfMethodCallIgnored
                all[i].delete();
            }
        }
    }

    public static Journal loadJournal(File dir, String id) {
        File f = new File(dir, id + ".json");
        if (!f.isFile()) return null;
        try {
            return GSON.fromJson(readText(f), Journal.class);
        } catch (Exception e) {
            return null;
        }
    }

    // --------------------------------------------------------------------- io

    public static String readText(File f) throws IOException {
        try (InputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            String s = new String(bos.toByteArray(), StandardCharsets.UTF_8);
            return s.startsWith("﻿") ? s.substring(1) : s;
        }
    }

    public static void writeText(File f, String content) throws IOException {
        File tmp = new File(f.getPath() + ".tmp");
        try (OutputStream out = new FileOutputStream(tmp)) {
            out.write(content.getBytes(StandardCharsets.UTF_8));
        }
        if (!tmp.renameTo(f)) {
            //noinspection ResultOfMethodCallIgnored
            f.delete();
            if (!tmp.renameTo(f)) throw new IOException("couldn't write " + f.getName());
        }
    }
}
