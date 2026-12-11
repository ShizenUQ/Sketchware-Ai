package pro.sketchware.diagnostics;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Bundle;
import android.util.Log;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.io.Reader;
import java.io.StringWriter;
import java.io.Writer;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

import pro.sketchware.BuildConfig;
import pro.sketchware.ai.AiConfig;

/**
 * Local error log for Sketchware AI itself.
 * <p>
 * Usage from any feature:
 * <pre>
 *   Diagnostics.error("AI Chat", "Request failed", throwable);
 *   Diagnostics.error("AI Files", "Couldn't write MainActivity.java", detailString);
 * </pre>
 * Crashes are recorded automatically by {@link #recordCrash} (called from SketchApplication).
 * Everything stays on the device. API keys and storage paths are scrubbed from reports.
 */
public final class Diagnostics {

    public static final String CRASH = "CRASH";
    public static final String ERROR = "ERROR";
    public static final String WARNING = "WARNING";
    public static final String BUILD = "BUILD";

    private static final String TAG = "Diagnostics";
    private static final int MAX_ENTRIES = 200;
    private static final int MAX_DETAIL = 20_000;
    private static final Gson GSON = new Gson();
    private static final Type LIST_TYPE = new TypeToken<ArrayList<Entry>>() {}.getType();
    private static final Object LOCK = new Object();

    private static Context appContext;
    private static volatile String currentScreen = "Startup";

    public static class Entry {
        public long time;
        public String type;
        public String feature;
        public String message;
        public String detail;
        public String screen;
        public String thread;
        public String appVersion;
        public String android;
        public String device;
    }

    private Diagnostics() {
    }

    /** Call once from Application.onCreate. Tracks the visible screen so crashes say where they happened. */
    public static void init(Application app) {
        appContext = app.getApplicationContext();
        app.registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
            @Override
            public void onActivityResumed(Activity activity) {
                currentScreen = activity.getClass().getName();
            }

            @Override
            public void onActivityCreated(Activity a, Bundle b) {
            }

            @Override
            public void onActivityStarted(Activity a) {
            }

            @Override
            public void onActivityPaused(Activity a) {
            }

            @Override
            public void onActivityStopped(Activity a) {
            }

            @Override
            public void onActivitySaveInstanceState(Activity a, Bundle b) {
            }

            @Override
            public void onActivityDestroyed(Activity a) {
            }
        });
    }

    // ------------------------------------------------------------- logging API

    public static void error(String feature, String message, Throwable t) {
        log(ERROR, feature, message, t == null ? null : stackTrace(t));
    }

    public static void error(String feature, String message, String detail) {
        log(ERROR, feature, message, detail);
    }

    public static void warn(String feature, String message, String detail) {
        log(WARNING, feature, message, detail);
    }

    public static void build(String feature, String message, String detail) {
        log(BUILD, feature, message, detail);
    }

    public static void log(String type, String feature, String message, String detail) {
        Log.w(TAG, "[" + type + "] " + feature + ": " + message);
        Context ctx = appContext;
        if (ctx == null) return;
        try {
            add(ctx, newEntry(type, feature, message, detail, Thread.currentThread().getName()));
        } catch (Throwable ignored) {
            // diagnostics must never crash the app
        }
    }

    /** Called from the uncaught exception handler. Writes synchronously, never throws. */
    public static void recordCrash(Context context, Thread thread, Throwable throwable) {
        try {
            Context ctx = appContext != null ? appContext : context.getApplicationContext();
            String msg = throwable.getClass().getSimpleName()
                    + (throwable.getMessage() != null ? ": " + throwable.getMessage() : "");
            Entry e = newEntry(CRASH, featureOf(currentScreen), msg, stackTrace(throwable), thread.getName());
            add(ctx, e);
            ctx.getSharedPreferences("diagnostics", Context.MODE_PRIVATE).edit()
                    .putLong("unseen_crash", e.time).commit();
        } catch (Throwable ignored) {
        }
    }

    // ------------------------------------------------------------ crash notice

    /** Shows "crashed last time" once, on the next launch. Call from the main screen's onResume. */
    public static void showCrashNoticeIfNeeded(Activity activity) {
        try {
            SharedPreferences sp = activity.getSharedPreferences("diagnostics", Context.MODE_PRIVATE);
            long t = sp.getLong("unseen_crash", 0);
            if (t == 0) return;
            sp.edit().remove("unseen_crash").apply();
            Entry crash = null;
            for (Entry e : load(activity)) if (e.time == t) crash = e;
            if (crash == null) return;
            new MaterialAlertDialogBuilder(activity)
                    .setTitle("Sketchware AI crashed last time")
                    .setMessage(crash.feature + "\n\n" + crash.message + "\n\nSaved in Diagnostics.")
                    .setPositiveButton("View", (d, w) ->
                            activity.startActivity(new Intent(activity, DiagnosticsActivity.class)))
                    .setNegativeButton("Dismiss", null)
                    .show();
        } catch (Throwable ignored) {
        }
    }

    // ----------------------------------------------------------------- storage

    private static File file(Context ctx) {
        File dir = new File(ctx.getFilesDir(), "diagnostics");
        if (!dir.exists()) dir.mkdirs();
        return new File(dir, "log.json");
    }

    public static List<Entry> load(Context ctx) {
        synchronized (LOCK) {
            File f = file(ctx);
            if (!f.exists()) return new ArrayList<>();
            try (Reader r = new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8)) {
                List<Entry> list = GSON.fromJson(r, LIST_TYPE);
                return list != null ? list : new ArrayList<>();
            } catch (Throwable t) {
                return new ArrayList<>();
            }
        }
    }

    private static void add(Context ctx, Entry e) throws Exception {
        synchronized (LOCK) {
            List<Entry> list = load(ctx);
            list.add(0, e); // newest first
            while (list.size() > MAX_ENTRIES) list.remove(list.size() - 1);
            write(ctx, list);
        }
    }

    public static void delete(Context ctx, long time) {
        synchronized (LOCK) {
            List<Entry> list = load(ctx);
            for (int i = list.size() - 1; i >= 0; i--) if (list.get(i).time == time) list.remove(i);
            try {
                write(ctx, list);
            } catch (Exception ignored) {
            }
        }
    }

    public static void clear(Context ctx) {
        synchronized (LOCK) {
            file(ctx).delete();
        }
    }

    private static void write(Context ctx, List<Entry> list) throws Exception {
        File f = file(ctx);
        File tmp = new File(f.getPath() + ".tmp");
        try (Writer w = new OutputStreamWriter(new FileOutputStream(tmp), StandardCharsets.UTF_8)) {
            GSON.toJson(list, LIST_TYPE, w);
        }
        if (!tmp.renameTo(f)) {
            f.delete();
            tmp.renameTo(f);
        }
    }

    // ----------------------------------------------------------------- reports

    /** Plain-text report, safe to paste anywhere. */
    public static String report(Context ctx, Entry e) {
        String text = "Sketchware AI diagnostic report\n"
                + "Type: " + e.type + "\n"
                + "Feature: " + e.feature + "\n"
                + "Time: " + formatTime(e.time) + "\n"
                + "Screen: " + e.screen + "\n"
                + "Thread: " + e.thread + "\n"
                + "App: " + e.appVersion + "\n"
                + "Android: " + e.android + " · " + e.device + "\n"
                + "\nMessage:\n" + e.message + "\n"
                + (e.detail != null && !e.detail.isEmpty() ? "\nDetails:\n" + e.detail + "\n" : "");
        return scrub(ctx, text);
    }

    public static String scrub(Context ctx, String text) {
        if (text == null) return "";
        try {
            String key = AiConfig.load(ctx).apiKey;
            if (key != null && key.length() >= 6) text = text.replace(key, "<API_KEY>");
        } catch (Throwable ignored) {
        }
        text = text.replaceAll("(?i)(bearer\\s+)[A-Za-z0-9._\\-]{8,}", "$1<API_KEY>");
        text = text.replaceAll("sk-[A-Za-z0-9_\\-]{16,}", "<API_KEY>");
        text = text.replaceAll("AIza[0-9A-Za-z_\\-]{20,}", "<API_KEY>");
        text = text.replace("/storage/emulated/0/", "<storage>/");
        text = text.replaceAll("/data/(user/\\d+|data)/[A-Za-z0-9._]+/", "<app-data>/");
        return text;
    }

    public static String formatTime(long t) {
        return new SimpleDateFormat("MMM d, HH:mm:ss", Locale.US).format(new Date(t));
    }

    // ----------------------------------------------------------------- helpers

    private static Entry newEntry(String type, String feature, String message, String detail, String thread) {
        Entry e = new Entry();
        e.time = System.currentTimeMillis();
        e.type = type;
        e.feature = feature == null ? "Unknown" : feature;
        e.message = message == null ? "" : message;
        if (detail != null && detail.length() > MAX_DETAIL) {
            detail = detail.substring(0, MAX_DETAIL) + "\n… (cut, " + detail.length() + " chars total)";
        }
        e.detail = detail;
        e.screen = shortName(currentScreen);
        e.thread = thread;
        e.appVersion = BuildConfig.VERSION_NAME + " (" + BuildConfig.GIT_HASH.substring(0, Math.min(7, BuildConfig.GIT_HASH.length())) + ")";
        e.android = Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + ")";
        e.device = Build.MANUFACTURER + " " + Build.MODEL;
        return e;
    }

    private static String stackTrace(Throwable t) {
        StringWriter sw = new StringWriter();
        t.printStackTrace(new PrintWriter(sw));
        return sw.toString();
    }

    private static String shortName(String cls) {
        if (cls == null) return "?";
        int dot = cls.lastIndexOf('.');
        return dot >= 0 ? cls.substring(dot + 1) : cls;
    }

    /** Maps the screen that was open to a feature name. */
    static String featureOf(String screenClass) {
        if (screenClass == null) return "Unknown";
        if (screenClass.startsWith("pro.sketchware.ai.AiChat")) return "AI Chat";
        if (screenClass.startsWith("pro.sketchware.ai.AiSettings")) return "AI Settings";
        if (screenClass.startsWith("pro.sketchware.ai.")) return "AI";
        if (screenClass.startsWith("pro.sketchware.diagnostics.")) return "Diagnostics";
        if (screenClass.contains("DesignActivity")) return "Project editor";
        if (screenClass.contains("LogicEditor")) return "Logic editor";
        if (screenClass.contains("MainActivity")) return "Main screen";
        return "Screen: " + shortName(screenClass);
    }
}
