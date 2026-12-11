package pro.sketchware.ai;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.Toolbar;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.card.MaterialCardView;
import com.google.android.material.color.MaterialColors;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import io.noties.markwon.Markwon;
import pro.sketchware.R;
import pro.sketchware.diagnostics.Diagnostics;

/** General AI chat (Phase 2). Per-project chats with file tools come in Phase 3. */
public class AiChatActivity extends AppCompatActivity {

    public static final String EXTRA_CHAT_ID = "chat_id";
    /** Text to put in the input box (e.g. an error report from Diagnostics). */
    public static final String EXTRA_PREFILL = "prefill";
    private static final Pattern CODE_BLOCK = Pattern.compile("```[^\\n]*\\n([\\s\\S]*?)```");
    private static final long UI_THROTTLE_MS = 80;

    private final List<AiMessage> messages = new ArrayList<>();
    private final AiClient client = new AiClient();
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Handler ui = new Handler(Looper.getMainLooper());

    private String chatId;
    private AiConfig config;
    private Markwon markwon;
    private Adapter adapter;
    private RecyclerView list;
    private TextView emptyView;
    private TextView input;
    private MaterialButton sendButton;
    private Toolbar toolbar;

    private boolean streaming;
    private final StringBuilder streamBuffer = new StringBuilder();
    private boolean refreshScheduled;
    private final Runnable refreshStreaming = this::flushStream;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_ai_chat);

        chatId = getIntent().getStringExtra(EXTRA_CHAT_ID);
        if (chatId == null) chatId = "global";

        toolbar = findViewById(R.id.toolbar);
        setSupportActionBar(toolbar);
        if (getSupportActionBar() != null) {
            getSupportActionBar().setTitle("AI Chat");
            getSupportActionBar().setDisplayHomeAsUpEnabled(true);
        }
        toolbar.setNavigationOnClickListener(v -> finish());

        markwon = Markwon.create(this);
        list = findViewById(R.id.messages);
        emptyView = findViewById(R.id.empty_view);
        input = findViewById(R.id.input);
        sendButton = findViewById(R.id.send_button);

        LinearLayoutManager lm = new LinearLayoutManager(this);
        lm.setStackFromEnd(true);
        list.setLayoutManager(lm);
        adapter = new Adapter();
        list.setAdapter(adapter);

        messages.addAll(AiChatStore.load(this, chatId));
        adapter.notifyDataSetChanged();
        updateEmpty();
        scrollToBottom();

        String prefill = getIntent().getStringExtra(EXTRA_PREFILL);
        if (prefill != null && savedInstanceState == null) input.setText(prefill);

        sendButton.setOnClickListener(v -> {
            if (streaming) {
                client.cancel();
            } else {
                send();
            }
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        config = AiConfig.load(this); // may have changed in settings
        updateSubtitle();
    }

    @Override
    protected void onDestroy() {
        client.cancel();
        executor.shutdownNow();
        ui.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    @Override
    public boolean onCreateOptionsMenu(Menu menu) {
        getMenuInflater().inflate(R.menu.menu_ai_chat, menu);
        return true;
    }

    @Override
    public boolean onOptionsItemSelected(@NonNull MenuItem item) {
        int id = item.getItemId();
        if (id == R.id.action_ai_settings) {
            startActivity(new Intent(this, AiSettingsActivity.class));
            return true;
        } else if (id == R.id.action_ai_new_chat) {
            if (streaming) return true;
            new MaterialAlertDialogBuilder(this)
                    .setTitle("New chat")
                    .setMessage("Clear this conversation?")
                    .setPositiveButton("Clear", (d, w) -> {
                        messages.clear();
                        AiChatStore.clear(this, chatId);
                        adapter.notifyDataSetChanged();
                        updateEmpty();
                    })
                    .setNegativeButton("Cancel", null)
                    .show();
            return true;
        }
        return super.onOptionsItemSelected(item);
    }

    // ------------------------------------------------------------------ send

    private void send() {
        String text = input.getText().toString().trim();
        if (text.isEmpty()) return;
        if (config == null || !config.isReady()) {
            new MaterialAlertDialogBuilder(this)
                    .setTitle("AI not set up")
                    .setMessage("Add your API key, base URL and model first.")
                    .setPositiveButton("Open settings", (d, w) ->
                            startActivity(new Intent(this, AiSettingsActivity.class)))
                    .setNegativeButton("Cancel", null)
                    .show();
            return;
        }

        input.setText("");
        messages.add(new AiMessage(AiMessage.USER, text));
        List<AiMessage> history = new ArrayList<>(messages); // snapshot for the request

        AiMessage reply = new AiMessage(AiMessage.ASSISTANT, "");
        reply.streaming = true;
        messages.add(reply);
        adapter.notifyItemRangeInserted(messages.size() - 2, 2);
        updateEmpty();
        scrollToBottom();
        AiChatStore.save(this, chatId, messages.subList(0, messages.size() - 1));

        synchronized (streamBuffer) {
            streamBuffer.setLength(0);
        }
        setStreaming(true);
        final AiConfig cfg = config;

        executor.execute(() -> client.chat(cfg, history, new AiClient.StreamListener() {
            @Override
            public void onDelta(String t) {
                synchronized (streamBuffer) {
                    streamBuffer.append(t);
                }
                ui.post(() -> {
                    if (!refreshScheduled) {
                        refreshScheduled = true;
                        ui.postDelayed(refreshStreaming, UI_THROTTLE_MS);
                    }
                });
            }

            @Override
            public void onDone(int inTok, int outTok) {
                ui.post(() -> finishReply(reply, null, inTok, outTok));
            }

            @Override
            public void onError(String message) {
                ui.post(() -> finishReply(reply, message, 0, 0));
            }
        }));
    }

    private void flushStream() {
        refreshScheduled = false;
        if (messages.isEmpty()) return;
        AiMessage last = messages.get(messages.size() - 1);
        if (!last.streaming) return;
        synchronized (streamBuffer) {
            last.content = streamBuffer.toString();
        }
        adapter.notifyItemChanged(messages.size() - 1);
        scrollToBottom();
    }

    private void finishReply(AiMessage reply, String error, int inTok, int outTok) {
        if (isDestroyed()) return;
        ui.removeCallbacks(refreshStreaming);
        refreshScheduled = false;
        reply.streaming = false;
        synchronized (streamBuffer) {
            reply.content = streamBuffer.toString();
        }
        if (error != null) {
            Diagnostics.error("AI Chat", "AI request failed (" + (config != null ? config.provider.label + ", " + config.model : "?") + ")", error);
            reply.error = true;
            reply.content = (reply.content.isEmpty() ? "" : reply.content + "\n\n") + "⚠️ " + error;
        } else if (reply.content.isEmpty()) {
            reply.content = "(stopped)";
            reply.error = true;
        }
        int idx = messages.indexOf(reply);
        if (idx >= 0) adapter.notifyItemChanged(idx);
        setStreaming(false);
        addUsage(inTok, outTok);
        AiChatStore.save(this, chatId, messages);
        scrollToBottom();
    }

    private void setStreaming(boolean s) {
        streaming = s;
        sendButton.setIconResource(s ? R.drawable.ic_mtrl_stop : R.drawable.ic_ai_send);
        sendButton.setContentDescription(s ? "Stop" : "Send");
    }

    // ----------------------------------------------------------------- usage

    private void addUsage(int in, int out) {
        if (in == 0 && out == 0) return;
        SharedPreferences sp = getSharedPreferences("ai_usage", MODE_PRIVATE);
        sp.edit()
                .putLong("in", sp.getLong("in", 0) + in)
                .putLong("out", sp.getLong("out", 0) + out)
                .apply();
        updateSubtitle();
    }

    private void updateSubtitle() {
        if (getSupportActionBar() == null) return;
        if (config == null || !config.isReady()) {
            getSupportActionBar().setSubtitle("Not set up — tap ⚙");
            return;
        }
        SharedPreferences sp = getSharedPreferences("ai_usage", MODE_PRIVATE);
        getSupportActionBar().setSubtitle(config.model + " · " + fmt(sp.getLong("in", 0))
                + " in / " + fmt(sp.getLong("out", 0)) + " out");
    }

    private static String fmt(long n) {
        if (n >= 1_000_000) return String.format(Locale.US, "%.1fM", n / 1_000_000f);
        if (n >= 1_000) return String.format(Locale.US, "%.1fk", n / 1_000f);
        return String.valueOf(n);
    }

    // --------------------------------------------------------------- helpers

    private void updateEmpty() {
        emptyView.setVisibility(messages.isEmpty() ? View.VISIBLE : View.GONE);
    }

    private void scrollToBottom() {
        if (!messages.isEmpty()) list.scrollToPosition(messages.size() - 1);
    }

    private void copy(String label, String text) {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        cm.setPrimaryClip(ClipData.newPlainText(label, text));
        Toast.makeText(this, "Copied", Toast.LENGTH_SHORT).show();
    }

    private static String extractCode(String content) {
        StringBuilder sb = new StringBuilder();
        Matcher m = CODE_BLOCK.matcher(content);
        while (m.find()) {
            if (sb.length() > 0) sb.append("\n\n");
            sb.append(m.group(1).replaceAll("\\s+$", ""));
        }
        return sb.toString();
    }

    private void showMessageMenu(int position) {
        if (position < 0 || position >= messages.size()) return;
        AiMessage m = messages.get(position);
        if (m.streaming) return;
        String code = extractCode(m.content);
        List<String> options = new ArrayList<>();
        options.add("Copy message");
        if (!code.isEmpty()) options.add("Copy code only");
        if (m.isUser()) options.add("Edit & resend");
        options.add("Delete");

        new MaterialAlertDialogBuilder(this)
                .setItems(options.toArray(new String[0]), (d, which) -> {
                    String opt = options.get(which);
                    switch (opt) {
                        case "Copy message":
                            copy("AI message", m.content);
                            break;
                        case "Copy code only":
                            copy("AI code", code);
                            break;
                        case "Edit & resend":
                            if (streaming) return;
                            input.setText(m.content);
                            // drop this message and everything after it
                            int from = messages.indexOf(m);
                            if (from >= 0) {
                                int count = messages.size() - from;
                                messages.subList(from, messages.size()).clear();
                                adapter.notifyItemRangeRemoved(from, count);
                                AiChatStore.save(this, chatId, messages);
                                updateEmpty();
                            }
                            break;
                        case "Delete":
                            int idx = messages.indexOf(m);
                            if (idx >= 0) {
                                messages.remove(idx);
                                adapter.notifyItemRemoved(idx);
                                AiChatStore.save(this, chatId, messages);
                                updateEmpty();
                            }
                            break;
                    }
                })
                .show();
    }

    // --------------------------------------------------------------- adapter

    private class Adapter extends RecyclerView.Adapter<Adapter.Holder> {

        class Holder extends RecyclerView.ViewHolder {
            final LinearLayout row;
            final MaterialCardView card;
            final TextView text;

            Holder(View v) {
                super(v);
                row = v.findViewById(R.id.row);
                card = v.findViewById(R.id.card);
                text = v.findViewById(R.id.text);
            }
        }

        @NonNull
        @Override
        public Holder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            View v = LayoutInflater.from(parent.getContext()).inflate(R.layout.item_ai_message, parent, false);
            return new Holder(v);
        }

        @Override
        public void onBindViewHolder(@NonNull Holder h, int position) {
            AiMessage m = messages.get(position);
            boolean user = m.isUser();

            h.row.setGravity(user ? Gravity.END : Gravity.START);
            LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) h.card.getLayoutParams();
            int side = (int) (48 * h.itemView.getResources().getDisplayMetrics().density);
            lp.setMarginStart(user ? side : 0);
            lp.setMarginEnd(0);
            lp.width = user ? ViewGroup.LayoutParams.WRAP_CONTENT : ViewGroup.LayoutParams.MATCH_PARENT;
            h.card.setLayoutParams(lp);

            h.card.setCardBackgroundColor(MaterialColors.getColor(h.card,
                    user ? R.attr.colorPrimaryContainer : R.attr.colorSurfaceContainerHigh));
            h.text.setTextColor(MaterialColors.getColor(h.text,
                    m.error ? R.attr.colorError : (user ? R.attr.colorOnPrimaryContainer : R.attr.colorOnSurface)));

            if (user) {
                h.text.setText(m.content);
            } else if (m.streaming && m.content.isEmpty()) {
                h.text.setText("Thinking…");
            } else {
                markwon.setMarkdown(h.text, m.streaming ? m.content + " ▍" : m.content);
            }

            View.OnLongClickListener menu = v -> {
                showMessageMenu(h.getBindingAdapterPosition());
                return true;
            };
            h.card.setOnLongClickListener(menu);
            h.text.setOnLongClickListener(menu); // Markwon makes the TextView eat touches
        }

        @Override
        public int getItemCount() {
            return messages.size();
        }
    }
}
