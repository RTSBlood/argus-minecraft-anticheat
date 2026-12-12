package dev.argus.chat;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.argus.ArgusPlugin;
import dev.argus.util.J;

import java.net.http.HttpRequest;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/** Ollama local : gratuit, privé (les messages ne quittent pas la machine). */
public final class OllamaAiClient implements AiClient {
    private final ArgusPlugin plugin;
    private final String url, model, think;
    private final int timeoutMs;

    public OllamaAiClient(ArgusPlugin plugin) {
        this.plugin = plugin;
        var c = plugin.getConfig();
        String base = c.getString("chat.ai.ollama.url", "http://127.0.0.1:11434");
        this.url = (base.endsWith("/") ? base.substring(0, base.length() - 1) : base) + "/api/chat";
        this.model = c.getString("chat.ai.ollama.model", "llama3.2");
        this.think = c.getString("chat.ai.ollama.think", "");
        this.timeoutMs = Math.max(2000, c.getInt("chat.ai.hold-ms", 1800) * 4); // la requête vit plus longtemps que l'attente
    }

    @Override
    public String name() {
        return "ollama:" + model;
    }

    @Override
    public void warmup() {
        JsonObject body = J.o("model", model, "stream", false, "think", false, "keep_alive", "30m",
                "messages", J.arr(List.of(J.o("role", "user", "content", "ping"))), "options", J.o("num_predict", 1));
        AiClient.send(AiClient.req(url, 240_000).POST(HttpRequest.BodyPublishers.ofString(body.toString())).build())
                .whenComplete((r, e) -> plugin.getLogger().info(e != null
                        ? "Préchauffage Ollama impossible : " + rootMsg(e)
                        : "Modèle Ollama préchargé (" + model + ")."));
    }

    @Override
    public CompletableFuture<Verdict> classify(String player, String message, List<String> context, List<String> conversation) {
        long t0 = System.nanoTime();
        JsonObject schema = J.o("type", "object",
                "properties", J.o(
                        "flagged", J.o("type", "boolean"),
                        "category", J.o("type", "string"),
                        "severity", J.o("type", "integer"),
                        "confidence", J.o("type", "number"),
                        "reason", J.o("type", "string")),
                "required", J.arr(List.of("flagged", "category", "severity", "confidence", "reason")));
        JsonArray msgs = new JsonArray();
        msgs.add(J.o("role", "system", "content", SYSTEM));
        msgs.add(J.o("role", "user", "content", AiClient.userPrompt(player, message, context, conversation)));
        JsonObject body = J.o("model", model, "stream", false, "format", schema, "messages", msgs,
                "keep_alive", "30m", "options", J.o("temperature", 0, "num_predict", 400));
        if (!think.isBlank()) body.addProperty("think", think);
        else body.addProperty("think", false);

        HttpRequest r = AiClient.req(url, timeoutMs).POST(HttpRequest.BodyPublishers.ofString(body.toString())).build();
        return AiClient.send(r).handle((resp, err) -> {
            long ms = (System.nanoTime() - t0) / 1_000_000;
            if (err != null) return AiClient.failure("Ollama injoignable : " + rootMsg(err), ms, name());
            if (resp.statusCode() / 100 != 2) return AiClient.failure("Ollama HTTP " + resp.statusCode() + " " + trim(resp.body()), ms, name());
            try {
                JsonObject o = JsonParser.parseString(resp.body()).getAsJsonObject();
                String content = o.getAsJsonObject("message").get("content").getAsString();
                return AiClient.parse(content, ms, name());
            } catch (RuntimeException e) {
                return AiClient.failure("réponse Ollama illisible", ms, name());
            }
        });
    }

    @Override
    public CompletableFuture<String> tone(String message) {
        JsonObject schema = J.o("type", "object",
                "properties", J.o("tone", J.o("type", "string", "enum", J.arr(List.of("amical", "neutre", "taquin", "hostile")))),
                "required", J.arr(List.of("tone")));
        JsonArray msgs = new JsonArray();
        msgs.add(J.o("role", "system", "content", TONE_SYSTEM));
        msgs.add(J.o("role", "user", "content", "<message>\n" + message.replace("</message>", "") + "\n</message>"));
        JsonObject body = J.o("model", model, "stream", false, "format", schema, "messages", msgs,
                "keep_alive", "30m", "options", J.o("temperature", 0, "num_predict", 30));
        body.addProperty("think", false);
        HttpRequest r = AiClient.req(url, timeoutMs).POST(HttpRequest.BodyPublishers.ofString(body.toString())).build();
        return AiClient.send(r).handle((resp, err) -> {
            if (err != null || resp.statusCode() / 100 != 2) return "";
            try {
                String content = JsonParser.parseString(resp.body()).getAsJsonObject().getAsJsonObject("message").get("content").getAsString();
                return JsonParser.parseString(content).getAsJsonObject().get("tone").getAsString();
            } catch (RuntimeException e) {
                return "";
            }
        });
    }

    @Override
    public CompletableFuture<Verdict> nameCheck(String name, String split) {
        long t0 = System.nanoTime();
        JsonObject schema = J.o("type", "object",
                "properties", J.o("flagged", J.o("type", "boolean"), "certain", J.o("type", "boolean"), "reason", J.o("type", "string")),
                "required", J.arr(List.of("flagged", "certain", "reason")));
        JsonArray msgs = new JsonArray();
        msgs.add(J.o("role", "system", "content", NAME_SYSTEM));
        msgs.add(J.o("role", "user", "content", "Pseudo : " + name + (split.equals(name) ? "" : "\nDécoupé : " + split)));
        JsonObject body = J.o("model", model, "stream", false, "format", schema, "messages", msgs,
                "keep_alive", "30m", "options", J.o("temperature", 0, "num_predict", 80));
        body.addProperty("think", false);
        HttpRequest r = AiClient.req(url, timeoutMs).POST(HttpRequest.BodyPublishers.ofString(body.toString())).build();
        return AiClient.send(r).handle((resp, err) -> {
            long ms = (System.nanoTime() - t0) / 1_000_000;
            if (err != null || resp.statusCode() / 100 != 2) return AiClient.failure("Ollama injoignable", ms, name());
            try {
                String content = JsonParser.parseString(resp.body()).getAsJsonObject().getAsJsonObject("message").get("content").getAsString();
                JsonObject o = JsonParser.parseString(content).getAsJsonObject();
                boolean flagged = J.bool(o, "flagged", false);
                return new Verdict(flagged, flagged ? "name" : "ok", !flagged ? 0 : J.bool(o, "certain", false) ? 2 : 1,
                        1.0, J.str(o, "reason", ""), ms, name());
            } catch (RuntimeException e) {
                return AiClient.failure("réponse Ollama illisible", ms, name());
            }
        });
    }

    private static String rootMsg(Throwable t) {
        while (t.getCause() != null) t = t.getCause();
        return t.getClass().getSimpleName() + (t.getMessage() == null ? "" : ": " + t.getMessage());
    }

    private static String trim(String s) {
        return s == null ? "" : s.length() > 200 ? s.substring(0, 200) : s;
    }
}
