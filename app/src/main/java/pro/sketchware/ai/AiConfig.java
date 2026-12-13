package pro.sketchware.ai;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import java.nio.charset.StandardCharsets;
import java.security.KeyStore;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * AI connection settings. The API key is encrypted with an Android Keystore AES key,
 * so it never sits in plain text in shared_prefs.
 */
public final class AiConfig {

    public enum Provider {
        OPENAI("OpenAI-compatible"),
        ANTHROPIC("Anthropic"),
        GEMINI("Google Gemini");

        public final String label;

        Provider(String label) {
            this.label = label;
        }

        public static Provider fromName(String name) {
            for (Provider p : values()) if (p.name().equals(name)) return p;
            return OPENAI;
        }
    }

    /** Quick presets: label, provider, base URL. */
    public static final String[][] PRESETS = {
            {"OpenAI", "OPENAI", "https://api.openai.com/v1"},
            {"OpenRouter", "OPENAI", "https://openrouter.ai/api/v1"},
            {"DeepSeek", "OPENAI", "https://api.deepseek.com/v1"},
            {"Groq", "OPENAI", "https://api.groq.com/openai/v1"},
            {"Anthropic (Claude)", "ANTHROPIC", "https://api.anthropic.com/v1"},
            {"Google Gemini", "GEMINI", "https://generativelanguage.googleapis.com/v1beta"},
    };

    public static final String DEFAULT_SYSTEM_PROMPT =
            "You are an expert Android developer working inside Sketchware AI, an Android IDE that runs on a phone.\n"
                    + "Apps are compiled ON the device: ECJ (Java), D8, AAPT2. There is NO Gradle, so only use "
                    + "the Android SDK, AndroidX and Material Components unless the user says a library is added.\n"
                    + "Write complete, compilable Java and XML (no placeholders like '...'). Name every file you give.\n"
                    + "When fixing errors, explain the cause in one or two lines, then give the fixed code.";

    private static final String PREFS = "ai_settings";
    private static final String KEY_ALIAS = "sketchware_ai_api_key";
    private static boolean warnedDecrypt;

    public Provider provider = Provider.OPENAI;
    public String baseUrl = "https://api.openai.com/v1";
    public String model = "";
    public String apiKey = "";
    public String systemPrompt = DEFAULT_SYSTEM_PROMPT;
    public int maxTokens = 8192;
    /** AiThinking level: low (default), off, high, auto */
    public String thinking = AiThinking.LOW;

    public AiConfig copy() {
        AiConfig c = new AiConfig();
        c.provider = provider;
        c.baseUrl = baseUrl;
        c.model = model;
        c.apiKey = apiKey;
        c.systemPrompt = systemPrompt;
        c.maxTokens = maxTokens;
        c.thinking = thinking;
        return c;
    }

    public boolean isReady() {
        return !apiKey.isEmpty() && !model.isEmpty() && !baseUrl.isEmpty();
    }

    public String cleanBaseUrl() {
        String url = baseUrl.trim();
        while (url.endsWith("/")) url = url.substring(0, url.length() - 1);
        return url;
    }

    public static AiConfig load(Context context) {
        SharedPreferences sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        AiConfig c = new AiConfig();
        c.provider = Provider.fromName(sp.getString("provider", Provider.OPENAI.name()));
        c.baseUrl = sp.getString("base_url", c.baseUrl);
        c.model = sp.getString("model", "");
        c.systemPrompt = sp.getString("system_prompt", DEFAULT_SYSTEM_PROMPT);
        c.maxTokens = sp.getInt("max_tokens", 8192);
        c.thinking = AiThinking.normalize(sp.getString("thinking", AiThinking.LOW));
        String enc = sp.getString("api_key_enc", "");
        if (!enc.isEmpty()) {
            try {
                c.apiKey = decrypt(enc);
            } catch (Exception e) {
                c.apiKey = ""; // keystore key lost (e.g. app data restored) -> ask again
                if (!warnedDecrypt) {
                    warnedDecrypt = true;
                    pro.sketchware.diagnostics.Diagnostics.warn("AI Settings",
                            "Saved API key couldn't be decrypted, enter it again", e.toString());
                }
            }
        }
        return c;
    }

    public void save(Context context) throws Exception {
        SharedPreferences.Editor ed = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit();
        ed.putString("provider", provider.name());
        ed.putString("base_url", baseUrl.trim());
        ed.putString("model", model.trim());
        ed.putString("system_prompt", systemPrompt);
        ed.putInt("max_tokens", maxTokens);
        ed.putString("thinking", AiThinking.normalize(thinking));
        ed.putString("api_key_enc", apiKey.isEmpty() ? "" : encrypt(apiKey.trim()));
        ed.apply();
    }

    // ---- Android Keystore AES/GCM ----

    private static SecretKey getOrCreateKey() throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        if (ks.containsAlias(KEY_ALIAS)) {
            return ((KeyStore.SecretKeyEntry) ks.getEntry(KEY_ALIAS, null)).getSecretKey();
        }
        KeyGenerator kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        kg.init(new KeyGenParameterSpec.Builder(KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build());
        return kg.generateKey();
    }

    private static String encrypt(String plain) throws Exception {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey());
        byte[] iv = cipher.getIV();
        byte[] ct = cipher.doFinal(plain.getBytes(StandardCharsets.UTF_8));
        byte[] out = new byte[1 + iv.length + ct.length];
        out[0] = (byte) iv.length;
        System.arraycopy(iv, 0, out, 1, iv.length);
        System.arraycopy(ct, 0, out, 1 + iv.length, ct.length);
        return Base64.encodeToString(out, Base64.NO_WRAP);
    }

    private static String decrypt(String encoded) throws Exception {
        byte[] in = Base64.decode(encoded, Base64.NO_WRAP);
        int ivLen = in[0];
        byte[] iv = new byte[ivLen];
        System.arraycopy(in, 1, iv, 0, ivLen);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), new GCMParameterSpec(128, iv));
        byte[] pt = cipher.doFinal(in, 1 + ivLen, in.length - 1 - ivLen);
        return new String(pt, StandardCharsets.UTF_8);
    }
}
