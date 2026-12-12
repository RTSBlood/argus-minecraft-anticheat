package dev.argus.chat;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.argus.ArgusPlugin;
import dev.argus.util.J;

import java.net.http.HttpRequest;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/** API Claude (plus précis, mais les messages du chat sont envoyés à Anthropic ; clé API requise). */
public final class AnthropicAiClient implements AiClient {
    private final String url, model, key;
    private final int timeoutMs;

    public AnthropicAiClient(ArgusPlugin plugin) {
        var c = plugin.getConfig();
        this.url = c.getString("chat.ai.anthropic.url", "https://api.anthropic.com/v1/messages");
        this.model = c.getString("chat.ai.anthropic.model", "claude-haiku-5-5");
        String k = c.getString("chat.ai.anthropic.api-key", "");
        if (k == null || k.isBlank()) k = System.getenv("ANTHROPIC_API_KEY");
        this.key = k == null ? "" : k.trim();
        this.timeoutMs = Math.max(3000, c.getInt("chat.ai.hold-ms", 1800) * 4);
        if (key.isEmpty()) plugin.getLogger().warning("chat.ai.backend=anthropic mais aucune clé API (config ou ANTHROPIC_API_KEY).");
    }

    @Override
    public String name() {
        return "anthropic:" + model;
    }

    @Override
    public CompletableFuture<Verdict> classify(String player, String message, List<String> context, List<String> conversation) {
        long t0 = System.nanoTime();
        if (key.isEmpty()) return CompletableFuture.completedFuture(AiClient.failure("clé API manquante", 0, name()));
        JsonArray msgs = new JsonArray();
        msgs.add(J.o("role", "user", "content", AiClient.userPrompt(player, message, context, conversation)));
        JsonObject body = J.o("model", model, "max_tokens", 200, "temperature", 0, "system", SYSTEM, "messages", msgs);
        HttpRequest r = AiClient.req(url, timeoutMs).header("x-api-key", key).header("anthropic-version", "2023-06-01")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString())).build();
        return AiClient.send(r).handle((resp, err) -> {
            long ms = (System.nanoTime() - t0) / 1_000_000;
            if (err != null) return AiClient.failure("API Claude injoignable", ms, name());
            if (resp.statusCode() / 100 != 2) return AiClient.failure("API Claude HTTP " + resp.statusCode(), ms, name());
            try {
                JsonObject o = JsonParser.parseString(resp.body()).getAsJsonObject();
                StringBuilder text = new StringBuilder();
                for (var part : o.getAsJsonArray("content")) {
                    JsonObject po = part.getAsJsonObject();
                    if ("text".equals(J.str(po, "type", ""))) text.append(J.str(po, "text", ""));
                }
                return AiClient.parse(text.toString(), ms, name());
            } catch (RuntimeException e) {
                return AiClient.failure("réponse Claude illisible", ms, name());
            }
        });
    }
}
