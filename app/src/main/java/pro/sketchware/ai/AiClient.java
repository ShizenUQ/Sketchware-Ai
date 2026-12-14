package pro.sketchware.ai;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;

import okhttp3.Call;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * Talks to OpenAI-compatible, Anthropic and Gemini APIs with streaming.
 * All methods block: call them from a background thread.
 */
public class AiClient implements AiAgent.ChatBackend {

    public interface StreamListener {
        void onDelta(String text);

        /** Reasoning text the model shows while thinking (not part of the answer). Optional. */
        default void onThought(String text) {
        }

        /** The reply was cut off because it hit the output-token limit. */
        default void onTruncated() {
        }

        void onDone(int inputTokens, int outputTokens);

        void onError(String message);
    }

    private static final MediaType JSON = MediaType.parse("application/json; charset=utf-8");

    private final OkHttpClient http = new OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.MINUTES)
            .writeTimeout(60, TimeUnit.SECONDS)
            .build();

    private volatile Call currentCall;
    private volatile boolean cancelled;

    @Override
    public void cancel() {
        cancelled = true;
        Call c = currentCall;
        if (c != null) c.cancel();
    }

    // ------------------------------------------------------------------ chat

    @Override
    public void chat(AiConfig cfg, List<AiMessage> history, StreamListener listener) {
        cancelled = false;
        try {
            switch (cfg.provider) {
                case ANTHROPIC:
                    chatAnthropic(cfg, history, listener);
                    break;
                case GEMINI:
                    chatGemini(cfg, history, listener, true);
                    break;
                default:
                    chatOpenAi(cfg, history, listener, true, true, true);
                    break;
            }
        } catch (Exception e) {
            if (cancelled) {
                listener.onDone(0, 0);
            } else {
                listener.onError(e.getClass().getSimpleName() + ": " + e.getMessage());
            }
        } finally {
            currentCall = null;
        }
    }

    /** Messages that should be sent: no errors, no empty ones. */
    private static List<AiMessage> clean(List<AiMessage> history) {
        List<AiMessage> out = new ArrayList<>();
        for (AiMessage m : history) {
            if (m.error || m.isLocalOnly() || m.content == null || m.content.trim().isEmpty()) continue;
            // merge same-role neighbours (Anthropic/Gemini require alternating turns)
            if (!out.isEmpty() && out.get(out.size() - 1).role.equals(m.role)) {
                AiMessage last = out.get(out.size() - 1);
                out.set(out.size() - 1, new AiMessage(last.role, last.content + "\n\n" + m.content));
            } else {
                out.add(m);
            }
        }
        return out;
    }

    /** The model must never write tool results itself; stopping there also saves the tokens it would waste. */
    private static com.google.gson.JsonArray stopArray() {
        com.google.gson.JsonArray a = new com.google.gson.JsonArray();
        a.add("<tool_results");
        a.add("[TOOL RESULTS");
        return a;
    }

    private void chatOpenAi(AiConfig cfg, List<AiMessage> history, StreamListener l, boolean withUsage, boolean withThinking, boolean withStop) throws IOException {
        JsonObject body = new JsonObject();
        body.addProperty("model", cfg.model);
        body.addProperty("stream", true);
        if (withStop) body.add("stop", stopArray());
        String effort = withThinking ? AiThinking.openAiEffort(cfg.thinking) : null;
        if (effort != null) body.addProperty("reasoning_effort", effort);
        if (withThinking && cfg.cleanBaseUrl().contains("generativelanguage.googleapis.com")) {
            // Gemini's OpenAI-compatible endpoint only returns thoughts when asked
            JsonObject tc = new JsonObject();
            tc.addProperty("include_thoughts", true);
            JsonObject g = new JsonObject();
            g.add("thinking_config", tc);
            JsonObject eb = new JsonObject();
            eb.add("google", g);
            body.add("extra_body", eb);
        }
        if (withUsage) {
            JsonObject so = new JsonObject();
            so.addProperty("include_usage", true);
            body.add("stream_options", so);
        }
        JsonArray msgs = new JsonArray();
        if (!cfg.systemPrompt.trim().isEmpty()) msgs.add(msg("system", cfg.systemPrompt));
        for (AiMessage m : clean(history)) msgs.add(msg(m.role, m.content));
        body.add("messages", msgs);

        Request req = new Request.Builder()
                .url(cfg.cleanBaseUrl() + "/chat/completions")
                .header("Authorization", "Bearer " + cfg.apiKey)
                .header("X-Title", "Sketchware AI")
                .post(RequestBody.create(body.toString(), JSON))
                .build();

        try (Response res = execute(req)) {
            if (!res.isSuccessful()) {
                String err = readError(res);
                // some OpenAI-compatible servers reject stream_options -> retry once without it
                if (withUsage && res.code() == 400 && err.contains("stream_options")) {
                    chatOpenAi(cfg, history, l, false, withThinking, withStop);
                    return;
                }
                // some models refuse the "stop" setting -> retry without it
                if (withStop && res.code() == 400 && err.toLowerCase(java.util.Locale.ROOT).contains("stop")) {
                    chatOpenAi(cfg, history, l, withUsage, withThinking, false);
                    return;
                }
                // server doesn't know reasoning_effort -> retry without it
                if (effort != null && res.code() == 400 && AiThinking.rejected(err)) {
                    chatOpenAi(cfg, history, l, withUsage, false, withStop);
                    return;
                }
                l.onError(err);
                return;
            }
            int[] usage = {0, 0};
            readSse(res, (event, data) -> {
                if (data.equals("[DONE]")) return;
                JsonObject o = JsonParser.parseString(data).getAsJsonObject();
                if (o.has("error")) throw new IOException(errorText(o));
                JsonArray choices = arr(o, "choices");
                if (choices != null && choices.size() > 0) {
                    if ("length".equals(str(choices.get(0).getAsJsonObject(), "finish_reason"))) l.onTruncated();
                    JsonObject delta = obj(choices.get(0).getAsJsonObject(), "delta");
                    String th = str(delta, "reasoning_content");
                    if (th == null || th.isEmpty()) th = str(delta, "reasoning");
                    if (th != null && !th.isEmpty()) l.onThought(th);
                    String t = str(delta, "content");
                    if (t != null && !t.isEmpty()) l.onDelta(t);
                }
                JsonObject u = obj(o, "usage");
                if (u != null) {
                    usage[0] = num(u, "prompt_tokens");
                    usage[1] = num(u, "completion_tokens");
                }
            });
            l.onDone(usage[0], usage[1]);
        }
    }

    private void chatAnthropic(AiConfig cfg, List<AiMessage> history, StreamListener l) throws IOException {
        JsonObject body = new JsonObject();
        body.addProperty("model", cfg.model);
        body.addProperty("max_tokens", cfg.maxTokens);
        body.addProperty("stream", true);
        body.add("stop_sequences", stopArray());
        if (!cfg.systemPrompt.trim().isEmpty()) body.addProperty("system", cfg.systemPrompt);
        JsonArray msgs = new JsonArray();
        for (AiMessage m : clean(history)) msgs.add(msg(m.role, m.content));
        body.add("messages", msgs);

        Request req = new Request.Builder()
                .url(cfg.cleanBaseUrl() + "/messages")
                .header("x-api-key", cfg.apiKey)
                .header("anthropic-version", "2023-06-01")
                .post(RequestBody.create(body.toString(), JSON))
                .build();

        try (Response res = execute(req)) {
            if (!res.isSuccessful()) {
                l.onError(readError(res));
                return;
            }
            int[] usage = {0, 0};
            readSse(res, (event, data) -> {
                JsonObject o = JsonParser.parseString(data).getAsJsonObject();
                String type = str(o, "type");
                if ("content_block_delta".equals(type)) {
                    JsonObject d = obj(o, "delta");
                    String t = str(d, "text");
                    if (t != null) l.onDelta(t);
                } else if ("message_start".equals(type)) {
                    JsonObject u = obj(obj(o, "message"), "usage");
                    if (u != null) usage[0] = num(u, "input_tokens");
                } else if ("message_delta".equals(type)) {
                    if ("max_tokens".equals(str(obj(o, "delta"), "stop_reason"))) l.onTruncated();
                    JsonObject u = obj(o, "usage");
                    if (u != null) usage[1] = num(u, "output_tokens");
                } else if ("error".equals(type)) {
                    throw new IOException(errorText(o));
                }
            });
            l.onDone(usage[0], usage[1]);
        }
    }

    private void chatGemini(AiConfig cfg, List<AiMessage> history, StreamListener l, boolean withThinking) throws IOException {
        JsonObject body = new JsonObject();
        if (!cfg.systemPrompt.trim().isEmpty()) {
            JsonObject si = new JsonObject();
            si.add("parts", textParts(cfg.systemPrompt));
            body.add("systemInstruction", si);
        }
        JsonArray contents = new JsonArray();
        for (AiMessage m : clean(history)) {
            JsonObject c = new JsonObject();
            c.addProperty("role", m.isUser() ? "user" : "model");
            c.add("parts", textParts(m.content));
            contents.add(c);
        }
        body.add("contents", contents);
        JsonObject gen = new JsonObject();
        gen.addProperty("maxOutputTokens", Math.max(cfg.maxTokens, 32768)); // thinking tokens count against this too
        gen.add("stopSequences", stopArray());
        JsonObject think = withThinking ? AiThinking.gemini(cfg.model, cfg.thinking) : null;
        if (think != null) gen.add("thinkingConfig", think);
        body.add("generationConfig", gen);

        String model = cfg.model.startsWith("models/") ? cfg.model.substring(7) : cfg.model;
        Request req = new Request.Builder()
                .url(cfg.cleanBaseUrl() + "/models/" + model + ":streamGenerateContent?alt=sse")
                .header("x-goog-api-key", cfg.apiKey)
                .post(RequestBody.create(body.toString(), JSON))
                .build();

        try (Response res = execute(req)) {
            if (!res.isSuccessful()) {
                String err = readError(res);
                if (think != null && res.code() == 400 && AiThinking.rejected(err)) {
                    chatGemini(cfg, history, l, false); // this model doesn't take that thinking setting
                    return;
                }
                l.onError(err);
                return;
            }
            int[] usage = {0, 0};
            readSse(res, (event, data) -> {
                JsonObject o = JsonParser.parseString(data).getAsJsonObject();
                if (o.has("error")) throw new IOException(errorText(o));
                JsonArray cands = arr(o, "candidates");
                if (cands != null && cands.size() > 0) {
                    if ("MAX_TOKENS".equals(str(cands.get(0).getAsJsonObject(), "finishReason"))) l.onTruncated();
                    JsonObject content = obj(cands.get(0).getAsJsonObject(), "content");
                    JsonArray parts = arr(content, "parts");
                    if (parts != null) {
                        for (JsonElement p : parts) {
                            JsonObject po = p.getAsJsonObject();
                            String t = str(po, "text");
                            if (t == null) continue;
                            boolean thought = po.has("thought") && po.get("thought").isJsonPrimitive() && po.get("thought").getAsBoolean();
                            if (thought) l.onThought(t);
                            else l.onDelta(t);
                        }
                    }
                }
                JsonObject u = obj(o, "usageMetadata");
                if (u != null) {
                    usage[0] = num(u, "promptTokenCount");
                    usage[1] = num(u, "candidatesTokenCount");
                }
            });
            l.onDone(usage[0], usage[1]);
        }
    }

    // ---------------------------------------------------------------- models

    /** Lists model ids the key can use. Blocking. */
    public List<String> listModels(AiConfig cfg) throws IOException {
        Request.Builder rb = new Request.Builder().get();
        switch (cfg.provider) {
            case ANTHROPIC:
                rb.url(cfg.cleanBaseUrl() + "/models?limit=1000")
                        .header("x-api-key", cfg.apiKey)
                        .header("anthropic-version", "2023-06-01");
                break;
            case GEMINI:
                rb.url(cfg.cleanBaseUrl() + "/models?pageSize=1000")
                        .header("x-goog-api-key", cfg.apiKey);
                break;
            default:
                rb.url(cfg.cleanBaseUrl() + "/models")
                        .header("Authorization", "Bearer " + cfg.apiKey);
                break;
        }
        List<String> ids = new ArrayList<>();
        try (Response res = execute(rb.build())) {
            if (!res.isSuccessful()) throw new IOException(readError(res));
            ResponseBody b = res.body();
            JsonObject o = JsonParser.parseString(b == null ? "{}" : b.string()).getAsJsonObject();
            if (cfg.provider == AiConfig.Provider.GEMINI) {
                JsonArray models = arr(o, "models");
                if (models != null) for (JsonElement e : models) {
                    JsonObject m = e.getAsJsonObject();
                    JsonArray methods = arr(m, "supportedGenerationMethods");
                    if (methods != null && methods.toString().contains("generateContent")) {
                        String name = str(m, "name");
                        if (name != null) ids.add(name.startsWith("models/") ? name.substring(7) : name);
                    }
                }
            } else {
                JsonArray data = arr(o, "data");
                if (data != null) for (JsonElement e : data) {
                    String id = str(e.getAsJsonObject(), "id");
                    if (id != null) ids.add(id);
                }
            }
        }
        Collections.sort(ids);
        return ids;
    }

    // --------------------------------------------------------------- helpers

    private interface SseHandler {
        void onEvent(String event, String data) throws IOException;
    }

    private Response execute(Request req) throws IOException {
        Call call = http.newCall(req);
        currentCall = call;
        if (cancelled) call.cancel();
        return call.execute();
    }

    private void readSse(Response res, SseHandler handler) throws IOException {
        ResponseBody b = res.body();
        if (b == null) return;
        BufferedReader reader = new BufferedReader(new InputStreamReader(b.byteStream(), StandardCharsets.UTF_8));
        String event = null;
        String line;
        while ((line = reader.readLine()) != null) {
            if (cancelled) return;
            if (line.startsWith("event:")) {
                event = line.substring(6).trim();
            } else if (line.startsWith("data:")) {
                String data = line.substring(5).trim();
                if (data.isEmpty()) continue;
                try {
                    handler.onEvent(event, data);
                } catch (IllegalStateException | com.google.gson.JsonParseException ignored) {
                    // a non-JSON keep-alive line, skip it
                }
            }
        }
    }

    private static String readError(Response res) {
        String raw = "";
        try {
            ResponseBody b = res.body();
            if (b != null) raw = b.string();
        } catch (IOException ignored) {
        }
        String msg = raw;
        try {
            JsonElement e = JsonParser.parseString(raw);
            if (e.isJsonArray() && e.getAsJsonArray().size() > 0) e = e.getAsJsonArray().get(0);
            if (e.isJsonObject()) msg = errorText(e.getAsJsonObject());
        } catch (Exception ignored) {
        }
        if (msg.length() > 600) msg = msg.substring(0, 600) + "…";
        return "HTTP " + res.code() + ": " + msg;
    }

    private static String errorText(JsonObject o) {
        JsonElement err = o.get("error");
        if (err != null && err.isJsonObject()) {
            String m = str(err.getAsJsonObject(), "message");
            if (m != null) return m;
        } else if (err != null && err.isJsonPrimitive()) {
            return err.getAsString();
        }
        String m = str(o, "message");
        return m != null ? m : o.toString();
    }

    private static JsonObject msg(String role, String content) {
        JsonObject o = new JsonObject();
        o.addProperty("role", role);
        o.addProperty("content", content);
        return o;
    }

    private static JsonArray textParts(String text) {
        JsonArray parts = new JsonArray();
        JsonObject p = new JsonObject();
        p.addProperty("text", text);
        parts.add(p);
        return parts;
    }

    private static JsonObject obj(JsonObject o, String key) {
        if (o == null) return null;
        JsonElement e = o.get(key);
        return e != null && e.isJsonObject() ? e.getAsJsonObject() : null;
    }

    private static JsonArray arr(JsonObject o, String key) {
        if (o == null) return null;
        JsonElement e = o.get(key);
        return e != null && e.isJsonArray() ? e.getAsJsonArray() : null;
    }

    private static String str(JsonObject o, String key) {
        if (o == null) return null;
        JsonElement e = o.get(key);
        return e != null && e.isJsonPrimitive() ? e.getAsString() : null;
    }

    private static int num(JsonObject o, String key) {
        if (o == null) return 0;
        JsonElement e = o.get(key);
        try {
            return e != null && e.isJsonPrimitive() ? e.getAsInt() : 0;
        } catch (NumberFormatException ex) {
            return 0;
        }
    }
}
