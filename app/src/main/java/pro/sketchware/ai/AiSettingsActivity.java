package pro.sketchware.ai;

import android.os.Bundle;
import android.widget.EditText;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.Toolbar;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.textfield.MaterialAutoCompleteTextView;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import pro.sketchware.R;
import pro.sketchware.diagnostics.Diagnostics;

public class AiSettingsActivity extends AppCompatActivity {

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final AiClient client = new AiClient();

    private MaterialAutoCompleteTextView providerInput;
    private EditText baseUrlInput, apiKeyInput, modelInput, maxTokensInput, systemPromptInput;
    private MaterialButton testButton, fetchButton;
    private AiConfig.Provider provider = AiConfig.Provider.OPENAI;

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
        baseUrlInput = findViewById(R.id.base_url_input);
        apiKeyInput = findViewById(R.id.api_key_input);
        modelInput = findViewById(R.id.model_input);
        maxTokensInput = findViewById(R.id.max_tokens_input);
        systemPromptInput = findViewById(R.id.system_prompt_input);
        testButton = findViewById(R.id.test_button);
        fetchButton = findViewById(R.id.fetch_models_button);

        AiConfig.Provider[] providers = AiConfig.Provider.values();
        String[] labels = new String[providers.length];
        for (int i = 0; i < providers.length; i++) labels[i] = providers[i].label;
        providerInput.setSimpleItems(labels);
        providerInput.setOnItemClickListener((parent, view, pos, id) -> {
            AiConfig.Provider old = provider;
            provider = providers[pos];
            // swap the URL if it's empty or still the default of the old provider
            String url = baseUrlInput.getText().toString().trim();
            if (url.isEmpty() || url.equals(defaultUrl(old))) baseUrlInput.setText(defaultUrl(provider));
        });

        AiConfig cfg = AiConfig.load(this);
        provider = cfg.provider;
        providerInput.setText(provider.label, false);
        baseUrlInput.setText(cfg.baseUrl);
        apiKeyInput.setText(cfg.apiKey);
        modelInput.setText(cfg.model);
        maxTokensInput.setText(String.valueOf(cfg.maxTokens));
        systemPromptInput.setText(cfg.systemPrompt);

        findViewById(R.id.presets_button).setOnClickListener(v -> showPresets());
        findViewById(R.id.reset_prompt_button).setOnClickListener(v ->
                systemPromptInput.setText(AiConfig.DEFAULT_SYSTEM_PROMPT));
        fetchButton.setOnClickListener(v -> fetchModels());
        testButton.setOnClickListener(v -> test());
        findViewById(R.id.save_button).setOnClickListener(v -> save());
    }

    @Override
    protected void onDestroy() {
        client.cancel();
        executor.shutdownNow();
        super.onDestroy();
    }

    private static String defaultUrl(AiConfig.Provider p) {
        for (String[] preset : AiConfig.PRESETS) {
            if (preset[1].equals(p.name())) return preset[2];
        }
        return "";
    }

    private void showPresets() {
        String[] names = new String[AiConfig.PRESETS.length];
        for (int i = 0; i < names.length; i++) names[i] = AiConfig.PRESETS[i][0];
        new MaterialAlertDialogBuilder(this)
                .setTitle("Preset")
                .setItems(names, (d, which) -> {
                    String[] p = AiConfig.PRESETS[which];
                    provider = AiConfig.Provider.fromName(p[1]);
                    providerInput.setText(provider.label, false);
                    baseUrlInput.setText(p[2]);
                    modelInput.setText("");
                    Toast.makeText(this, "Now paste your API key, then Fetch models", Toast.LENGTH_LONG).show();
                })
                .show();
    }

    private AiConfig readForm() {
        AiConfig c = new AiConfig();
        c.provider = provider;
        c.baseUrl = baseUrlInput.getText().toString().trim();
        c.apiKey = apiKeyInput.getText().toString().trim();
        c.model = modelInput.getText().toString().trim();
        c.systemPrompt = systemPromptInput.getText().toString();
        try {
            c.maxTokens = Math.max(256, Integer.parseInt(maxTokensInput.getText().toString().trim()));
        } catch (NumberFormatException e) {
            c.maxTokens = 8192;
        }
        return c;
    }

    private void save() {
        AiConfig c = readForm();
        if (c.baseUrl.isEmpty() || c.apiKey.isEmpty() || c.model.isEmpty()) {
            Toast.makeText(this, "Base URL, API key and model are required", Toast.LENGTH_SHORT).show();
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

    private void fetchModels() {
        AiConfig c = readForm();
        if (c.baseUrl.isEmpty() || c.apiKey.isEmpty()) {
            Toast.makeText(this, "Enter base URL and API key first", Toast.LENGTH_SHORT).show();
            return;
        }
        fetchButton.setEnabled(false);
        fetchButton.setText("Fetching…");
        executor.execute(() -> {
            List<String> models = null;
            String error = null;
            try {
                models = client.listModels(c);
            } catch (Exception e) {
                error = e.getMessage();
                Diagnostics.error("AI Settings", "Fetching models failed (" + c.provider.label + ")", e);
            }
            final List<String> result = models;
            final String err = error;
            runOnUiThread(() -> {
                if (isDestroyed()) return;
                fetchButton.setEnabled(true);
                fetchButton.setText("Fetch models from API");
                if (err != null || result == null || result.isEmpty()) {
                    new MaterialAlertDialogBuilder(this)
                            .setTitle("No models")
                            .setMessage(err != null ? err : "The API returned no models. Type the model name instead.")
                            .setPositiveButton("OK", null)
                            .show();
                    return;
                }
                pickModel(result);
            });
        });
    }

    private void pickModel(List<String> models) {
        // long lists (OpenRouter has hundreds) get a search box
        if (models.size() <= 25) {
            showModelList(models);
            return;
        }
        EditText filter = new EditText(this);
        filter.setHint("Filter, e.g. claude, gpt, gemini, deepseek (empty = all)");
        int pad = (int) (20 * getResources().getDisplayMetrics().density);
        filter.setPadding(pad, pad / 2, pad, pad / 2);
        new MaterialAlertDialogBuilder(this)
                .setTitle(models.size() + " models")
                .setView(filter)
                .setPositiveButton("Show", (d, w) -> {
                    String q = filter.getText().toString().trim().toLowerCase();
                    List<String> filtered = new ArrayList<>();
                    for (String m : models) if (q.isEmpty() || m.toLowerCase().contains(q)) filtered.add(m);
                    if (filtered.isEmpty()) {
                        Toast.makeText(this, "No match", Toast.LENGTH_SHORT).show();
                    } else {
                        showModelList(filtered);
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void showModelList(List<String> models) {
        String[] arr = models.toArray(new String[0]);
        new MaterialAlertDialogBuilder(this)
                .setTitle("Pick a model")
                .setItems(arr, (d, which) -> modelInput.setText(arr[which]))
                .show();
    }

    private void test() {
        AiConfig c = readForm();
        if (!c.isReady()) {
            Toast.makeText(this, "Fill base URL, API key and model first", Toast.LENGTH_SHORT).show();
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
                show("✅ Connected", "Model replied: " + reply.toString().trim()
                        + "\n\nDon't forget to tap Save.");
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
            testButton.setText("Test");
            new MaterialAlertDialogBuilder(this)
                    .setTitle(title)
                    .setMessage(message)
                    .setPositiveButton("OK", null)
                    .show();
        });
    }
}
