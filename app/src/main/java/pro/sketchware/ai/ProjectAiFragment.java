package pro.sketchware.ai;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.fragment.app.Fragment;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.card.MaterialCardView;
import com.google.android.material.color.MaterialColors;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.gson.Gson;
import com.google.gson.JsonObject;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import io.noties.markwon.Markwon;
import pro.sketchware.R;
import pro.sketchware.diagnostics.Diagnostics;

/** The "AI" tab inside a project: chat + the AI reading and editing this project's files. */
public class ProjectAiFragment extends Fragment {

    private static final String ARG_SC_ID = "sc_id";
    private static final long UI_THROTTLE_MS = 90;
    private static final int T_CHAT = 0, T_RESULT = 1, T_CHANGES = 2;

    public static ProjectAiFragment newInstance(String scId) {
        ProjectAiFragment f = new ProjectAiFragment();
        Bundle b = new Bundle();
        b.putString(ARG_SC_ID, scId);
        f.setArguments(b);
        return f;
    }

    /** Projects where the user chose "Keep blocks" this app session. */
    private static final java.util.Set<String> blockModeAccepted = new java.util.HashSet<>();

    private final List<AiMessage> messages = new ArrayList<>();
    private final AiClient client = new AiClient();
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Gson gson = new Gson();

    private String scId;
    private AiProject project;
    private AiConfig config;
    private Markwon markwon;
    private Adapter adapter;
    private RecyclerView list;
    private TextView emptyView;
    private TextView banner;
    private TextView input;
    private MaterialButton sendButton;

    private AiAgent agent;
    private boolean running;
    private AiMessage dirtyMessage;
    private boolean flushScheduled;

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container, @Nullable Bundle savedInstanceState) {
        return inflater.inflate(R.layout.fragment_project_ai, container, false);
    }

    @Override
    public void onViewCreated(@NonNull View v, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(v, savedInstanceState);
        scId = requireArguments().getString(ARG_SC_ID);
        project = new AiProject(scId);
        markwon = Markwon.create(requireContext());

        banner = v.findViewById(R.id.banner);
        list = v.findViewById(R.id.messages);
        emptyView = v.findViewById(R.id.empty_view);
        input = v.findViewById(R.id.input);
        sendButton = v.findViewById(R.id.send_button);

        LinearLayoutManager lm = new LinearLayoutManager(requireContext());
        lm.setStackFromEnd(true);
        list.setLayoutManager(lm);
        adapter = new Adapter();
        list.setAdapter(adapter);

        messages.addAll(AiChatStore.load(project.chatFile()));
        if (runningMarker().exists() && !ACTIVE.contains(project.scId())) {
            // the last task never reported back: the app was closed, frozen or crashed during it
            markRunning(false);
            AiMessage n = new AiMessage(AiMessage.ASSISTANT, "⚠️ The last task was interrupted (the app was closed, put to sleep or crashed). "
                    + "Everything the AI had already written is saved. Send \"continue\" to pick it up.");
            n.kind = AiMessage.KIND_NOTICE;
            messages.add(n);
            AiChatStore.save(project.chatFile(), messages);
        }
        adapter.notifyDataSetChanged();
        scrollToBottom();

        v.findViewById(R.id.btn_run).setOnClickListener(x -> runApp());
        v.findViewById(R.id.btn_files).setOnClickListener(x -> showFiles());
        v.findViewById(R.id.btn_undo).setOnClickListener(x -> undoLast());
        v.findViewById(R.id.btn_fix).setOnClickListener(x -> fixBuild());
        v.findViewById(R.id.btn_more).setOnClickListener(this::showMore);
        sendButton.setOnClickListener(x -> {
            if (running) {
                if (agent != null) agent.cancel();
            } else {
                send();
            }
        });
        refreshHeader();
    }

    @Override
    public void onResume() {
        super.onResume();
        config = loadConfig();
        refreshHeader();
        String pre = AiChatStore.pendingPrefill;
        if (pre != null && !pre.isEmpty() && input != null) {
            input.setText(pre);
            AiChatStore.pendingPrefill = null;
        }
    }

    @Override
    public void onPause() {
        super.onPause();
        saveChat();
    }

    @Override
    public void onDestroyView() {
        saveChat();
        super.onDestroyView();
    }

    @Override
    public void onDestroy() {
        if (agent != null) agent.cancel();
        executor.shutdownNow();
        ui.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    // ----------------------------------------------------------------- config

    private AiConfig loadConfig() {
        AiConfig c = AiConfig.load(requireContext());
        String override = projectModel();
        if (!override.isEmpty()) c.model = override;
        String th = projectValue("thinking");
        if (!th.isEmpty()) c.thinking = AiThinking.normalize(th);
        return c;
    }

    private String projectModel() {
        return projectValue("model");
    }

    private String projectValue(String key) {
        try {
            File f = project.configFile();
            if (!f.isFile()) return "";
            JsonObject o = gson.fromJson(AiFileTools.readText(f), JsonObject.class);
            return o != null && o.has(key) ? o.get(key).getAsString().trim() : "";
        } catch (Exception e) {
            return "";
        }
    }

    private void setProjectModel(String model) {
        setProjectValue("model", model);
    }

    /** Writes one key of the project's config.json (empty = remove it), keeping the others. */
    private void setProjectValue(String key, String value) {
        try {
            File f = project.configFile();
            JsonObject o = f.isFile() ? gson.fromJson(AiFileTools.readText(f), JsonObject.class) : null;
            if (o == null) o = new JsonObject();
            if (value == null || value.isEmpty()) o.remove(key);
            else o.addProperty(key, value);
            AiFileTools.writeText(f, gson.toJson(o));
        } catch (Exception e) {
            Toast.makeText(requireContext(), "Couldn't save: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
        config = loadConfig();
        refreshHeader();
    }

    private void refreshHeader() {
        if (banner == null) return;
        boolean ai = project.isAiProject();
        String model = config != null && config.isReady() ? config.model : "not set up";
        banner.setText((ai ? "AI project — the AI owns all the code"
                : "⚠ Block project: the AI can't change screens or the manifest. Tap here to make it an AI project")
                + "  ·  " + model);
        banner.setOnClickListener(ai ? null : x -> convertDialog());
        emptyView.setText(ai
                ? "Describe the app you want.\nThe AI writes the Java, layouts and manifest,\nthen you tap Run."
                : "Ask the AI to add or fix code in this project.\nIt can't change blocks or the visual editor.\nTip: More → Make AI project lets it build everything.");
        emptyView.setVisibility(messages.isEmpty() ? View.VISIBLE : View.GONE);
    }

    // ------------------------------------------------------------------- send

    private void send() {
        String text = input.getText().toString().trim();
        if (text.isEmpty()) return;
        if (config == null || !config.isReady()) {
            new MaterialAlertDialogBuilder(requireContext())
                    .setTitle("AI not set up")
                    .setMessage("Add your API key, base URL and model first.")
                    .setPositiveButton("Open settings", (d, w) -> startActivity(new Intent(requireContext(), AiSettingsActivity.class)))
                    .setNegativeButton("Cancel", null)
                    .show();
            return;
        }
        if (!project.isAiProject() && !blockModeAccepted.contains(scId)) {
            new MaterialAlertDialogBuilder(requireContext())
                    .setTitle("This is a block project")
                    .setMessage("In a block project the AI can NOT change the screen, MainActivity or the manifest, "
                            + "so a new app or game won't show up when you Run.\n\n"
                            + "To let the AI build the whole app, make it an AI project. You can switch back anytime.")
                    .setPositiveButton("Make AI project", (d, w) -> convertThen(this::send))
                    .setNeutralButton("Keep blocks", (d, w) -> {
                        blockModeAccepted.add(scId);
                        send();
                    })
                    .setNegativeButton("Cancel", null)
                    .show();
            return;
        }
        input.setText("");
        AiMessage user = new AiMessage(AiMessage.USER, text);
        messages.add(user);
        adapter.notifyItemInserted(messages.size() - 1);
        emptyView.setVisibility(View.GONE);
        scrollToBottom();
        saveChat();

        final List<AiMessage> snapshot = new ArrayList<>(messages);
        final String turnId = "t" + System.currentTimeMillis();
        String extra = config.systemPrompt != null && !config.systemPrompt.trim().equals(AiConfig.DEFAULT_SYSTEM_PROMPT.trim())
                ? config.systemPrompt : "";
        final AiPrompts.Facts facts = project.facts(requireContext(), extra);

        final android.content.Context appContext = requireContext().getApplicationContext();
        final String scIdForActive = project.scId();
        agent = new AiAgent(client, project, config.copy(), facts, new AiAgent.Callback() {
            @Override
            public void onAdd(AiMessage m) {
                if (!isAdded()) return;
                messages.add(m);
                adapter.notifyItemInserted(messages.size() - 1);
                scrollToBottom();
            }

            @Override
            public void onUpdate(AiMessage m) {
                if (!isAdded()) return;
                if (m.streaming) {
                    dirtyMessage = m;
                    if (!flushScheduled) {
                        flushScheduled = true;
                        ui.postDelayed(flushRunnable, UI_THROTTLE_MS);
                    }
                } else {
                    int i = messages.indexOf(m);
                    if (i >= 0) adapter.notifyItemChanged(i);
                    scrollToBottom();
                }
            }

            @Override
            public void onFinished(String error, boolean cancelled) {
                running = false;
                agent = null;
                markRunning(false);
                ACTIVE.remove(scIdForActive);
                AiWorkService.stop(appContext);
                if (!isAdded()) return;
                // drop an empty reply left by Stop
                for (int i = messages.size() - 1; i >= 0; i--) {
                    AiMessage m = messages.get(i);
                    if (!m.isUser() && m.kind == null && !m.error && (m.content == null || m.content.trim().isEmpty())) {
                        messages.remove(i);
                        adapter.notifyItemRemoved(i);
                    }
                }
                if (cancelled) {
                    notice("Stopped. Files already changed can be undone with the Undo button.");
                } else if (error != null) {
                    AiMessage last = messages.isEmpty() ? null : messages.get(messages.size() - 1);
                    Diagnostics.error("AI Agent", AiModels.shortError(error) + " (" + config.model + ")", error);
                    if (last == null || !last.error) notice("⚠️ " + error);
                }
                setRunning(false);
                saveChat();
                scrollToBottom();
            }
        }, ui::post).withBuildRunner(this::runBuildFromAgent).withUiRunner(this::runUiFromAgent);

        setRunning(true);
        markRunning(true);
        ACTIVE.add(project.scId());
        AiWorkService.start(requireContext().getApplicationContext());
        final AiAgent a = agent;
        executor.execute(() -> a.run(snapshot, turnId));
    }

    /** A file that exists only while the AI works: if it's still there next time, the task was interrupted. */
    private static final java.util.Set<String> ACTIVE = java.util.Collections.synchronizedSet(new java.util.HashSet<>());

    private File runningMarker() {
        File dir = project.chatFile().getParentFile();
        return new File(dir, "running.flag");
    }

    private void markRunning(boolean on) {
        try {
            File f = runningMarker();
            if (on) {
                File dir = f.getParentFile();
                if (dir != null) //noinspection ResultOfMethodCallIgnored
                    dir.mkdirs();
                //noinspection ResultOfMethodCallIgnored
                f.createNewFile();
            } else //noinspection ResultOfMethodCallIgnored
                f.delete();
        } catch (Exception ignored) {
        }
    }

    /** Runs on the agent thread: starts the real build on the UI thread and waits for it. */
    private AiBuildBridge.Outcome runBuildFromAgent(java.util.function.BooleanSupplier cancelled, String[] why)
            throws InterruptedException {
        final java.util.concurrent.atomic.AtomicBoolean started = new java.util.concurrent.atomic.AtomicBoolean();
        final java.util.concurrent.CountDownLatch gate = new java.util.concurrent.CountDownLatch(1);
        ui.post(() -> {
            try {
                if (isAdded() && getActivity() instanceof com.besome.sketch.design.DesignActivity) {
                    started.set(((com.besome.sketch.design.DesignActivity) getActivity()).startBuildForAi());
                }
            } finally {
                gate.countDown();
            }
        });
        if (!gate.await(10, java.util.concurrent.TimeUnit.SECONDS) || !started.get()) {
            AiBuildBridge.disarm();
            why[0] = "couldn't start the build (another build is already running?). Wait for it to finish, then call build_project again.";
            return null;
        }
        AiBuildBridge.Outcome o = AiBuildBridge.await(10 * 60 * 1000L, cancelled);
        if (o == null) AiBuildBridge.disarm();
        return o;
    }

    // ------------------------------------------------------------ UI preview

    /** Layout names (without .xml) the project has, "main" first. */
    private List<String> layoutNames() {
        List<String> names = new ArrayList<>();
        File dir = new File(project.dir("res"), "layout");
        File[] files = dir.listFiles();
        if (files != null) {
            for (File f : files) {
                if (f.isFile() && f.getName().endsWith(".xml")) names.add(f.getName().substring(0, f.getName().length() - 4));
            }
        }
        java.util.Collections.sort(names);
        if (names.remove("main")) names.add(0, "main");
        return names;
    }

    /** Agent thread: draw the built APK's screen on the UI thread and return the report text. */
    private String runUiFromAgent(String screen) throws InterruptedException {
        List<String> names = layoutNames();
        if (names.isEmpty()) return "There are no layout files in res/layout/ yet.";
        final String name = screen == null || screen.isEmpty() ? names.get(0) : screen.replace(".xml", "");
        if (!names.contains(name)) return "No layout named '" + name + "'. Layouts: " + names;
        final String[] out = {"The UI check did not run."};
        final java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
        ui.post(() -> {
            try {
                if (isAdded() && getActivity() instanceof com.besome.sketch.design.DesignActivity) {
                    String apk = ((com.besome.sketch.design.DesignActivity) getActivity()).getBuiltApkPath();
                    out[0] = AiUiPreview.render(requireContext(), apk, name, false).text;
                }
            } catch (Throwable t) {
                out[0] = "UI check failed: " + t;
            } finally {
                done.countDown();
            }
        });
        if (!done.await(30, java.util.concurrent.TimeUnit.SECONDS)) return "The UI check timed out.";
        return out[0];
    }

    /** Button for the user: build, then show the screen as an image with the same report the AI gets. */
    private void previewScreens() {
        if (running) return;
        final List<String> names = layoutNames();
        if (names.isEmpty()) {
            Toast.makeText(requireContext(), "No layouts yet (res/layout is empty)", Toast.LENGTH_SHORT).show();
            return;
        }
        if (names.size() == 1) {
            buildThenPreview(names.get(0));
        } else {
            new MaterialAlertDialogBuilder(requireContext())
                    .setTitle("Preview which screen?")
                    .setItems(names.toArray(new String[0]), (d, which) -> buildThenPreview(names.get(which)))
                    .show();
        }
    }

    private void buildThenPreview(String name) {
        Toast.makeText(requireContext(), "Building to preview…", Toast.LENGTH_SHORT).show();
        setRunning(true);
        executor.execute(() -> {
            String error = null;
            try {
                String[] why = {null};
                AiBuildBridge.Outcome o = runBuildFromAgent(() -> false, why);
                if (o == null) error = why[0] != null ? why[0] : "The build did not finish.";
                else if (!o.ok) error = "Build failed:\n" + AiBuildLog.condense(o.log);
            } catch (InterruptedException e) {
                error = "Interrupted";
            }
            final String err = error;
            ui.post(() -> {
                if (!isAdded()) return;
                setRunning(false);
                if (err != null) {
                    new MaterialAlertDialogBuilder(requireContext()).setTitle("Can't preview").setMessage(err)
                            .setPositiveButton("OK", null).show();
                    return;
                }
                String apk = ((com.besome.sketch.design.DesignActivity) requireActivity()).getBuiltApkPath();
                AiUiPreview.Result r = AiUiPreview.render(requireContext(), apk, name, true);
                showPreview(name, r);
            });
        });
    }

    private void showPreview(String name, AiUiPreview.Result r) {
        LinearLayout box = new LinearLayout(requireContext());
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(24, 16, 24, 16);
        if (r.bitmap != null) {
            android.widget.ImageView iv = new android.widget.ImageView(requireContext());
            iv.setAdjustViewBounds(true);
            iv.setImageBitmap(r.bitmap);
            iv.setBackgroundColor(0xFFCCCCCC);
            box.addView(iv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
        TextView tv = new TextView(requireContext());
        tv.setTypeface(Typeface.MONOSPACE);
        tv.setTextSize(11);
        tv.setTextIsSelectable(true);
        tv.setText(r.text);
        tv.setPadding(0, 16, 0, 0);
        box.addView(tv);
        ScrollView sv = new ScrollView(requireContext());
        sv.addView(box);
        new MaterialAlertDialogBuilder(requireContext())
                .setTitle("Preview: " + name + ".xml")
                .setView(sv)
                .setPositiveButton("Close", null)
                .setNeutralButton("Ask AI to fix", (d, w) -> {
                    input.setText("Check the UI of " + name + " with check_ui and fix everything that looks wrong or misaligned.");
                    send();
                })
                .show();
    }

    private final Runnable flushRunnable = () -> {
        flushScheduled = false;
        AiMessage m = dirtyMessage;
        if (m == null || !isAdded()) return;
        int i = messages.indexOf(m);
        if (i >= 0) adapter.notifyItemChanged(i);
        scrollToBottom();
    };

    private void setRunning(boolean r) {
        running = r;
        sendButton.setIconResource(r ? R.drawable.ic_mtrl_stop : R.drawable.ic_ai_send);
        sendButton.setContentDescription(r ? "Stop" : "Send");
    }

    private void notice(String text) {
        AiMessage n = new AiMessage(AiMessage.ASSISTANT, text);
        n.kind = AiMessage.KIND_NOTICE;
        messages.add(n);
        adapter.notifyItemInserted(messages.size() - 1);
    }

    private void saveChat() {
        if (project == null) return;
        List<AiMessage> toSave = new ArrayList<>();
        for (AiMessage m : messages) if (!m.streaming) toSave.add(m);
        AiChatStore.save(project.chatFile(), toSave);
    }

    // --------------------------------------------------------------- buttons

    private void showFiles() {
        AiFileTools tools = new AiFileTools(project, null);
        List<String> files = tools.allFiles();
        if (files.isEmpty()) {
            Toast.makeText(requireContext(), "No AI-editable files yet", Toast.LENGTH_SHORT).show();
            return;
        }
        new MaterialAlertDialogBuilder(requireContext())
                .setTitle("Project files (" + files.size() + ")")
                .setItems(files.toArray(new String[0]), (d, which) -> showFile(tools, files.get(which)))
                .setPositiveButton("Close", null)
                .show();
    }

    private void showFile(AiFileTools tools, String path) {
        String text;
        try {
            File f = new AiFileToolsAccess(project).resolve(path);
            text = AiFileTools.readText(f);
            if (text.length() > 30_000) text = text.substring(0, 30_000) + "\n… (cut)";
        } catch (Exception e) {
            text = "Can't show this file: " + e.getMessage();
        }
        TextView tv = new TextView(requireContext());
        tv.setTypeface(Typeface.MONOSPACE);
        tv.setTextSize(12);
        tv.setPadding(32, 16, 32, 16);
        tv.setTextIsSelectable(true);
        tv.setText(text);
        ScrollView sv = new ScrollView(requireContext());
        sv.addView(tv);
        new MaterialAlertDialogBuilder(requireContext())
                .setTitle(path)
                .setView(sv)
                .setPositiveButton("Close", null)
                .setNeutralButton("Copy", (d, w) -> copy(path, tv.getText().toString()))
                .show();
    }

    /** Install the built APK if nothing changed since that build, otherwise build + install. */
    private void runApp() {
        if (running) {
            Toast.makeText(requireContext(), "The AI is still working. Wait for it or tap Stop.", Toast.LENGTH_SHORT).show();
            return;
        }
        if (!(getActivity() instanceof com.besome.sketch.design.DesignActivity)) return;
        com.besome.sketch.design.DesignActivity da = (com.besome.sketch.design.DesignActivity) getActivity();
        if (da.isBuildingNow()) {
            Toast.makeText(requireContext(), "A build is already running", Toast.LENGTH_SHORT).show();
            return;
        }
        String apk = da.getBuiltApkPath();
        boolean fresh = false;
        if (apk != null && project.isAiProject()) {
            File f = new File(apk);
            fresh = f.isFile() && f.lastModified() >= newestSourceTime(project.dir("java").getParentFile());
        }
        da.runFromAiTab(fresh);
    }

    private static long newestSourceTime(File dir) {
        long t = 0;
        File[] kids = dir == null ? null : dir.listFiles();
        if (kids == null) return t;
        for (File k : kids) t = Math.max(t, k.isDirectory() ? newestSourceTime(k) : k.lastModified());
        return t;
    }

    private void fixBuild() {
        if (running) return;
        String log = project.lastBuildLog();
        if (log == null || log.trim().isEmpty()) {
            Toast.makeText(requireContext(), "No saved build errors for this project. Tap Run first.", Toast.LENGTH_LONG).show();
            return;
        }
        input.setText("My last build failed. Read the build log, find the cause, fix the files, and double-check the fix.");
        send();
    }

    private void undoLast() {
        if (running) return;
        for (int i = messages.size() - 1; i >= 0; i--) {
            AiMessage m = messages.get(i);
            if (AiMessage.KIND_CHANGES.equals(m.kind) && !m.undone) {
                confirmUndo(m);
                return;
            }
        }
        Toast.makeText(requireContext(), "Nothing to undo", Toast.LENGTH_SHORT).show();
    }

    private void confirmUndo(AiMessage m) {
        new MaterialAlertDialogBuilder(requireContext())
                .setTitle("Undo these changes?")
                .setMessage(m.content)
                .setPositiveButton("Undo", (d, w) -> doUndo(m))
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void doUndo(AiMessage m) {
        AiFileTools.Journal j = AiFileTools.loadJournal(project.undoDir(), m.undoId);
        if (j == null) {
            Toast.makeText(requireContext(), "Undo data is gone (too old)", Toast.LENGTH_LONG).show();
            return;
        }
        int n = new AiFileTools(project, null).undo(j);
        m.undone = true;
        int i = messages.indexOf(m);
        if (i >= 0) adapter.notifyItemChanged(i);
        saveChat();
        Toast.makeText(requireContext(), "Restored " + n + " file(s)", Toast.LENGTH_SHORT).show();
    }

    private void showMore(View anchor) {
        PopupMenu pm = new PopupMenu(requireContext(), anchor);
        pm.getMenu().add(0, 1, 0, "Model for this project…");
        pm.getMenu().add(0, 6, 0, "Thinking for this project…");
        pm.getMenu().add(0, 2, 1, "New chat");
        pm.getMenu().add(0, 3, 2, project.isAiProject() ? "Back to block project" : "Make AI project");
        pm.getMenu().add(0, 4, 3, "AI settings (key, provider)");
        pm.getMenu().add(0, 7, 4, "Copy AI log (last task)");
        pm.setOnMenuItemClickListener(item -> {
            switch (item.getItemId()) {
                case 1:
                    askModel();
                    return true;
                case 2:
                    newChat();
                    return true;
                case 6:
                    askThinking();
                    return true;
                case 3:
                    if (project.isAiProject()) revertDialog();
                    else convertDialog();
                    return true;
                case 4:
                    startActivity(new Intent(requireContext(), AiSettingsActivity.class));
                    return true;
                case 7:
                    copyAiLog();
                    return true;
                default:
                    return false;
            }
        });
        pm.show();
    }

    private void askModel() {
        final AiConfig global = AiConfig.load(requireContext());
        if (!global.isReady()) {
            Toast.makeText(requireContext(), "Set up your API key in AI settings first", Toast.LENGTH_LONG).show();
            return;
        }
        Toast.makeText(requireContext(), "Loading models…", Toast.LENGTH_SHORT).show();
        executor.execute(() -> {
            List<String> list = null;
            try {
                list = client.listModels(global);
            } catch (Exception ignored) {
            }
            final List<String> result = list;
            ui.post(() -> {
                if (!isAdded()) return;
                if (result == null || result.isEmpty()) {
                    askModelText();
                    return;
                }
                List<String> chat = AiModels.recommendedFirst(AiModels.chatModels(result));
                String[] items = new String[chat.size() + 2];
                items[0] = "Use the global model (" + global.model + ")";
                for (int i = 0; i < chat.size(); i++) items[i + 1] = (i == 0 ? "★ " : "") + chat.get(i);
                items[items.length - 1] = "Other… (type a model name)";
                String cur = projectModel();
                new MaterialAlertDialogBuilder(requireContext())
                        .setTitle("Model for this project" + (cur.isEmpty() ? "" : " (now: " + cur + ")"))
                        .setItems(items, (d, which) -> {
                            if (which == 0) setProjectModel("");
                            else if (which == items.length - 1) askModelText();
                            else setProjectModel(chat.get(which - 1));
                        })
                        .setNegativeButton("Cancel", null)
                        .show();
            });
        });
    }

    private void askThinking() {
        String cur = projectValue("thinking");
        String[] items = new String[AiThinking.LABELS.length + 1];
        items[0] = "Use the global setting (" + AiThinking.label(AiConfig.load(requireContext()).thinking) + ")";
        System.arraycopy(AiThinking.LABELS, 0, items, 1, AiThinking.LABELS.length);
        new MaterialAlertDialogBuilder(requireContext())
                .setTitle("Thinking for this project" + (cur.isEmpty() ? "" : " (now: " + AiThinking.label(cur) + ")"))
                .setItems(items, (d, which) -> setProjectValue("thinking", which == 0 ? "" : AiThinking.LEVELS[which - 1]))
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void askModelText() {
        EditText et = new EditText(requireContext());
        et.setHint("model id, empty = use the global one");
        et.setText(projectModel());
        et.setSingleLine(true);
        LinearLayout box = new LinearLayout(requireContext());
        box.setPadding(48, 16, 48, 0);
        box.addView(et, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        new MaterialAlertDialogBuilder(requireContext())
                .setTitle("Model for this project")
                .setMessage("Uses the provider and API key from AI settings.")
                .setView(box)
                .setPositiveButton("Save", (d, w) -> setProjectModel(et.getText().toString().trim()))
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void newChat() {
        if (running) return;
        new MaterialAlertDialogBuilder(requireContext())
                .setTitle("New chat")
                .setMessage("Clear this project's conversation? Files stay as they are.")
                .setPositiveButton("Clear", (d, w) -> {
                    messages.clear();
                    adapter.notifyDataSetChanged();
                    saveChat();
                    refreshHeader();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void convertDialog() {
        if (running) return;
        convertThen(null);
    }

    /** Asks, converts, then runs {@code after} (if any) on the UI thread. */
    private void convertThen(Runnable after) {
        if (running) return;
        new MaterialAlertDialogBuilder(requireContext())
                .setTitle("Make AI project?")
                .setMessage("The AI gets a starter app (MainActivity, layout, manifest) and owns all the code. "
                        + "When you tap Run, the AI's files are built INSTEAD of your blocks and the View editor.\n\n"
                        + "Your blocks and layouts are not deleted. \"Back to block project\" in the More menu restores them.")
                .setPositiveButton("Make AI project", (d, w) -> {
                    final Context ctx = requireContext().getApplicationContext();
                    executor.execute(() -> {
                        String err = null;
                        try {
                            project.convert(ctx);
                        } catch (Throwable t) {
                            err = String.valueOf(t.getMessage());
                            Diagnostics.error("AI Project", "Converting project " + scId + " failed", String.valueOf(t));
                        }
                        final String e = err;
                        ui.post(() -> {
                            if (!isAdded()) return;
                            if (e != null) {
                                Toast.makeText(requireContext(), "Failed: " + e, Toast.LENGTH_LONG).show();
                            } else {
                                notice("✅ This is now an AI project. Tell me what to build.");
                                saveChat();
                                if (getActivity() instanceof com.besome.sketch.design.DesignActivity) {
                                    ((com.besome.sketch.design.DesignActivity) getActivity()).applyAiMode(true);
                                }
                                if (after != null) after.run();
                            }
                            refreshHeader();
                        });
                    });
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void revertDialog() {
        if (running) return;
        new MaterialAlertDialogBuilder(requireContext())
                .setTitle("Back to block project?")
                .setMessage("Run will build your blocks again. The AI's files stay saved; making it an AI project again brings them back.")
                .setPositiveButton("Back to blocks", (d, w) -> {
                    project.revert();
                    notice("↩️ Back to a block project.");
                    saveChat();
                    if (getActivity() instanceof com.besome.sketch.design.DesignActivity) {
                        ((com.besome.sketch.design.DesignActivity) getActivity()).applyAiMode(false);
                    }
                    refreshHeader();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    // --------------------------------------------------------------- helpers

    private void scrollToBottom() {
        if (list != null && !messages.isEmpty()) list.scrollToPosition(messages.size() - 1);
    }

    private void copyAiLog() {
        try {
            java.io.File f = new java.io.File(project.undoDir().getParentFile(), "last_turn.log");
            if (!f.exists()) {
                Toast.makeText(requireContext(), "No log yet. Send the AI a task first.", Toast.LENGTH_LONG).show();
                return;
            }
            StringBuilder sb = new StringBuilder();
            try (java.io.BufferedReader br = new java.io.BufferedReader(new java.io.FileReader(f))) {
                String ln;
                while ((ln = br.readLine()) != null) sb.append(ln).append('\n');
            }
            String t = sb.toString();
            if (t.length() > 20000) t = t.substring(t.length() - 20000);
            copy("AI log", t);
        } catch (Exception e) {
            Toast.makeText(requireContext(), "Could not read the log: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private void copy(String label, String text) {
        ClipboardManager cm = (ClipboardManager) requireContext().getSystemService(Context.CLIPBOARD_SERVICE);
        cm.setPrimaryClip(ClipData.newPlainText(label, text));
        Toast.makeText(requireContext(), "Copied", Toast.LENGTH_SHORT).show();
    }

    /** Shows the model's visible reasoning in a small tappable box above the answer. */
    private void bindThinking(TextView box, AiMessage m) {
        if (m == null || m.thinking == null || m.thinking.trim().isEmpty()) {
            box.setVisibility(View.GONE);
            box.setOnClickListener(null);
            return;
        }
        box.setVisibility(View.VISIBLE);
        box.setTextColor(MaterialColors.getColor(box, R.attr.colorOnSurfaceVariant));
        String body = m.thinking.trim();
        StringBuilder sb = new StringBuilder("💭 ");
        sb.append(m.streaming ? "Thinking… " : "Thought ").append("(").append(m.thinkingChars).append(" chars)");
        if (m.streaming && m.thinkingChars > 8000 && (m.content == null || m.content.isEmpty())) {
            sb.append("  ⚠ long — if it goes in circles, tap Stop");
        }
        if (m.thinkingOpen || m.streaming) {
            box.setMaxLines(Integer.MAX_VALUE);
            sb.append("\n").append(body.length() > 1500 ? "…" + body.substring(body.length() - 1500) : body);
        } else {
            box.setMaxLines(1);
            sb.append(" · tap to read");
        }
        box.setText(sb.toString());
        box.setOnClickListener(v -> {
            m.thinkingOpen = !m.thinkingOpen;
            int i = messages.indexOf(m);
            if (i >= 0) adapter.notifyItemChanged(i);
        });
    }

    /** Tool-step lines: green ✓, red ✗, grey timing. */
    private CharSequence styleSteps(TextView tv, String summary) {
        android.text.SpannableStringBuilder out = new android.text.SpannableStringBuilder();
        int ok = MaterialColors.getColor(tv, R.attr.colorPrimary);
        int bad = MaterialColors.getColor(tv, R.attr.colorError);
        int dim = MaterialColors.getColor(tv, R.attr.colorOutline);
        for (String line : summary.split("\n")) {
            if (line.isEmpty()) continue;
            if (out.length() > 0) out.append('\n');
            int start = out.length();
            out.append(line);
            if (line.startsWith("✓") || line.startsWith("✗")) {
                int c = line.startsWith("✓") ? ok : bad;
                out.setSpan(new android.text.style.ForegroundColorSpan(c), start, start + 1, 0);
                out.setSpan(new android.text.style.StyleSpan(android.graphics.Typeface.BOLD), start, start + 1, 0);
                if (line.startsWith("✗")) out.setSpan(new android.text.style.ForegroundColorSpan(bad), start + 1, out.length(), 0);
            }
            int dot = line.lastIndexOf("  ·  ");
            if (dot > 0) out.setSpan(new android.text.style.ForegroundColorSpan(dim), start + dot, out.length(), 0);
        }
        return out;
    }

    private void showMessageMenu(int position) {
        if (position < 0 || position >= messages.size()) return;
        AiMessage m = messages.get(position);
        if (m.streaming || m.content == null) return;
        String[] opts = {"Copy message"};
        new MaterialAlertDialogBuilder(requireContext())
                .setItems(opts, (d, which) -> copy("AI message", m.isUser() ? m.content : AiToolParser.toDisplay(m.content)))
                .show();
    }

    /** Lets the Files dialog resolve a virtual path without exposing {@code resolve} publicly. */
    private static final class AiFileToolsAccess {
        private final AiWorkspace ws;

        AiFileToolsAccess(AiWorkspace ws) {
            this.ws = ws;
        }

        File resolve(String path) throws java.io.IOException {
            return AiFileTools.resolveFor(ws, path);
        }
    }

    // --------------------------------------------------------------- adapter

    private class Adapter extends RecyclerView.Adapter<Adapter.Holder> {

        class Holder extends RecyclerView.ViewHolder {
            final LinearLayout row;
            final MaterialCardView card;
            final TextView text;
            final TextView think;
            final MaterialButton action;

            Holder(View v) {
                super(v);
                row = v.findViewById(R.id.row);
                card = v.findViewById(R.id.card);
                text = v.findViewById(R.id.text);
                think = v.findViewById(R.id.think);
                action = v.findViewById(R.id.action_button);
            }
        }

        @Override
        public int getItemViewType(int position) {
            AiMessage m = messages.get(position);
            if (AiMessage.KIND_TOOL_RESULT.equals(m.kind)) return T_RESULT;
            if (AiMessage.KIND_CHANGES.equals(m.kind)) return T_CHANGES;
            return T_CHAT;
        }

        @NonNull
        @Override
        public Holder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            return new Holder(LayoutInflater.from(parent.getContext()).inflate(R.layout.item_ai_message, parent, false));
        }

        @Override
        public void onBindViewHolder(@NonNull Holder h, int position) {
            AiMessage m = messages.get(position);
            int type = getItemViewType(position);
            boolean user = type == T_CHAT && m.isUser();

            h.row.setGravity(user ? Gravity.END : Gravity.START);
            LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) h.card.getLayoutParams();
            int side = (int) (48 * h.itemView.getResources().getDisplayMetrics().density);
            lp.setMarginStart(user ? side : 0);
            lp.setMarginEnd(0);
            lp.width = user ? ViewGroup.LayoutParams.WRAP_CONTENT : ViewGroup.LayoutParams.MATCH_PARENT;
            h.card.setLayoutParams(lp);
            h.action.setVisibility(View.GONE);
            h.action.setOnClickListener(null);
            bindThinking(h.think, user ? null : m);

            int bg = user ? R.attr.colorPrimaryContainer : R.attr.colorSurfaceContainerHigh;
            int fg = user ? R.attr.colorOnPrimaryContainer : R.attr.colorOnSurface;
            h.text.setTextSize(14);

            if (type == T_RESULT) {
                bg = R.attr.colorSurfaceContainerLow;
                fg = R.attr.colorOnSurfaceVariant;
                h.text.setTextSize(12);
                h.text.setText(styleSteps(h.text, m.summary != null ? m.summary : "(tool results)"));
            } else if (type == T_CHANGES) {
                bg = R.attr.colorTertiaryContainer;
                fg = R.attr.colorOnTertiaryContainer;
                h.text.setText((m.undone ? "↩️ Undone — files restored:\n" : "📝 Files changed:\n") + m.content);
                if (!m.undone) {
                    h.action.setVisibility(View.VISIBLE);
                    h.action.setOnClickListener(x -> confirmUndo(m));
                }
            } else if (AiMessage.KIND_NOTICE.equals(m.kind)) {
                bg = R.attr.colorSurfaceContainerLow;
                fg = R.attr.colorOnSurfaceVariant;
                h.text.setText(m.content);
            } else if (user) {
                h.text.setText(m.content);
            } else if (m.streaming && (m.content == null || m.content.isEmpty())) {
                h.text.setText(m.thinking != null ? "Working it out…" : "Thinking…");
            } else {
                String shown = AiToolParser.toDisplay(m.content == null ? "" : m.content);
                markwon.setMarkdown(h.text, m.streaming ? shown + " ▍" : shown);
            }
            h.card.setCardBackgroundColor(MaterialColors.getColor(h.card, bg));
            h.text.setTextColor(MaterialColors.getColor(h.text, m.error ? R.attr.colorError : fg));

            View.OnLongClickListener menu = v -> {
                showMessageMenu(h.getBindingAdapterPosition());
                return true;
            };
            h.card.setOnLongClickListener(menu);
            h.text.setOnLongClickListener(menu);
        }

        @Override
        public int getItemCount() {
            return messages.size();
        }
    }
}
