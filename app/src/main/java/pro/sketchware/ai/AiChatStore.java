package pro.sketchware.ai;

import android.content.Context;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Reader;
import java.io.Writer;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** Saves a chat as JSON in the app's private files dir. */
public final class AiChatStore {

    private static final Gson GSON = new Gson();
    private static final Type LIST_TYPE = new TypeToken<ArrayList<AiMessage>>() {}.getType();

    /** Text for the next AI tab that opens (set by Diagnostics → "Ask AI"). Consumed once. */
    public static volatile String pendingPrefill;

    private AiChatStore() {
    }

    public static List<AiMessage> load(File f) {
        if (!f.exists()) return new ArrayList<>();
        try (Reader r = new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8)) {
            List<AiMessage> list = GSON.fromJson(r, LIST_TYPE);
            return list != null ? list : new ArrayList<>();
        } catch (Exception e) {
            return new ArrayList<>();
        }
    }

    public static void save(File f, List<AiMessage> messages) {
        File parent = f.getParentFile();
        if (parent != null && !parent.exists()) parent.mkdirs();
        File tmp = new File(f.getPath() + ".tmp");
        try (Writer w = new OutputStreamWriter(new FileOutputStream(tmp), StandardCharsets.UTF_8)) {
            GSON.toJson(messages, LIST_TYPE, w);
        } catch (Exception e) {
            return;
        }
        if (!tmp.renameTo(f)) {
            f.delete();
            tmp.renameTo(f);
        }
    }

    private static File file(Context context, String chatId) {
        File dir = new File(context.getFilesDir(), "ai_chats");
        if (!dir.exists()) dir.mkdirs();
        return new File(dir, chatId + ".json");
    }

    public static List<AiMessage> load(Context context, String chatId) {
        File f = file(context, chatId);
        if (!f.exists()) return new ArrayList<>();
        try (Reader r = new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8)) {
            List<AiMessage> list = GSON.fromJson(r, LIST_TYPE);
            return list != null ? list : new ArrayList<>();
        } catch (Exception e) {
            return new ArrayList<>();
        }
    }

    public static void save(Context context, String chatId, List<AiMessage> messages) {
        File f = file(context, chatId);
        File tmp = new File(f.getPath() + ".tmp");
        try (Writer w = new OutputStreamWriter(new FileOutputStream(tmp), StandardCharsets.UTF_8)) {
            GSON.toJson(messages, LIST_TYPE, w);
        } catch (Exception e) {
            return;
        }
        // atomic-ish replace so a crash mid-write never wipes the chat
        if (!tmp.renameTo(f)) {
            f.delete();
            tmp.renameTo(f);
        }
    }

    public static void clear(Context context, String chatId) {
        file(context, chatId).delete();
    }
}
