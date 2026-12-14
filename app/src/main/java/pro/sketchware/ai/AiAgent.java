package pro.sketchware.ai;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;

/**
 * Runs one user request to completion: ask the AI, run the tools it asks for, send the results back, repeat.
 * {@link #run} blocks, so call it from a background thread. All callbacks go through {@code ui}.
 */
public final class AiAgent {

    public static final int MAX_STEPS = 24;
    public static final int MAX_BUILDS = 7;
    private static final long BUILD_TIMEOUT_MS = 10 * 60 * 1000L;
    private static final int OLD_RESULT_CHARS = 1200;

    public interface ChatBackend {
        void chat(AiConfig cfg, List<AiMessage> history, AiClient.StreamListener listener);

        void cancel();
    }

    public interface Callback {
        /** A new message should appear in the chat (it may still be streaming). */
        void onAdd(AiMessage m);

        /** Content of a streaming message changed. */
        void onUpdate(AiMessage m);

        /** Turn is over. error = null on success. */
        void onFinished(String error, boolean cancelled);
    }

    private final ChatBackend backend;
    private final AiWorkspace ws;
    private final AiConfig cfg;
    private final AiPrompts.Facts facts;
    private final Callback cb;
    private final Executor ui;
    private BuildRunner buildRunner;
    private UiRunner uiRunner;
    private int builds;
    /** true until a build succeeded after the last file change, so check_ui knows to build first */
    private boolean needsBuild = true;
    private volatile boolean cancelled;

    public AiAgent(ChatBackend backend, AiWorkspace ws, AiConfig cfg, AiPrompts.Facts facts, Callback cb, Executor ui) {
        this.backend = backend;
        this.ws = ws;
        this.cfg = cfg;
        this.facts = facts;
        this.cb = cb;
        this.ui = ui;
    }

    /** Starts a real build of the project and returns its outcome (blocking, null = timed out or cancelled). */
    public interface BuildRunner {
        /** @return null if the build could not be started, with the reason in {@code why[0]} */
        AiBuildBridge.Outcome build(java.util.function.BooleanSupplier cancelled, String[] why) throws InterruptedException;
    }

    public AiAgent withBuildRunner(BuildRunner r) {
        this.buildRunner = r;
        return this;
    }

    /** Draws a screen of the last built APK and returns the UI report text. Blocking. */
    public interface UiRunner {
        String check(String screen) throws InterruptedException;
    }

    public AiAgent withUiRunner(UiRunner r) {
        this.uiRunner = r;
        return this;
    }

    public void cancel() {
        cancelled = true;
        backend.cancel();
    }

    /**
     * @param chat   the whole chat so far, the last message being the user's new request
     * @param turnId unique id used for the undo journal
     */
    public void run(List<AiMessage> chat, String turnId) {
        AiFileTools.Journal journal = new AiFileTools.Journal();
        AiFileTools tools = new AiFileTools(ws, journal);
        List<AiMessage> send = compact(chat);
        final int turnStart = send.size();
        String error = null;
        cutNudges = 0;
        try {
            File d = ws.undoDir() == null ? null : ws.undoDir().getParentFile();
            if (d != null) new File(d, "last_turn.log").delete();
        } catch (Exception ignored) {
        }
        turnLog("TURN START model=" + cfg.model + " thinking=" + cfg.thinking + " maxTokens=" + cfg.maxTokens);
        Map<String, Integer> seen = new HashMap<>();

        try {
            for (int step = 0; step < MAX_STEPS && !cancelled; step++) {
                AiConfig c = cfg.copy();
                String notes = readNotes();
                c.systemPrompt = AiPrompts.build(facts, tools.allFiles(), notes);

                final AiMessage reply = new AiMessage(AiMessage.ASSISTANT, "");
                reply.streaming = true;
                post(() -> cb.onAdd(reply));

                final StringBuilder text = new StringBuilder();
                final StringBuilder thought = new StringBuilder();
                final boolean[] truncated = {false};
                final int[] thoughtChars = {0};
                final String[] fail = {null};
                final AiClient.StreamListener listener = new AiClient.StreamListener() {
                    @Override
                    public void onDelta(String t) {
                        text.append(t);
                        final String snap = text.toString();
                        post(() -> {
                            reply.content = snap;
                            cb.onUpdate(reply);
                        });
                    }

                    @Override
                    public void onTruncated() {
                        truncated[0] = true;
                    }

                    @Override
                    public void onThought(String t) {
                        thought.append(t);
                        if (thought.length() > 6000) thought.delete(0, thought.length() - 6000);
                        thoughtChars[0] += t.length();
                        final String snap = thought.toString();
                        final int total = thoughtChars[0];
                        post(() -> {
                            reply.thinking = snap;
                            reply.thinkingChars = total;
                            cb.onUpdate(reply);
                        });
                    }

                    @Override
                    public void onDone(int in, int out) {
                    }

                    @Override
                    public void onError(String message) {
                        fail[0] = message;
                    }
                };
                int attempt = 0;
                while (true) {
                    // after a rate limit, space the requests out for the rest of this task
                    if (paceMs > 0 && lastRequestAt > 0) {
                        long gap = lastRequestAt + paceMs - System.currentTimeMillis();
                        if (gap > 0) {
                            final long g = gap;
                            post(() -> {
                                reply.content = "⏳ Pausing " + (g / 1000 + 1) + "s to stay under the rate limit…";
                                cb.onUpdate(reply);
                            });
                            sleepCancellable(gap);
                            if (cancelled) break;
                        }
                    }
                    lastRequestAt = System.currentTimeMillis();
                    text.setLength(0);
                    truncated[0] = false;
                    thought.setLength(0);
                    thoughtChars[0] = 0;
                    fail[0] = null;
                    backend.chat(c, new ArrayList<>(send), listener);
                    if (fail[0] == null || cancelled || !AiRetry.isTransient(fail[0]) || attempt >= AiRetry.MAX_RETRIES) break;
                    attempt++;
                    long wait = AiRetry.delayMs(attempt, fail[0]);
                    if (fail[0].toLowerCase(java.util.Locale.ROOT).contains("429")) paceMs = Math.max(paceMs, (long) (7000 * AiRetry.delayScale));
                    final String note = "⏳ " + AiModels.shortError(fail[0]) + "\n" + rawDetail(fail[0]) + "\nRetrying in " + (wait / 1000) + "s (try "
                            + attempt + " of " + AiRetry.MAX_RETRIES + ")…";
                    post(() -> {
                        reply.content = note;
                        cb.onUpdate(reply);
                    });
                    sleepCancellable(wait);
                    if (cancelled) break;
                }

                String raw = text.toString();
                final boolean fakeResults = AiToolParser.fakeResultsAt(raw) >= 0;
                String full = AiToolParser.stripFakeResults(raw); // the IDE alone writes tool results
                List<AiToolParser.Call> calls = AiToolParser.parse(full);
                String kept = AiToolParser.cutAfterLastCall(full, calls);

                if (fail[0] != null && !cancelled) {
                    final String msg = fail[0] + AiRetry.advice(fail[0]);
                    post(() -> {
                        reply.streaming = false;
                        reply.error = true;
                        reply.content = kept.isEmpty() ? msg : kept + "\n\n" + msg;
                        cb.onUpdate(reply);
                    });
                    error = msg;
                    break;
                }

                final String shown = kept;
                final boolean empty = shown.trim().isEmpty();
                post(() -> {
                    reply.streaming = false;
                    reply.content = shown;
                    cb.onUpdate(reply);
                });
                if (cancelled) break;
                if (empty) {
                    error = "The AI returned an empty reply.";
                    post(() -> {
                        reply.error = true;
                        reply.content = "The AI returned an empty reply.";
                        cb.onUpdate(reply);
                    });
                    break;
                }
                send.add(new AiMessage(AiMessage.ASSISTANT, shown));

                turnLog("step " + step + ": reply " + raw.length() + " chars, thinking text received: " + thoughtChars[0] + " chars");
                if (truncated[0]) {
                    turnLog("step " + step + ": reply CUT OFF by the output limit (" + full.length() + " chars, calls=" + calls.size() + ")");
                }
                if (calls.isEmpty() && truncated[0] && cutNudges < 3) {
                    // cut off before it got to any tool call: do NOT treat that as "finished"
                    cutNudges++;
                    send.add(new AiMessage(AiMessage.USER, "[IDE NOTICE] Your last reply was cut off by the output limit before you finished. "
                            + "Carry on with the next step now: use tool tags, write ONE file per reply, keep any explanation to one short line."));
                    post(() -> {
                        AiMessage n = new AiMessage(AiMessage.ASSISTANT, "↻ The reply hit the output limit, asking the AI to continue…");
                        n.kind = AiMessage.KIND_NOTICE;
                        cb.onAdd(n);
                    });
                    continue;
                }
                if (calls.isEmpty() && fakeResults && fakeNudges < 2) {
                    // the model pretended to run tools: don't believe it, make it do the real thing
                    fakeNudges++;
                    send.add(new AiMessage(AiMessage.USER, "[IDE NOTICE] Your last reply contained text that looked like tool results. "
                            + "Nothing was run. Never write tool results yourself: output the tool tag, then STOP and wait for the IDE's reply. "
                            + "Do now what you intended, with real tool tags."));
                    continue;
                }
                if (calls.isEmpty()) break; // finished: plain answer

                // ---- run tools
                StringBuilder results = new StringBuilder("[TOOL RESULTS — from the IDE]\n");
                StringBuilder summary = new StringBuilder();
                boolean loop = false;
                boolean buildFailed = false;
                for (AiToolParser.Call call : calls) {
                    String sig = call.signature();
                    int n = seen.merge(sig, 1, Integer::sum);
                    AiFileTools.Result r;
                    final long t0 = System.currentTimeMillis();
                    if (n >= 3 && !call.name.equals(AiToolParser.WRITE_FILE) && !call.name.equals(AiToolParser.PATCH_FILE)) {
                        loop = true;
                        r = AiFileTools.Result.error("you already did exactly this " + n + " times. Stop repeating it and do something different, or finish.");
                    } else if (n >= 3) {
                        loop = true;
                        r = AiFileTools.Result.error("this exact change was already tried " + n + " times. Stop and explain to the user what is blocking you.");
                    } else if (AiToolParser.BUILD_PROJECT.equals(call.name)) {
                        r = runBuild();
                        if (!r.ok) buildFailed = true;
                    } else if (AiToolParser.CHECK_UI.equals(call.name) && buildFailed) {
                        r = AiFileTools.Result.error("skipped: the build in this same reply failed. Fix the build errors first.");
                    } else if (AiToolParser.CHECK_UI.equals(call.name)) {
                        r = runUi(call.attrs.get("screen"));
                    } else {
                        r = tools.run(call);
                    }
                    if (r.ok && (call.name.equals(AiToolParser.WRITE_FILE) || call.name.equals(AiToolParser.PATCH_FILE)
                            || call.name.equals(AiToolParser.DELETE_FILE))) {
                        seen.clear(); // state changed, re-reading is legitimate again
                        needsBuild = true;
                    }
                    results.append("\n### ").append(AiToolParser.summary(call, true)).append('\n').append(r.text).append('\n');
                    if (summary.length() > 0) summary.append('\n');
                    long took = System.currentTimeMillis() - t0;
                    turnLog("step " + step + ": " + AiToolParser.summary(call, false) + " -> " + (r.ok ? "ok" : "ERROR") + " " + took + "ms | " + firstLine(r.text));
                    summary.append(r.ok ? "✓ " : "✗ ").append(firstLine(r.text));
                    if (r.text.contains("PRECHECK_FAILED")) {
                        for (String ln : r.text.split("\n")) {
                            if (ln.startsWith("- ")) {
                                summary.append("\n   ").append(ln.length() > 150 ? ln.substring(0, 150) + "…" : ln);
                                break;
                            }
                        }
                    }
                    if (took >= 2000) summary.append("  ·  ").append(took / 1000).append("s");
                }
                if (truncated[0]) {
                    results.append("\nIMPORTANT: your reply hit the output limit and was cut. Write ONE large file per reply, "
                            + "no long explanations, then continue with the next file.\n");
                }
                results.append("\nContinue the task. If everything is done, give the user a short summary and use no more tools.");

                final AiMessage tr = new AiMessage(AiMessage.USER, results.toString());
                tr.kind = AiMessage.KIND_TOOL_RESULT;
                if (tr.content.length() > 6000) tr.content = tr.content.substring(0, 6000) + "\n… (shortened in the saved chat)";
                tr.summary = summary.toString();
                send.add(new AiMessage(AiMessage.USER, results.toString()));
                shrinkTurn(send, turnStart);
                post(() -> cb.onAdd(tr));

                if (loop && n(seen) >= 5) {
                    error = "Stopped: the AI kept repeating the same action.";
                    break;
                }
                if (step == MAX_STEPS - 1) {
                    error = "Stopped after " + MAX_STEPS + " steps. Send a message to let it continue.";
                }
            }
        } catch (Throwable t) {
            error = "Agent error: " + t;
        }

        // ---- changes + undo
        if (!journal.isEmpty()) {
            String undoId = turnId;
            try {
                AiFileTools.saveJournal(ws.undoDir(), undoId, journal);
                final AiMessage ch = new AiMessage(AiMessage.ASSISTANT, journal.summary());
                ch.kind = AiMessage.KIND_CHANGES;
                ch.undoId = undoId;
                post(() -> cb.onAdd(ch));
            } catch (Exception e) {
                error = error != null ? error : "Files changed but Undo could not be saved: " + e.getMessage();
            }
        }
        final String err = error;
        final boolean wasCancelled = cancelled;
        turnLog("TURN END: " + (err != null ? "stopped: " + err : wasCancelled ? "cancelled by user" : "finished normally"));
        post(() -> cb.onFinished(err, wasCancelled));
    }

    private AiFileTools.Result runBuild() {
        if (buildRunner == null) return AiFileTools.Result.error("building is not available here. Ask the user to tap Run.");
        if (builds >= MAX_BUILDS) {
            return AiFileTools.Result.error("build limit reached (" + MAX_BUILDS + " per message). Stop and tell the user what is still failing.");
        }
        String pre = AiPrecheck.run(ws);
        if (!pre.isEmpty()) {
            // caught for free, no 40-second build wasted
            return AiFileTools.Result.error("PRECHECK_FAILED (no build was run). Fix these first:\n" + pre
                    + "\nUse only ids/resources that exist, or add them. Then call build_project again.");
        }
        builds++;
        try {
            String[] why = {null};
            AiBuildBridge.Outcome o = buildRunner.build(() -> cancelled, why);
            if (o == null) {
                return AiFileTools.Result.error(why[0] != null ? why[0] : "the build did not finish (timed out or was cancelled).");
            }
            if (o.ok) {
                needsBuild = false;
                return AiFileTools.Result.ok("BUILD_SUCCESS. The APK compiled without errors (not installed). "
                        + "Tell the user to tap Run to install it, unless you still want to improve something.");
            }
            String log = AiBuildLog.condense(o.log);
            return new AiFileTools.Result(false, "BUILD_FAILED (attempt " + builds + " of " + MAX_BUILDS + "). Errors:\n"
                    + (log.isEmpty() ? "(no details were captured, try read_build_log)" : log)
                    + "\nFix the cause in the files, then call build_project again.");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return AiFileTools.Result.error("build interrupted");
        }
    }

    private AiFileTools.Result runUi(String screen) {
        if (uiRunner == null) return AiFileTools.Result.error("the UI check is not available here.");
        if (needsBuild) {
            AiFileTools.Result b = runBuild();
            if (!b.ok) return b;
        }
        try {
            String text = uiRunner.check(screen == null ? "" : screen.trim());
            // a real report starts with "SCREEN"; anything else is a failure message
            return text.startsWith("SCREEN") ? AiFileTools.Result.ok(text) : AiFileTools.Result.error(text);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return AiFileTools.Result.error("UI check interrupted");
        }
    }

    private static int n(Map<String, Integer> seen) {
        int max = 0;
        for (int v : seen.values()) max = Math.max(max, v);
        return max;
    }

    private String readNotes() {
        File f = ws.topFile("PROJECT.md");
        if (f == null || !f.isFile()) return "";
        try {
            return AiFileTools.readText(f);
        } catch (Exception e) {
            return "";
        }
    }

    private void post(Runnable r) {
        ui.execute(r);
    }

    private long paceMs = 0, lastRequestAt = 0;
    private int fakeNudges = 0, cutNudges = 0;

    /** Plain-text log of this task, kept in the project (More → Copy AI log) so a mystery stop can be diagnosed. */
    private void turnLog(String line) {
        try {
            File dir = ws.undoDir() == null ? null : ws.undoDir().getParentFile();
            if (dir == null) return;
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
            try (java.io.FileWriter w = new java.io.FileWriter(new File(dir, "last_turn.log"), true)) {
                w.write(new java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(new java.util.Date()) + "  " + line + "\n");
            }
        } catch (Exception ignored) {
        }
    }

    /** What the server literally said (first ~220 chars), so the user can see the real reason. */
    static String rawDetail(String err) {
        String d = err == null ? "" : err.replaceFirst("^HTTP \\d+:\\s*", "").replaceAll("\\s+", " ").trim();
        return "Server said: " + (d.length() > 220 ? d.substring(0, 220) + "…" : d);
    }

    private void sleepCancellable(long ms) {
        for (long waited = 0; waited < ms && !cancelled; waited += 250) {
            try {
                Thread.sleep(250);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                cancelled = true;
            }
        }
    }

    private static String firstLine(String s) {
        int i = s.indexOf('\n');
        String l = i < 0 ? s : s.substring(0, i);
        return l.length() > 140 ? l.substring(0, 140) + "…" : l;
    }

    /**
     * Messages to send to the AI. Everything before the user's newest request is shrunk:
     * finished tool tags become plain notes (so the AI doesn't copy placeholders) and old tool results are cut.
     */
    static final int KEEP_FULL_RESULTS = 3;
    static final int OLD_MSG_CHARS = 3000;
    static final int HISTORY_BUDGET = 48000;

    /** Keeps requests small during one turn: old write bodies and old tool results are replaced by short notes. */
    static void shrinkTurn(List<AiMessage> send, int turnStart) {
        int resultsSeen = 0;
        for (int i = send.size() - 1; i >= turnStart && i >= 0; i--) {
            AiMessage m = send.get(i);
            if (m.isUser()) {
                if (m.content != null && m.content.startsWith("[TOOL RESULTS")) {
                    resultsSeen++;
                    if (resultsSeen > KEEP_FULL_RESULTS) send.set(i, new AiMessage(m.role, condenseResult(m.content)));
                }
            } else if (i < send.size() - 1) {
                send.set(i, new AiMessage(m.role, AiToolParser.toHistory(m.content)));
            }
        }
    }

    static String condenseResult(String c) {
        if (c.length() < 400) return c;
        StringBuilder b = new StringBuilder("[TOOL RESULTS — old output removed]\n");
        for (String sec : c.split("\n### ")) {
            if (sec.startsWith("[TOOL RESULTS")) continue;
            int nl = sec.indexOf('\n');
            String title = nl < 0 ? sec : sec.substring(0, nl);
            String body = nl < 0 ? "" : sec.substring(nl + 1).trim();
            if (body.length() > 160) body = body.substring(0, 160) + "… (old output removed)";
            b.append("\n### ").append(title).append('\n').append(body).append('\n');
            if (b.length() > 2500) break;
        }
        return b.toString();
    }

    static List<AiMessage> compact(List<AiMessage> chat) {
        List<AiMessage> out = compact0(chat);
        int total = 0;
        for (AiMessage m : out) total += m.content.length();
        while (total > HISTORY_BUDGET && out.size() > 1) {
            total -= out.remove(0).content.length();
            while (out.size() > 1 && !out.get(0).isUser()) total -= out.remove(0).content.length();
        }
        return out;
    }

    private static List<AiMessage> compact0(List<AiMessage> chat) {
        int lastUser = -1;
        for (int i = chat.size() - 1; i >= 0; i--) {
            AiMessage m = chat.get(i);
            if (m.isUser() && m.kind == null && !m.error) {
                lastUser = i;
                break;
            }
        }
        List<AiMessage> out = new ArrayList<>();
        for (int i = 0; i < chat.size(); i++) {
            AiMessage m = chat.get(i);
            if (m.error || m.isLocalOnly() || m.content == null || m.content.trim().isEmpty()) continue;
            String content = m.content;
            if (i < lastUser) {
                if (!m.isUser()) {
                    content = AiToolParser.toHistory(content);
                    if (content.length() > OLD_MSG_CHARS) content = content.substring(0, 2500) + "\n… (shortened)";
                } else if (AiMessage.KIND_TOOL_RESULT.equals(m.kind) && content.length() > OLD_RESULT_CHARS) {
                    content = content.substring(0, OLD_RESULT_CHARS) + "\n… (old result cut)";
                }
            }
            if (!out.isEmpty() && out.get(out.size() - 1).role.equals(m.role)) {
                AiMessage last = out.get(out.size() - 1);
                out.set(out.size() - 1, new AiMessage(last.role, last.content + "\n\n" + content));
            } else {
                out.add(new AiMessage(m.role, content));
            }
        }
        return out;
    }
}
