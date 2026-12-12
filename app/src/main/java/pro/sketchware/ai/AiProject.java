package pro.sketchware.ai;

import android.content.Context;

import com.besome.sketch.editor.manage.library.material3.Material3LibraryManager;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import a.a.a.jC;
import a.a.a.wq;
import a.a.a.yq;
import mod.hey.studios.build.BuildSettings;
import mod.jbk.diagnostic.CompileErrorSaver;

/**
 * The AI side of one Sketchware project.
 * <pre>
 *   data/&lt;id&gt;/ai/project.json         marker: this project is an "AI Project"
 *   data/&lt;id&gt;/ai/src/main/...         the AI's own java / res / assets / AndroidManifest.xml
 *   data/&lt;id&gt;/ai/PROJECT.md           the AI's notes
 *   data/&lt;id&gt;/ai/chat.json            the chat
 *   data/&lt;id&gt;/ai/config.json          per-project model override
 *   data/&lt;id&gt;/ai/undo/&lt;turn&gt;.json    undo journals
 * </pre>
 * Block projects are left alone: the AI then edits the project's custom java/res/assets files only.
 */
public final class AiProject implements AiWorkspace {

    private final String scId;
    private final File aiDir;

    public AiProject(String scId) {
        this.scId = scId;
        this.aiDir = new File(wq.b(scId), "ai");
    }

    public String scId() {
        return scId;
    }

    // ------------------------------------------------------------- workspace

    @Override
    public boolean isAiProject() {
        return new File(aiDir, "project.json").isFile();
    }

    @Override
    public File dir(String top) {
        File d;
        if (isAiProject()) {
            d = new File(aiDir, "src/main/" + top);
        } else {
            String sub;
            switch (top) {
                case "java":
                    sub = "java";
                    break;
                case "res":
                    sub = "resource";
                    break;
                case "assets":
                    sub = "assets";
                    break;
                default:
                    return null;
            }
            d = new File(wq.b(scId), "files/" + sub);
        }
        //noinspection ResultOfMethodCallIgnored
        d.mkdirs();
        return d;
    }

    @Override
    public File topFile(String name) {
        if ("PROJECT.md".equals(name)) {
            //noinspection ResultOfMethodCallIgnored
            aiDir.mkdirs();
            return new File(aiDir, "PROJECT.md");
        }
        if ("AndroidManifest.xml".equals(name)) {
            return isAiProject() ? new File(aiDir, "src/main/AndroidManifest.xml") : null;
        }
        return null;
    }

    @Override
    public File undoDir() {
        return new File(aiDir, "undo");
    }

    @Override
    public String lastBuildLog() {
        CompileErrorSaver saver = new CompileErrorSaver(scId);
        return saver.logFileExists() ? saver.getLogsFromFile() : null;
    }

    public File chatFile() {
        //noinspection ResultOfMethodCallIgnored
        aiDir.mkdirs();
        return new File(aiDir, "chat.json");
    }

    public File configFile() {
        //noinspection ResultOfMethodCallIgnored
        aiDir.mkdirs();
        return new File(aiDir, "config.json");
    }

    // ------------------------------------------------------------------ facts

    public AiPrompts.Facts facts(Context context, String extraPrompt) {
        AiPrompts.Facts f = new AiPrompts.Facts();
        try {
            java.util.HashMap<String, Object> meta = a.a.a.lC.b(scId);
            f.appName = String.valueOf(meta.get("my_app_name"));
            f.packageName = String.valueOf(meta.get("my_sc_pkg_name"));
        } catch (Throwable ignored) {
        }
        try {
            f.javaLevel = new BuildSettings(scId).getValue(BuildSettings.SETTING_JAVA_VERSION, "1.7");
        } catch (Throwable ignored) {
        }
        try {
            f.minSdk = new mod.hey.studios.project.ProjectSettings(scId).getMinSdkVersion();
        } catch (Throwable ignored) {
        }
        try {
            f.appCompat = jC.c(scId).c().isEnabled();
            f.material3 = new Material3LibraryManager(scId).isMaterial3Enabled();
        } catch (Throwable ignored) {
        }
        f.aiProject = isAiProject();
        f.localLibraries = new ArrayList<>();
        f.extra = extraPrompt == null ? "" : extraPrompt;
        return f;
    }

    // ------------------------------------------------------- convert / revert

    /** Turns this block project into an AI Project by writing a starter app. Reversible with {@link #revert()}. */
    public void convert(Context context) throws IOException {
        if (isAiProject()) return;
        AiPrompts.Facts f = facts(context, "");
        String pkg = f.packageName.isEmpty() || f.packageName.equals("null") ? "com.my.app" : f.packageName;

        String strings = null, colors = null, styles = null;
        try {
            yq q = new yq(context, scId);
            q.a(jC.c(scId), jC.b(scId), jC.a(scId));
            strings = q.getXMLString();
            colors = q.getXMLColor();
            styles = q.getXMLStyle();
        } catch (Throwable ignored) {
        }
        String appName = f.appName.isEmpty() || f.appName.equals("null") ? "My app" : f.appName;
        if (strings == null || strings.trim().isEmpty()) {
            strings = "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<resources>\n    <string name=\"app_name\">" + xml(appName) + "</string>\n</resources>\n";
        }
        if (colors == null || colors.trim().isEmpty()) {
            colors = "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<resources>\n    <color name=\"colorPrimary\">#6200EE</color>\n"
                    + "    <color name=\"colorPrimaryDark\">#3700B3</color>\n    <color name=\"colorAccent\">#03DAC5</color>\n</resources>\n";
        }
        boolean useAppCompat = f.appCompat || f.material3;
        if (styles == null || styles.trim().isEmpty()) {
            styles = "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<resources>\n    <style name=\"AppTheme\" parent=\""
                    + (useAppCompat ? "Theme.AppCompat.Light.NoActionBar" : "android:Theme.Material.Light.NoActionBar") + "\"/>\n</resources>\n";
        }

        File main = new File(aiDir, "src/main");
        File javaDir = new File(main, "java/" + pkg.replace('.', '/'));
        File values = new File(main, "res/values");
        File layout = new File(main, "res/layout");
        if (!javaDir.mkdirs() && !javaDir.isDirectory()) throw new IOException("can't create " + javaDir);
        values.mkdirs();
        layout.mkdirs();
        new File(main, "assets").mkdirs();

        String base = useAppCompat ? "AppCompatActivity" : "Activity";
        String imp = useAppCompat ? "androidx.appcompat.app.AppCompatActivity" : "android.app.Activity";
        AiFileTools.writeText(new File(javaDir, "MainActivity.java"),
                "package " + pkg + ";\n\nimport android.os.Bundle;\nimport " + imp + ";\n\n"
                        + "public class MainActivity extends " + base + " {\n\n"
                        + "    @Override\n    protected void onCreate(Bundle savedInstanceState) {\n"
                        + "        super.onCreate(savedInstanceState);\n        setContentView(R.layout.main);\n    }\n}\n");
        AiFileTools.writeText(new File(layout, "main.xml"),
                "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n"
                        + "<LinearLayout xmlns:android=\"http://schemas.android.com/apk/res/android\"\n"
                        + "    android:layout_width=\"match_parent\"\n    android:layout_height=\"match_parent\"\n"
                        + "    android:gravity=\"center\"\n    android:orientation=\"vertical\">\n\n"
                        + "    <TextView\n        android:layout_width=\"wrap_content\"\n        android:layout_height=\"wrap_content\"\n"
                        + "        android:text=\"Hello from Sketchware AI\"\n        android:textSize=\"20sp\" />\n\n</LinearLayout>\n");
        AiFileTools.writeText(new File(values, "strings.xml"), strings);
        AiFileTools.writeText(new File(values, "colors.xml"), colors);
        AiFileTools.writeText(new File(values, "styles.xml"), styles);
        AiFileTools.writeText(new File(main, "AndroidManifest.xml"),
                "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n"
                        + "<manifest xmlns:android=\"http://schemas.android.com/apk/res/android\"\n    package=\"" + pkg + "\">\n\n"
                        + "    <application\n        android:allowBackup=\"true\"\n        android:label=\"@string/app_name\"\n"
                        + "        android:theme=\"@style/AppTheme\">\n"
                        + "        <activity\n            android:name=\".MainActivity\"\n            android:exported=\"true\">\n"
                        + "            <intent-filter>\n                <action android:name=\"android.intent.action.MAIN\" />\n"
                        + "                <category android:name=\"android.intent.category.LAUNCHER\" />\n            </intent-filter>\n"
                        + "        </activity>\n    </application>\n\n</manifest>\n");
        File notes = new File(aiDir, "PROJECT.md");
        if (!notes.exists()) {
            AiFileTools.writeText(notes, "# " + appName + "\n\nAI project. Notes for future work go here.\n");
        }

        adoptCustomFiles(main);

        try {
            new BuildSettings(scId).setValue(BuildSettings.SETTING_JAVA_VERSION, "1.8");
        } catch (Throwable ignored) {
        }
        AiFileTools.writeText(new File(aiDir, "project.json"), "{\"type\":\"ai\",\"version\":1}\n");
    }

    /** Back to a normal block project. The AI's files stay on disk, only the marker goes. */
    public void revert() {
        //noinspection ResultOfMethodCallIgnored
        new File(aiDir, "project.json").delete();
        for (String sub : CUSTOM_DIRS) {
            File files = new File(wq.b(scId), "files/" + sub);
            File backup = new File(wq.b(scId), "files/" + sub + BACKUP_SUFFIX);
            if (backup.isDirectory() && (!files.exists() || isEmptyTree(files))) {
                deleteTree(files);
                //noinspection ResultOfMethodCallIgnored
                backup.renameTo(files);
            }
        }
    }

    private static final String[] CUSTOM_DIRS = {"java", "resource", "assets"};
    private static final String BACKUP_SUFFIX = "_blocks_backup";

    /**
     * The block project's own custom files (Java Manager / Resource Manager / assets) are also compiled by the
     * normal build, so they would clash with the AI's files. Copy them into the AI tree and park the originals.
     */
    private void adoptCustomFiles(File main) throws IOException {
        for (String sub : CUSTOM_DIRS) {
            File files = new File(wq.b(scId), "files/" + sub);
            if (!files.isDirectory() || isEmptyTree(files)) continue;
            String target = sub.equals("resource") ? "res" : sub;
            copyTreeNoOverwrite(files, new File(main, target));
            File backup = new File(wq.b(scId), "files/" + sub + BACKUP_SUFFIX);
            deleteTree(backup);
            if (!files.renameTo(backup)) throw new IOException("can't move " + files);
        }
    }

    private static boolean isEmptyTree(File f) {
        if (f.isFile()) return false;
        File[] kids = f.listFiles();
        if (kids == null) return true;
        for (File k : kids) if (!isEmptyTree(k)) return false;
        return true;
    }

    private static void copyTreeNoOverwrite(File from, File to) throws IOException {
        if (!from.isDirectory()) return;
        if (!to.isDirectory() && !to.mkdirs()) throw new IOException("can't create " + to);
        File[] kids = from.listFiles();
        if (kids == null) return;
        for (File k : kids) {
            File dest = new File(to, k.getName());
            if (k.isDirectory()) {
                copyTreeNoOverwrite(k, dest);
            } else if (!dest.exists()) {
                try (java.io.InputStream in = new java.io.FileInputStream(k);
                     java.io.OutputStream out = new java.io.FileOutputStream(dest)) {
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                }
            }
        }
    }

    private static String xml(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("'", "\\'");
    }

    // ---------------------------------------------------------------- overlay

    /**
     * Call right after the generator ran ({@code q.b(...)}). For AI Projects it swaps the generated
     * sources, layouts and manifest for the AI's own files. Does nothing for block projects.
     */
    public static void applyOverlay(yq q) {
        AiProject p = new AiProject(q.sc_id);
        if (!p.isAiProject()) return;
        try {
            p.overlay(q);
        } catch (IOException e) {
            throw new RuntimeException("AI project: " + e.getMessage(), e);
        }
    }

    private void overlay(yq q) throws IOException {
        File main = new File(aiDir, "src/main");
        File aiManifest = new File(main, "AndroidManifest.xml");
        if (!aiManifest.isFile()) throw new IOException("AndroidManifest.xml is missing in the AI project");

        String generatedManifest = "";
        File gm = new File(q.androidManifestPath);
        if (gm.isFile()) generatedManifest = AiFileTools.readText(gm);

        // the generator's own sources and layouts belong to the blocks, not to the AI
        deleteContents(new File(q.javaFilesPath));
        deleteContents(new File(q.layoutFilesPath));

        copyTree(new File(main, "java"), new File(q.javaFilesPath));
        copyTree(new File(main, "res"), new File(q.resDirectoryPath));
        copyTree(new File(main, "assets"), new File(q.assetsPath));

        String manifest = AiFileTools.readText(aiManifest);
        manifest = setPackage(manifest, q.packageName);
        manifest = injectIcons(manifest, generatedManifest);
        File outDir = gm.getParentFile();
        if (outDir != null) //noinspection ResultOfMethodCallIgnored
            outDir.mkdirs();
        AiFileTools.writeText(gm, manifest);
    }

    static String setPackage(String manifest, String pkg) {
        Matcher m = Pattern.compile("(<manifest\\b[^>]*?\\spackage\\s*=\\s*)([\"'])[^\"']*\\2", Pattern.DOTALL).matcher(manifest);
        if (m.find()) return m.replaceFirst(Matcher.quoteReplacement(m.group(1) + "\"" + pkg + "\""));
        return manifest.replaceFirst("<manifest\\b", Matcher.quoteReplacement("<manifest package=\"" + pkg + "\""));
    }

    /** Keeps the launcher icon the user picked in the project settings. */
    static String injectIcons(String manifest, String generated) {
        for (String attr : new String[]{"icon", "roundIcon"}) {
            if (manifest.contains("android:" + attr + "=")) continue;
            Matcher g = Pattern.compile("android:" + attr + "\\s*=\\s*\"([^\"]+)\"").matcher(generated);
            if (!g.find()) continue;
            manifest = manifest.replaceFirst("<application\\b",
                    Matcher.quoteReplacement("<application android:" + attr + "=\"" + g.group(1) + "\""));
        }
        return manifest;
    }

    private static void deleteContents(File dir) {
        File[] kids = dir.listFiles();
        if (kids == null) return;
        for (File k : kids) deleteTree(k);
    }

    private static void deleteTree(File f) {
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) deleteTree(k);
        }
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }

    private static void copyTree(File from, File to) throws IOException {
        if (!from.isDirectory()) return;
        if (!to.isDirectory() && !to.mkdirs()) throw new IOException("can't create " + to);
        File[] kids = from.listFiles();
        if (kids == null) return;
        for (File k : kids) {
            if (k.getName().startsWith(".") || k.getName().endsWith(".tmp")) continue;
            File dest = new File(to, k.getName());
            if (k.isDirectory()) {
                copyTree(k, dest);
            } else {
                try (java.io.InputStream in = new java.io.FileInputStream(k);
                     java.io.OutputStream out = new java.io.FileOutputStream(dest)) {
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                }
            }
        }
    }
}
