package pro.sketchware.ai;

import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.EditText;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.Toolbar;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.color.MaterialColors;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.textfield.MaterialAutoCompleteTextView;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import pro.sketchware.R;
import pro.sketchware.diagnostics.Diagnostics;

/** Provider + API key + model. Paste the key and the model list loads by itself. */
public class AiSettingsActivity extends AppCompatActivity {

    private static final String CUSTOM = "Custom (OpenAI-compatible URL)";
    private static final long KEY_DEBOUNCE_MS = 700;

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final AiClient client = new AiClient();
    private final Handler ui = new Handler(Looper.getMainLooper());

    private MaterialAutoCompleteTextView providerInput, modelInput;
    private MaterialAutoCompleteTextView thinkingInput;
    private String thinking = AiThinking.LOW;
    private EditText baseUrlInput, apiKeyInput, maxTokensInput, systemPromptInput;
    private TextView keyStatus;
    private MaterialButton testButton, advancedToggle;
    private View advancedBox;

    private AiConfig.Provider provider = AiConfig.Provider.OPENAI;
    private String[] presetLabels;
    private int fetchGeneration;

    private final Runnable debouncedFetch = () -> fetchModels(false);

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_ai_settings);

        Toolbar toolbar = findViewById(R.id.toolbar);
        setSupportActionBar(toolbar);
        if (getSupportActionBar() != null) {
            getSupportActionBar().setTitle("AI settings");
            getSupportActionBar().setDisplayHomeAsUpEnabled(true);
        }
        toolbar.setNavigationOnClickListener(v -> finish());

        providerInput = findViewById(R.id.provider_input);
        modelInput = findViewById(R.id.model_input);
        baseUrlInput = findViewById(R.id.base_url_input);
        apiKeyInput = findViewById(R.id.api_key_input);
        maxTokensInput = findViewById(R.id.max_tokens_input);
        thinkingInput = findViewById(R.id.thinking_input);
        systemPromptInput = findViewById(R.id.system_prompt_input);
        keyStatus = findViewById(R.id.key_status);
        testButton = findViewById(R.id.test_button);
        advancedToggle = findViewById(R.id.advanced_toggle);
        advancedBox = findViewById(R.id.advanced_box);

        presetLabels = new String[AiConfig.PRESETS.length + 1];
        for (int i = 0; i < AiConfig.PRESETS.length; i++) presetLabels[i] = AiConfig.PRESETS[i][0];
        presetLabels[presetLabels.length - 1] = CUSTOM;
        providerInput.setSimpleItems(presetLabels);
        providerInput.setOnItemClickListener((parent, view, pos, id) -> onProviderPicked(pos));

        AiConfig cfg = AiConfig.load(this);
        provider = cfg.provider;
        baseUrlInput.setText(cfg.baseUrl);
        apiKeyInput.setText(cfg.apiKey);
        modelInput.setText(cfg.model, false);
        thinking = AiThinking.normalize(cfg.thinking);
        thinkingInput.setSimpleItems(AiThinking.LABELS);
        thinkingInput.setText(AiThinking.label(thinking), false);
        thinkingInput.setOnItemClickListener((parent, view, pos, id) -> thinking = AiThinking.LEVELS[pos]);
        maxTokensInput.setText(String.valueOf(cfg.maxTokens));
        String sp = cfg.systemPrompt == null ? "" : cfg.systemPrompt;
        systemPromptInput.setText(sp.trim().equals(AiConfig.DEFAULT_SYSTEM_PROMPT.trim()) ? "" : sp);
        providerInput.setText(presetLabels[presetIndex(cfg.provider, cfg.baseUrl)], false);
        setStatus(cfg.apiKey.isEmpty() ? "Pick a provider and paste your API key" : "", 0);

        advancedToggle.setOnClickListener(v -> {
            boolean show = advancedBox.getVisibility() != View.VISIBLE;
            advancedBox.setVisibility(show ? View.VISIBLE : View.GONE);
            advancedToggle.setText(show ? "Advanced ▴" : "Advanced ▾");
        });

        apiKeyInput.addTextChangedListener(new SimpleWatcher() {
            @Override
            public void afterTextChanged(Editable s) {
                ui.removeCallbacks(debouncedFetch);
                if (s.toString().trim().length() >= 8) ui.postDelayed(debouncedFetch, KEY_DEBOUNCE_MS);
                else setStatus("", 0);
            }
        });
        baseUrlInput.addTextChangedListener(new SimpleWatcher() {
            @Override
            public void afterTextChanged(Editable s) {
                if (baseUrlInput.hasFocus()) {
                    ui.removeCallbacks(debouncedFetch);
                    ui.postDelayed(debouncedFetch, KEY_DEBOUNCE_MS * 2);
                }
            }
        });

        findViewById(R.id.reset_prompt_button).setOnClickListener(v -> systemPromptInput.setText(""));
        testButton.setOnClickListener(v -> test());
        findViewById(R.id.save_button).setOnClickListener(v -> save());

        // opening the screen with a saved key: load the list so the dropdown is full
        if (!cfg.apiKey.isEmpty()) fetchModels(true);
    }

    @Override
    protected void onDestroy() {
        ui.removeCallbacksAndMessages(null);
        client.cancel();
        executor.shutdownNow();
        super.onDestroy();
    }

    private abstract static class SimpleWatcher implements TextWatcher {
        @Override
        public void beforeTextChanged(CharSequence s, int a, int b, int c) {
        }

        @Override
        public void onTextChanged(CharSequence s, int a, int b, int c) {
        }
    }

    // -------------------------------------------------------------- provider

    private static int presetIndex(AiConfig.Provider p, String baseUrl) {
        String url = baseUrl == null ? "" : baseUrl.trim().replaceAll("/+$", "");
        for (int i = 0; i < AiConfig.PRESETS.length; i++) {
            if (AiConfig.PRESETS[i][1].equals(p.name()) && AiConfig.PRESETS[i][2].equals(url)) return i;
        }
        return AiConfig.PRESETS.length; // custom
    }

    private void onProviderPicked(int pos) {
        boolean custom = pos >= AiConfig.PRESETS.length;
        if (custom) {
            provider = AiConfig.Provider.OPENAI;
            advancedBox.setVisibility(View.VISIBLE);
            advancedToggle.setText("Advanced ▴");
            baseUrlInput.setText("");
            baseUrlInput.requestFocus();
            setStatus("Enter the base URL (ends with /v1), then your key", 0);
        } else {
            String[] p = AiConfig.PRESETS[pos];
            provider = AiConfig.Provider.fromName(p[1]);
            baseUrlInput.setText(p[2]);
        }
        modelInput.setText("", false);
        modelInput.setAdapter(null);
        if (!custom) {
            if (apiKeyInput.getText().toString().trim().isEmpty()) {
                setStatus("Paste your API key", 0);
                apiKeyInput.requestFocus();
            } else {
                fetchModels(false);
            }
        }
    }

    // ------------------------------------------------------------ form <-> cfg

    private AiConfig readForm() {
        AiConfig c = new AiConfig();
        c.provider = provider;
        c.baseUrl = baseUrlInput.getText().toString().trim();
        c.apiKey = apiKeyInput.getText().toString().trim();
        c.model = modelInput.getText().toString().trim();
        c.thinking = thinking;
        String sp = systemPromptInput.getText().toString();
        c.systemPrompt = sp.trim().isEmpty() ? AiConfig.DEFAULT_SYSTEM_PROMPT : sp;
        try {
            c.maxTokens = Math.max(256, Integer.parseInt(maxTokensInput.getText().toString().trim()));
        } catch (NumberFormatException e) {
            c.maxTokens = 8192;
        }
        return c;
    }

    private void save() {
        AiConfig c = readForm();
        if (c.apiKey.isEmpty()) {
            Toast.makeText(this, "Paste your API key first", Toast.LENGTH_SHORT).show();
            return;
        }
        if (c.baseUrl.isEmpty()) {
            Toast.makeText(this, "Base URL is empty (see Advanced)", Toast.LENGTH_SHORT).show();
            return;
        }
        if (c.model.isEmpty()) {
            Toast.makeText(this, "Pick a model", Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            c.save(this);
            Toast.makeText(this, "Saved", Toast.LENGTH_SHORT).show();
            finish();
        } catch (Exception e) {
            Diagnostics.error("AI Settings", "Saving settings failed", e);
            new MaterialAlertDialogBuilder(this)
                    .setTitle("Couldn't save")
                    .setMessage(e.toString())
                    .setPositiveButton("OK", null)
                    .show();
        }
    }

    // ----------------------------------------------------------- model fetch

    /** kind: 1 = good (primary color), -1 = problem (error color), 0 = neutral. */
    private void setStatus(String text, int kind) {
        keyStatus.setText(text);
        int attr = kind > 0 ? R.attr.colorPrimary : kind < 0 ? R.attr.colorError : R.attr.colorOnSurfaceVariant;
        keyStatus.setTextColor(MaterialColors.getColor(keyStatus, attr));
    }

    /** Checks the key by loading the model list. quiet = leave the status line alone while loading. */
    private void fetchModels(boolean quiet) {
        final AiConfig c = readForm();
        if (c.apiKey.isEmpty() || c.baseUrl.isEmpty()) return;
        final int gen = ++fetchGeneration;
        if (!quiet) setStatus("Checking key…", 0);
        executor.execute(() -> {
            List<String> result = null;
            String error = null;
            try {
                result = client.listModels(c);
            } catch (Exception e) {
                error = e.getMessage() != null ? e.getMessage() : e.toString();
                Diagnostics.warn("AI Settings", "Fetching models failed (" + c.provider.label + "): " + AiModels.shortError(error), error);
            }
            final List<String> list = result;
            final String err = error;
            ui.post(() -> {
                if (isDestroyed() || gen != fetchGeneration) return; // a newer request replaced this one
                if (err != null) {
                    setStatus("✗ " + AiModels.shortError(err) + " (you can still type a model name)", -1);
                    return;
                }
                if (list == null || list.isEmpty()) {
                    setStatus("Key accepted, but the API lists no models. Type the model name.", 0);
                    return;
                }
                final List<String> shown = AiModels.recommendedFirst(AiModels.chatModels(list));
                modelInput.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_list_item_1, shown));
                String current = modelInput.getText().toString().trim();
                if (current.isEmpty()) {
                    String pick = AiModels.pickDefault(shown);
                    if (pick != null) modelInput.setText(pick, false);
                }
                setStatus("✓ Key works · " + shown.size() + " chat models (first one is recommended)", 1);
            });
        });
    }

    // ------------------------------------------------------------------ test

    private void test() {
        AiConfig c = readForm();
        if (!c.isReady()) {
            Toast.makeText(this, "Fill key and model first", Toast.LENGTH_SHORT).show();
            return;
        }
        c.systemPrompt = "";
        c.maxTokens = 512;
        testButton.setEnabled(false);
        testButton.setText("Testing…");
        List<AiMessage> msgs = new ArrayList<>();
        msgs.add(new AiMessage(AiMessage.USER, "Reply with exactly one word: OK"));
        StringBuilder reply = new StringBuilder();
        executor.execute(() -> client.chat(c, msgs, new AiClient.StreamListener() {
            @Override
            public void onDelta(String text) {
                reply.append(text);
            }

            @Override
            public void onDone(int in, int out) {
                show("✅ Connected", "Model replied: " + reply.toString().trim() + "\n\nDon't forget to tap Save.");
            }

            @Override
            public void onError(String message) {
                Diagnostics.error("AI Settings", "Connection test failed (" + c.provider.label + ", " + c.model + ")", message);
                show("❌ Failed", message);
            }
        }));
    }

    private void show(String title, String message) {
        runOnUiThread(() -> {
            if (isDestroyed()) return;
            testButton.setEnabled(true);
            testButton.setText("Test chat");
            new MaterialAlertDialogBuilder(this)
                    .setTitle(title)
                    .setMessage(message)
                    .setPositiveButton("OK", null)
                    .show();
        });
    }
}
