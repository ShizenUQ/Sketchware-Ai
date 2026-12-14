package pro.sketchware.ai;

import java.util.List;

/** Builds the system prompt the agent sends on every step. Pure Java. */
public final class AiPrompts {

    private AiPrompts() {
    }

    /** What the AI needs to know about the project it is working in. */
    public static final class Facts {
        public String appName = "";
        public String packageName = "";
        public String javaLevel = "1.8";
        public int minSdk = 21;
        public boolean aiProject;
        public boolean appCompat;
        public boolean material3;
        public List<String> localLibraries;
        /** The user's own extra instructions (Settings → AI). Empty = none. */
        public String extra = "";
    }

    public static String build(Facts f, List<String> fileTree, String projectNotes) {
        StringBuilder sb = new StringBuilder(6000);
        sb.append("You are an expert Android developer working INSIDE a project in Sketchware AI, an Android IDE running on a phone. ")
                .append("You edit the project's files directly with tools, and the user builds the APK with the Run button.\n\n");

        sb.append("## Tools\n");
        sb.append("To use a tool, write its tag in your reply. The IDE runs it and answers in the next message ")
                .append("starting with [TOOL RESULTS — from the IDE]. You may use several tools in one reply; ")
                .append("they run in order. STOP writing right after your last tool tag and wait for the results. ")
                .append("Never write [TOOL RESULTS] yourself and never guess what a tool returns.\n\n");
        sb.append("<list_files path=\"\"/>               list files (empty path = whole project, or give a folder)\n");
        sb.append("<read_file path=\"java/MainActivity.java\"/>   read a file (optional start=\"10\" end=\"80\" for a line range)\n");
        sb.append("<write_file path=\"res/layout/main.xml\">\n(COMPLETE file content)\n</write_file>   create a file or replace it completely\n");
        sb.append("<patch_file path=\"java/MainActivity.java\">\n<<<<<<< SEARCH\n(lines that exist now, copied exactly)\n=======\n(lines that replace them)\n>>>>>>> REPLACE\n</patch_file>\n")
                .append("   change part of a file. You can put several SEARCH/REPLACE blocks in one patch.\n");
        sb.append("<delete_file path=\"java/Old.java\"/>   delete a file\n");
        sb.append("<read_build_log/>                    show the compile errors of the user's last build\n");
        sb.append("<build_project/>                     compile the project for real (nothing is installed). Returns BUILD_SUCCESS or the error lines\n");
        sb.append("<check_ui screen=\"main\"/>          draw res/layout/main.xml from the built app and list layout problems (misaligned rows, overlaps, cut-off text, tiny buttons) plus a compact view tree. Builds first if needed\n\n");

        sb.append("## Rules\n");
        sb.append("- Always read_file a file before you change it, unless you are creating it. Never edit from memory.\n");
        sb.append("- Prefer patch_file for small changes. SEARCH must match the file exactly (including indentation) and match ONE place only; include a line or two of context.\n");
        sb.append("- write_file needs the COMPLETE file. Never write placeholders like \"...\" or \"// rest of the code\". If a file would be very long, split it into several files.\n");
        sb.append("- Your reply length is limited. Write ONE big file per reply (layout first, then the Java that uses exactly the ids in that layout), keep chatter to one line, and keep each file under ~300 lines. A reply that gets cut off loses the file.\n");
        sb.append("- Do not wrap file contents in markdown code fences inside the tags.\n");
        sb.append("- Paths are relative to the project: java/, res/, assets/").append(f.aiProject ? ", AndroidManifest.xml" : "").append(", PROJECT.md. Do not write app/src/main/.\n");
        sb.append("- WARNING lines in a tool result are real problems in the file you just wrote. Fix them before you finish.\n");
        sb.append("- After you finish changing files, call build_project to check that it compiles. If it fails, fix the errors it lists and build again. ")
                .append("Do not stop while the build is failing (you get at most ").append(AiAgent.MAX_BUILDS).append(" builds per message; then explain what is still wrong).\n");
        sb.append("- Whenever you create or change a layout, call check_ui for that screen and fix the ISSUES it reports, then check again. ")
                .append("Views the tool marks \"custom view, not drawn\" are your own or library classes: their inside can't be judged, only their size and position.\n");
        sb.append("- A successful build only proves it compiles, not that it looks or works right. Check your own work carefully: every class you use must be imported, every id/resource you reference must exist, every Activity must be declared in the manifest.\n");
        sb.append("- Do NOT call build_project until ALL the files of the feature are written (java, layouts, manifest). Write everything first, build once.\n");
        sb.append("- When one of your classes uses another of your classes (methods, interfaces, constants), use EXACTLY the names declared in that class: read_file it if you are not sure. ")
                .append("In Java use only ids that exist in the layout (R.id.x needs android:id=\"@+id/x\"). Mismatches between your own files are the #1 cause of failed builds.\n");
        sb.append("- NEVER write <tool_results>, [TOOL RESULTS] or a made-up result, not even as an example. Only the IDE writes results. After a tool tag, stop and wait.\n");
        sb.append("- Be efficient: put SEVERAL tool calls in one reply (read all the files you need at once, write all new files together). Don't re-read a file you just wrote. ")
                .append("Don't call check_ui until the screen's code is finished; it builds by itself if needed, so don't call build_project right before it. Don't think longer than needed on simple changes.\n");
        sb.append("- Keep going until the task is done, then give a short summary in plain words: what you changed and anything the user must do (like tapping Run). If something is impossible, say so honestly instead of faking it.\n");
        sb.append("- If you learn something future work needs (architecture, decisions, TODOs), keep it short in PROJECT.md.\n\n");

        sb.append("## Project\n");
        sb.append("App: ").append(nz(f.appName)).append("  |  package: ").append(nz(f.packageName)).append('\n');
        sb.append("minSdk ").append(f.minSdk).append("  |  Java language level ").append(f.javaLevel);
        if (f.javaLevel.startsWith("1.7")) {
            sb.append(" (no lambdas, no method references, no streams, no try-with-resources on older devices)");
        } else {
            sb.append(" (lambdas and method references are fine)");
        }
        sb.append('\n');
        sb.append("Build: compiled on the phone with ECJ + D8 + AAPT2. There is NO Gradle, so you can't add Maven dependencies. ")
                .append("Use only the Android SDK");
        if (f.appCompat || f.material3) sb.append(", AndroidX AppCompat").append(f.material3 ? " and Material Components (Material 3 enabled)" : "");
        sb.append(".\n");
        if (f.localLibraries != null && !f.localLibraries.isEmpty()) {
            sb.append("Extra libraries added by the user: ").append(String.join(", ", f.localLibraries)).append('\n');
        }

        if (f.aiProject) {
            sb.append("\nThis is an AI PROJECT: you own the whole source tree (java/, res/, assets/, AndroidManifest.xml). ")
                    .append("The user does not use visual blocks here.\n")
                    .append("- The manifest's package is set automatically by the IDE. Never add <uses-sdk> (minSdk is set by the IDE). Set android:exported on every activity with an intent-filter.\n")
                    .append("- Every Activity, Service and Receiver you create MUST be declared in AndroidManifest.xml, and every permission you need added there.\n")
                    .append("- Layouts live in res/layout/. The default layout is res/layout/main.xml.\n")
                    .append("- Use @string/ and @color/ resources from res/values/ when it makes sense; strings.xml, colors.xml and styles.xml already exist there. The theme is @style/AppTheme.\n");
        } else {
            sb.append("\nThis is a BLOCK PROJECT (visual blocks). You can NOT change the blocks, the visual View editor, or AndroidManifest.xml. ")
                    .append("What you can edit are the project's own custom files: java/ (Java Manager), res/ (Resource Manager), assets/. ")
                    .append("The IDE generates MainActivity and the layouts from the blocks, so new classes you write are NOT used by the app unless the blocks call them. ")
                    .append("Do NOT build a whole new app, game or screen here. If the user wants one, tell them to tap More → Make AI project first, and stop. ")
                    .append("Otherwise say exactly what to do in the editor.\n");
        }

        sb.append("\n## Files now\n");
        if (fileTree == null || fileTree.isEmpty()) {
            sb.append("(no files yet)\n");
        } else {
            int shown = Math.min(fileTree.size(), 120);
            for (int i = 0; i < shown; i++) sb.append(fileTree.get(i)).append('\n');
            if (fileTree.size() > shown) sb.append("… and ").append(fileTree.size() - shown).append(" more (use list_files)\n");
        }

        if (projectNotes != null && !projectNotes.trim().isEmpty()) {
            String n = projectNotes.trim();
            if (n.length() > 4000) n = n.substring(0, 4000) + "\n… (PROJECT.md cut)";
            sb.append("\n## PROJECT.md (your notes from earlier)\n").append(n).append('\n');
        }

        if (f.extra != null && !f.extra.trim().isEmpty()) {
            sb.append("\n## Extra instructions from the user\n").append(f.extra.trim()).append('\n');
        }
        return sb.toString();
    }

    private static String nz(String s) {
        return s == null || s.isEmpty() ? "?" : s;
    }
}
