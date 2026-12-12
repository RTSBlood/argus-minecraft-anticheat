package dev.argus.chat;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.reflect.TypeToken;
import dev.argus.ArgusPlugin;
import dev.argus.util.J;
import dev.argus.util.Msg;
import net.kyori.adventure.chat.SignedMessage;
import io.papermc.paper.event.player.AsyncChatEvent;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.SignChangeEvent;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.player.PlayerQuitEvent;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Modération du chat en deux étages :
 * 1) règles locales instantanées ({@link ChatFilter}, flood, répétitions, mutes) ;
 * 2) IA (Ollama / Claude) pour les messages douteux — le message est retenu au plus {@code hold-ms}, puis laissé
 *    passer si l'IA ne répond pas à temps (jamais de blocage dû à une panne) ; le verdict tardif est appliqué ensuite.
 */
public final class ChatModerator implements Listener {

    public record Decision(boolean block, String source, String category, int severity, String reason, String matched,
                           AiClient.Verdict ai) {
        static Decision allow() {
            return new Decision(false, "none", "ok", 0, "", "", null);
        }

        public JsonObject toJson() {
            JsonObject j = J.o("block", block, "source", source, "category", category, "severity", severity,
                    "reason", reason, "matched", matched);
            if (ai != null) j.add("ai", ai.toJson());
            return j;
        }
    }

    public record MuteEntry(String name, long until, String reason, String by) {}

    private record CtxCheck(List<String> ctx, List<String> convo, CompletableFuture<AiClient.Verdict> alone) {}

    /** Verdict de l'IA avec ce qu'on lui a réellement montré (contexte du joueur OU conversation, jamais les deux). */
    private record Asked(AiClient.Verdict v, List<String> ctx, List<String> convo) {}

    /** Un message passé dans le chat public : sert de « conversation » pour juger la réponse courte d'un autre joueur. */
    private record Said(UUID id, String name, String text, long at) {}

    private final ArrayDeque<Said> said = new ArrayDeque<>();
    private volatile boolean convoEnabled = true;
    private volatile int convoMaxWords = 5, convoMaxAgeSec = 45;

    private static final String CTX_BLOCKED = "[bloqué] ";
    private static final int CTX_SIZE = 3;
    private static final long CTX_MAX_AGE_MS = 10 * 60_000L;
    private final Map<String, CtxCheck> ctxChecks = new java.util.concurrent.ConcurrentHashMap<>();

    private static final class Hist {
        final ArrayDeque<Long> times = new ArrayDeque<>();
        final ArrayDeque<String> texts = new ArrayDeque<>();
        final ArrayDeque<Long> textTimes = new ArrayDeque<>();
        /** Derniers messages du joueur pour l'IA, passés ou bloqués (ces derniers préfixés "[bloqué] "). */
        final ArrayDeque<String> ctx = new ArrayDeque<>();
        final ArrayDeque<Long> ctxTimes = new ArrayDeque<>();
        int strikes;
        long lastStrike;
        int minor;
        long minorAt;
    }

    private final ArgusPlugin plugin;
    private final Gson gson = new Gson();
    private final Path mutesFile;
    /** Historique sur disque des messages bloqués et des sanctions : le journal en mémoire ne survit pas à un arrêt. */
    private final Path blockedFile;
    private final ChatReview review;
    private final Map<UUID, MuteEntry> mutes = new ConcurrentHashMap<>();
    private final Map<UUID, Hist> hist = new ConcurrentHashMap<>();
    private final Map<String, Object[]> cache = java.util.Collections.synchronizedMap(new LinkedHashMap<>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Object[]> e) {
            return size() > cacheSize;
        }
    });
    private final AtomicInteger inflight = new AtomicInteger();

    // stats
    public final AtomicLong sMessages = new AtomicLong(), sBlockedRules = new AtomicLong(), sBlockedAi = new AtomicLong(),
            sAiCalls = new AtomicLong(), sAiTimeouts = new AtomicLong(), sAiErrors = new AtomicLong(),
            sCacheHits = new AtomicLong(), sAiLatency = new AtomicLong(), sLate = new AtomicLong(), sDropped = new AtomicLong(), sCleared = new AtomicLong(),
            sMuted = new AtomicLong();

    private volatile ChatFilter filter;
    private volatile AiClient ai;
    private volatile boolean enabled;
    private volatile String scope;
    private volatile int holdMs, cacheSize = 500, maxQueue, floodMax, floodSecs, repeatSecs, minSeverity, decayMin;
    private volatile double minConf, repeatSim;
    private volatile List<String> filterCommands = List.of();
    private volatile boolean filterSigns, filterNames = true, filterBooks = true, filterAnvils = true, nameRefuse = true;
    private volatile java.util.Set<String> nameAllow = java.util.Set.of();
    /** Verdict par pseudo déjà jugé : "" = accepté, sinon la raison du refus (préfixe "?" = simple doute). */
    private final Map<String, String> nameVerdicts = new java.util.concurrent.ConcurrentHashMap<>();
    private volatile TreeMap<Integer, String> ladder = new TreeMap<>();

    public ChatModerator(ArgusPlugin plugin) {
        this.plugin = plugin;
        this.mutesFile = plugin.getDataFolder().toPath().resolve("mutes.json");
        this.blockedFile = plugin.getDataFolder().toPath().resolve("chat-blocked.jsonl");
        this.review = new ChatReview(plugin.getDataFolder().toPath(), plugin.getLogger());
        loadMutes();
        reload();
    }

    public void reload() {
        var c = plugin.getConfig();
        enabled = c.getBoolean("chat.enabled", true);
        scope = c.getString("chat.ai.scope", "suspect").toLowerCase(Locale.ROOT);
        holdMs = c.getInt("chat.ai.hold-ms", 1800);
        minConf = c.getDouble("chat.ai.min-confidence", 0.6);
        convoEnabled = c.getBoolean("chat.ai.conversation.enabled", true);
        convoMaxWords = c.getInt("chat.ai.conversation.max-words", 5);
        convoMaxAgeSec = c.getInt("chat.ai.conversation.max-age-seconds", 45);
        minSeverity = c.getInt("chat.ai.min-severity", 1);
        cacheSize = Math.max(10, c.getInt("chat.ai.cache-size", 500));
        maxQueue = c.getInt("chat.ai.max-queue", 50);
        floodMax = c.getInt("chat.flood.max-messages", 5);
        floodSecs = c.getInt("chat.flood.per-seconds", 6);
        repeatSecs = c.getInt("chat.repeat.window-seconds", 15);
        repeatSim = c.getDouble("chat.repeat.similarity", 0.85);
        decayMin = c.getInt("chat.strikes.decay-minutes", 30);
        filterCommands = c.getStringList("chat.filter-commands").stream().map(s -> s.toLowerCase(Locale.ROOT)).toList();
        filterSigns = c.getBoolean("chat.filter-signs", true);
        filterNames = c.getBoolean("chat.filter-names", true);
        filterBooks = c.getBoolean("chat.filter-books", true);
        filterAnvils = c.getBoolean("chat.filter-anvils", true);
        nameRefuse = !"alert".equalsIgnoreCase(c.getString("chat.name-action", "refuse"));
        nameAllow = c.getStringList("chat.name-allow").stream().map(x -> x.toLowerCase(Locale.ROOT)).collect(java.util.stream.Collectors.toSet());
        nameVerdicts.clear();
        TreeMap<Integer, String> l = new TreeMap<>();
        var sec = c.getConfigurationSection("chat.strikes.ladder");
        if (sec != null) for (String k : sec.getKeys(false)) {
            try {
                l.put(Integer.parseInt(k), sec.getString(k, "warn"));
            } catch (NumberFormatException ignored) {
            }
        }
        if (l.isEmpty()) l.put(1, "warn");
        ladder = l;
        review.reload(c.getBoolean("chat.ai.review.enabled", true), c.getDouble("chat.ai.review.doubt-confidence", 0.85));
        if (filter == null) filter = new ChatFilter(plugin);
        else filter.reload();
        ai = scope.equals("off") ? null : AiClient.create(plugin);
        if (ai != null) ai.warmup();
        cache.clear();
    }

    public String aiName() {
        return ai == null ? "désactivée" : ai.name();
    }

    public String scope() {
        return scope;
    }

    public ChatFilter filter() {
        return filter;
    }

    public ChatReview review() {
        return review;
    }

    /** Ajoute une ligne à chat-blocked.jsonl (au-delà de 5 Mo, l'ancien fichier devient chat-blocked.1.jsonl). */
    private synchronized void persist(String type, String name, JsonObject data) {
        try {
            Files.createDirectories(blockedFile.getParent());
            if (Files.exists(blockedFile) && Files.size(blockedFile) > 5_000_000L)
                Files.move(blockedFile, blockedFile.resolveSibling("chat-blocked.1.jsonl"),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            JsonObject o = J.o("time", java.time.Instant.now().toString(), "type", type, "player", name);
            data.entrySet().forEach(en -> o.add(en.getKey(), en.getValue()));
            Files.writeString(blockedFile, gson.toJson(o) + "\n", StandardCharsets.UTF_8,
                    java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
        } catch (IOException | RuntimeException e) {
            plugin.getLogger().warning("Écriture de chat-blocked.jsonl impossible : " + e);
        }
    }

    /** Dernières lignes de l'historique sur disque (les plus récentes en dernier). */
    public synchronized com.google.gson.JsonArray blockedHistory(int limit) {
        com.google.gson.JsonArray arr = new com.google.gson.JsonArray();
        try {
            if (!Files.exists(blockedFile)) return arr;
            List<String> lines = Files.readAllLines(blockedFile, StandardCharsets.UTF_8);
            for (String line : lines.subList(Math.max(0, lines.size() - limit), lines.size())) {
                if (line.isBlank()) continue;
                try {
                    arr.add(gson.fromJson(line, JsonObject.class));
                } catch (RuntimeException ignored) {
                    // ligne abîmée
                }
            }
        } catch (IOException e) {
            plugin.getLogger().warning("Lecture de chat-blocked.jsonl impossible : " + e);
        }
        return arr;
    }

    // ------------------------------------------------------------------ mutes

    public boolean isMuted(UUID id) {
        MuteEntry m = mutes.get(id);
        if (m == null) return false;
        if (m.until() != Long.MAX_VALUE && m.until() <= System.currentTimeMillis()) {
            mutes.remove(id);
            saveMutes();
            return false;
        }
        return true;
    }

    public MuteEntry mute(UUID id, String name, long durationMs, String reason, String by) {
        long until = durationMs <= 0 ? Long.MAX_VALUE : System.currentTimeMillis() + durationMs;
        MuteEntry m = new MuteEntry(name, until, reason, by);
        mutes.put(id, m);
        sMuted.incrementAndGet();
        saveMutes();
        plugin.journal().log("mute", name, id, null, J.o("until", until == Long.MAX_VALUE ? "permanent" : String.valueOf(until),
                "reason", reason, "by", by));
        return m;
    }

    public boolean unmute(UUID id, String by) {
        MuteEntry m = mutes.remove(id);
        if (m == null) return false;
        saveMutes();
        plugin.journal().log("unmute", m.name(), id, null, J.o("by", by));
        return true;
    }

    public Map<UUID, MuteEntry> mutes() {
        mutes.keySet().removeIf(id -> !isMuted(id));
        return mutes;
    }

    private void loadMutes() {
        try {
            if (!Files.exists(mutesFile)) return;
            Map<String, MuteEntry> m = gson.fromJson(Files.readString(mutesFile, StandardCharsets.UTF_8),
                    new TypeToken<Map<String, MuteEntry>>() {}.getType());
            if (m != null) m.forEach((k, v) -> mutes.put(UUID.fromString(k), v));
        } catch (IOException | RuntimeException e) {
            plugin.getLogger().warning("mutes.json illisible : " + e);
        }
    }

    private synchronized void saveMutes() {
        try {
            Files.createDirectories(mutesFile.getParent());
            Map<String, MuteEntry> m = new LinkedHashMap<>();
            mutes.forEach((k, v) -> m.put(k.toString(), v));
            Files.writeString(mutesFile, gson.toJson(m), StandardCharsets.UTF_8);
        } catch (IOException e) {
            plugin.getLogger().warning("Écriture de mutes.json impossible : " + e);
        }
    }

    public void save() {
        saveMutes();
    }

    // ------------------------------------------------------------------ chat

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onChat(AsyncChatEvent e) {
        if (!enabled) return;
        Player p = e.getPlayer();
        if (p.hasPermission("argus.bypass")) return;
        sMessages.incrementAndGet();
        String text = PlainTextComponentSerializer.plainText().serialize(e.message());

        MuteEntry m = mutes.get(p.getUniqueId());
        if (m != null && isMuted(p.getUniqueId())) {
            e.setCancelled(true);
            long rem = m.until() == Long.MAX_VALUE ? -1 : m.until() - System.currentTimeMillis();
            p.sendMessage(Msg.prefixed(plugin, "chat-muted", Map.of("remaining", rem < 0 ? "indéfiniment" : Msg.duration(rem),
                    "reason", m.reason())));
            plugin.journal().log("chat_blocked", p, J.o("message", text, "source", "mute", "category", "muted"));
            return;
        }

        Decision d = evaluate(p.getUniqueId(), p.getName(), text, true, e.signedMessage(),
                conversation(p.getUniqueId(), p.getName(), text));
        if (d.block()) {
            e.setCancelled(true);
            afterBlock(p.getUniqueId(), p.getName(), text, d);
        } else {
            synchronized (said) {
                said.addLast(new Said(p.getUniqueId(), p.getName(), text, System.currentTimeMillis()));
                while (said.size() > 12) said.pollFirst();
            }
        }
    }

    /**
     * Derniers messages des AUTRES joueurs dans le chat public, pour juger une réponse courte ("bien fait", "toi
     * aussi") : au plus trois, récents. Vide pour un message long, qui se comprend seul : une conversation sans
     * rapport faisait changer le verdict. Le pseudo du joueur jugé y est remplacé par « [le joueur jugé] ».
     */
    private List<String> conversation(UUID self, String selfName, String text) {
        if (!convoEnabled || text.trim().split("\\s+").length > convoMaxWords) return List.of();
        long now = System.currentTimeMillis();
        List<String> l = new ArrayList<>();
        String me = "(?i)" + java.util.regex.Pattern.quote(selfName);
        synchronized (said) {
            for (Said s : said) {
                if (s.id().equals(self) || now - s.at() > convoMaxAgeSec * 1000L) continue;
                String t = s.text().replaceAll(me, "[le joueur jugé]").replace("\n", " ");
                l.add(s.name() + " : " + (t.length() > 160 ? t.substring(0, 160) + "…" : t));
            }
        }
        return l.size() > 3 ? new ArrayList<>(l.subList(l.size() - 3, l.size())) : l;
    }

    /**
     * Cœur de la modération. {@code hold} = true : peut attendre l'IA (thread asynchrone du chat uniquement).
     * Sans effet de bord sauf l'historique anti-flood quand {@code hold} est vrai.
     */
    public Decision evaluate(UUID id, String name, String text, boolean hold) {
        return evaluate(id, name, text, hold, null);
    }

    /** Pas la peine de déranger l'IA pour "gg", "ok", des coordonnées, etc. */
    private static boolean worthAsking(String text) {
        int letters = 0;
        for (char ch : text.toCharArray()) if (Character.isLetter(ch)) letters++;
        return letters >= 4;
    }

    public Decision evaluate(UUID id, String name, String text, boolean hold, SignedMessage signed) {
        return evaluate(id, name, text, hold, signed, List.of());
    }

    public Decision evaluate(UUID id, String name, String text, boolean hold, SignedMessage signed, List<String> convo) {
        long now = System.currentTimeMillis();
        Hist h = hist.computeIfAbsent(id, k -> new Hist());
        if (hold) {
            synchronized (h) {
                h.times.addLast(now);
                while (!h.times.isEmpty() && now - h.times.peekFirst() > floodSecs * 1000L) h.times.pollFirst();
                if (h.times.size() > floodMax)
                    return new Decision(true, "rules", "spam", 1, "trop de messages d'affilée", "flood", null);
                while (!h.textTimes.isEmpty() && now - h.textTimes.peekFirst() > repeatSecs * 1000L) {
                    h.textTimes.pollFirst();
                    h.texts.pollFirst();
                }
                for (String prev : h.texts)
                    if (ChatFilter.similarity(prev, text) >= repeatSim && text.length() > 3)
                        return new Decision(true, "rules", "spam", 1, "message répété", "repeat", null);
            }
        }

        ChatFilter.Result r = filter.analyze(text);
        if (r.block()) return new Decision(true, "rules", r.category(), r.severity(), r.reason(), r.matched(), null);

        // Message déjà relu par un juge plus fort : son verdict prime sur l'IA, qui n'est plus consultée.
        // Exception : un message « autorisé » qui suit des messages bloqués est rendu à l'IA, car une phrase acceptable
        // seule peut prolonger un acharnement.
        Boolean reviewed = review.verdict(text);
        if (reviewed != null && (reviewed || ai == null || !hostile(context(h)))) {
            if (reviewed) return new Decision(true, "review", "insult", 2, "message jugé inapproprié à la relecture", "", null);
            if (hold) remember(h, text, now);
            return new Decision(false, "review", "ok", 0, "message autorisé à la relecture", "", null);
        }

        AiClient client = ai;
        if (client != null && !scope.equals("off") && (r.suspicious() || (scope.equals("all") && worthAsking(text)))) {
            List<String> ctx = context(h);
            CompletableFuture<Asked> f = askAi(client, name, text, ctx, convo);
            if (hold) {
                try {
                    Asked a = f.get(holdMs, TimeUnit.MILLISECONDS);
                    AiClient.Verdict v = a.v();
                    Decision d = fromAi(v);
                    review.record(name, text, shown(a), r, v, d.block());
                    if (d.category().equals("distress")) distress(client, id, name, text, v, shown(a));
                    if (!d.block()) remember(h, text, now);
                    else checkAlone(client, id, name, text, a);
                    return d;
                } catch (TimeoutException te) {
                    sAiTimeouts.incrementAndGet();
                    // Fail-open : le message passe, mais le verdict tardif sera appliqué.
                    f.thenAccept(a -> {
                        AiClient.Verdict v = a.v();
                        Decision d = fromAi(v);
                        review.record(name, text, shown(a), r, v, d.block());
                        if (d.category().equals("distress")) distress(client, id, name, text, v, shown(a));
                        if (d.block()) {
                            sLate.incrementAndGet();
                            checkAlone(client, id, name, text, a);
                            try {
                                if (signed != null && signed.canDelete()) Bukkit.getServer().deleteMessage(signed);
                            } catch (RuntimeException ignored) {
                                // message déjà affiché : la sanction s'applique quand même
                            }
                            afterBlock(id, name, text, d);
                        }
                    });
                } catch (Exception ex) {
                    sAiErrors.incrementAndGet();
                }
            } else {
                try {
                    return fromAi(f.get(10, TimeUnit.SECONDS).v());
                } catch (Exception ex) {
                    return new Decision(false, "ai", "error", 0, "IA indisponible : " + ex.getMessage(), "", null);
                }
            }
        }
        if (hold) remember(h, text, now);
        return Decision.allow();
    }

    private void remember(Hist h, String text, long now) {
        synchronized (h) {
            h.texts.addLast(text);
            h.textTimes.addLast(now);
            while (h.texts.size() > 5) {
                h.texts.pollFirst();
                h.textTimes.pollFirst();
            }
        }
        note(h, text, false, now);
    }

    /** Ajoute un message au contexte que verra l'IA pour les suivants. */
    private void note(Hist h, String text, boolean blocked, long now) {
        // Seuls comptent pour l'IA les messages bloqués et ceux adressés à quelqu'un (ou qui citent un joueur
        // connecté). Les autres gardent leur place dans la fenêtre (trois messages anodins effacent un passé
        // hostile) mais ne sont pas transmis : "" sert de marque.
        boolean relevant = blocked || ChatFilter.addressed(text) || mentionsPlayer(text);
        String line = !relevant ? "" : (blocked ? CTX_BLOCKED : "") + (text.length() > 160 ? text.substring(0, 160) + "…" : text);
        synchronized (h) {
            h.ctx.addLast(line);
            h.ctxTimes.addLast(now);
            while (h.ctx.size() > CTX_SIZE) {
                h.ctx.pollFirst();
                h.ctxTimes.pollFirst();
            }
        }
    }

    /** Les derniers messages du joueur (10 minutes au plus), y compris ceux que la modération a bloqués. */
    private List<String> context(Hist h) {
        long now = System.currentTimeMillis();
        synchronized (h) {
            while (!h.ctxTimes.isEmpty() && now - h.ctxTimes.peekFirst() > CTX_MAX_AGE_MS) {
                h.ctxTimes.pollFirst();
                h.ctx.pollFirst();
            }
            List<String> l = new ArrayList<>();
            for (String c : h.ctx) if (!c.isEmpty()) l.add(c);
            return l;
        }
    }

    private static boolean mentionsPlayer(String text) {
        String low = text.toLowerCase(Locale.ROOT);
        for (Player o : Bukkit.getOnlinePlayers())
            if (o.getName().length() >= 3 && low.contains(o.getName().toLowerCase(Locale.ROOT))) return true;
        return false;
    }

    private static boolean hostile(List<String> ctx) {
        for (String c : ctx) if (c.startsWith(CTX_BLOCKED)) return true;
        return false;
    }

    /**
     * Blocage par l'IA d'un message qui avait un contexte : on repose la question SANS contexte, en arrière-plan,
     * pour savoir si le message aurait été bloqué seul. Le résultat est écrit avec le blocage (afterBlock).
     */
    private void checkAlone(AiClient client, UUID id, String name, String text, Asked a) {
        if (a.ctx().isEmpty() && a.convo().isEmpty()) return;
        CompletableFuture<AiClient.Verdict> alone = askOne(client, name, text, List.of(), List.of()).thenApply(Asked::v)
                .orTimeout(8, TimeUnit.SECONDS).exceptionally(t -> null);
        ctxChecks.put(id + "|" + text, new CtxCheck(a.ctx(), a.convo(), alone));
    }

    /** Ce que l'IA a vu en plus du message, pour la file de relecture : contexte du joueur, ou conversation. */
    private static List<String> shown(Asked a) {
        if (a.convo().isEmpty()) return a.ctx();
        List<String> l = new ArrayList<>(a.ctx());
        for (String c : a.convo()) l.add("(chat) " + c);
        return l;
    }

    /**
     * Joueur qui exprime son propre mal-être : son message passe et il n'est pas sanctionné, mais le staff est
     * prévenu tout de suite et l'événement est gardé (journal et chat-blocked.jsonl, type « distress »).
     */
    private void distress(AiClient client, UUID id, String name, String text, AiClient.Verdict v, List<String> ctx) {
        if (ctx.isEmpty()) {
            distress(id, name, text, v);
            return;
        }
        // Avec un contexte, le modèle colle parfois « détresse » sur un message anodin : on vérifie le message seul.
        client.classify(name, text, List.of()).orTimeout(8, TimeUnit.SECONDS).exceptionally(t -> null).thenAccept(alone -> {
            if (alone == null || "error".equals(alone.category()) || "distress".equals(alone.category()))
                distress(id, name, text, v);
        });
    }

    private void distress(UUID id, String name, String text, AiClient.Verdict v) {
        plugin.journal().log("chat_distress", name, id, null, J.o("message", text, "reason", v.reason()));
        persist("distress", name, J.o("message", text, "reason", v.reason()));
        plugin.alertStaff(Msg.prefixed(plugin, "alert-chat", Map.of("player", name, "source", "ia",
                "category", "détresse, à contacter", "text", text.length() > 120 ? text.substring(0, 120) + "…" : text)));
        plugin.getLogger().info("[Chat] Détresse possible de " + name + " : message laissé passer, staff prévenu.");
    }

    private Decision fromAi(AiClient.Verdict v) {
        boolean ok = v.flagged() && v.confidence() >= minConf && v.severity() >= minSeverity;
        return new Decision(ok, "ai", v.category(), v.severity(), v.reason(), "", v);
    }

    /**
     * Interroge l'IA. Le contexte du joueur et la conversation ne sont jamais donnés ensemble (leur mélange faisait
     * bloquer des messages anodins) : s'il y a les deux, on juge d'abord avec le contexte seul, puis, si le message
     * passe, avec la conversation seule ; un blocage ou une détresse vus à la seconde question l'emportent.
     */
    private CompletableFuture<Asked> askAi(AiClient client, String player, String text, List<String> ctx, List<String> convo) {
        CompletableFuture<Asked> first;
        if (ctx.isEmpty() || convo.isEmpty()) first = askOne(client, player, text, ctx, convo);
        // Réponse d'un ou deux mots ("toi aussi", "bien fait", "pareil") : son sens vient entièrement de ce à quoi
        // elle répond, la conversation prime sur le passé du joueur.
        else if (text.trim().split("\\s+").length <= 2) first = askOne(client, player, text, List.of(), convo);
        else first = askOne(client, player, text, ctx, List.of()).thenCompose(a -> {
            if (fromAi(a.v()).block() || "error".equals(a.v().category())) return CompletableFuture.completedFuture(a);
            return askOne(client, player, text, List.of(), convo)
                    .thenApply(b -> fromAi(b.v()).block() || "distress".equals(b.v().category()) ? b : a);
        });
        return first.thenCompose(a -> secondLook(client, player, text, a, convo));
    }

    /**
     * Second regard sur un blocage où le passé du joueur (son contexte) a été montré à l'IA : après un message bloqué,
     * elle soupçonne de l'ironie partout et bloquait « bravo, bien joué » ou « nice base ». On rejuge le message seul :
     * <ul>
     * <li>hostile même seul : le blocage tient, sauf si la conversation l'innocente (« prépare-toi à mourir » après
     * « on fait un duel ? ») ;</li>
     * <li>acceptable seul, donc bloqué à cause du passé : le blocage ne tient que si le message, pris seul, est
     * taquin ou hostile (acharnement) ; amical ou neutre au premier degré, il passe (« bravo, bien joué », « bon je
     * vais miner »). Prix accepté : une menace voilée tournée en amabilité ou en banalité (« dors bien cette nuit »,
     * « on se voit à ta ferme ») passe ; la menace franche qui la précédait, elle, a été bloquée.</li>
     * </ul>
     */
    private CompletableFuture<Asked> secondLook(AiClient client, String player, String text, Asked a, List<String> convo) {
        if (a.ctx().isEmpty() || !fromAi(a.v()).block()) return CompletableFuture.completedFuture(a);
        return askOne(client, player, text, List.of(), List.of()).thenCompose(al -> {
            AiClient.Verdict alone = al.v();
            if ("error".equals(alone.category())) return CompletableFuture.completedFuture(a);
            if (fromAi(alone).block()) {
                if (convo.isEmpty()) return CompletableFuture.completedFuture(a);
                return askOne(client, player, text, List.of(), convo).thenApply(b -> {
                    if (fromAi(b.v()).block()) return a;
                    cleared(player, text, "la conversation l'explique");
                    return b;
                });
            }
            return client.tone(text).exceptionally(t -> "").thenApply(tone -> {
                // Le contexte ne peut aggraver qu'un message qui pique déjà un peu par lui-même.
                if (!"amical".equals(tone) && !"neutre".equals(tone)) return a;
                cleared(player, text, tone + " au premier degré");
                return new Asked(alone, List.of(), List.of());
            });
        });
    }

    private void cleared(String player, String text, String why) {
        sCleared.incrementAndGet();
        plugin.journal().log("chat_context_cleared", player, null, null, J.o("message", text, "why", why));
    }

    private CompletableFuture<Asked> askOne(AiClient client, String player, String text, List<String> ctx, List<String> convo) {
        // Le verdict dépend de ce qu'on montre : un même texte peut passer seul et être bloqué après des messages hostiles.
        String key = ChatFilter.squash(ChatFilter.normalize(text)) + "\u0001" + String.join("\u0001", ctx)
                + "\u0002" + String.join("\u0001", convo);
        Object[] hit = cache.get(key);
        if (hit != null && System.currentTimeMillis() - (long) hit[1] < 600_000L) {
            sCacheHits.incrementAndGet();
            return CompletableFuture.completedFuture(new Asked((AiClient.Verdict) hit[0], ctx, convo));
        }
        if (inflight.get() >= maxQueue) {
            sDropped.incrementAndGet();
            return CompletableFuture.completedFuture(new Asked(AiClient.failure("file d'attente IA pleine", 0, client.name()), ctx, convo));
        }
        inflight.incrementAndGet();
        sAiCalls.incrementAndGet();
        return client.classify(player, text, ctx, convo).whenComplete((v, t) -> {
            inflight.decrementAndGet();
            if (v != null) {
                sAiLatency.addAndGet(v.latencyMs());
                if ("error".equals(v.category())) {
                    sAiErrors.incrementAndGet();
                    plugin.getLogger().warning("IA chat : " + v.reason());
                } else cache.put(key, new Object[]{v, System.currentTimeMillis()});
            }
        }).thenApply(v -> new Asked(v, ctx, convo));
    }

    // ------------------------------------------------------------------ sanctions

    private void afterBlock(UUID id, String name, String text, Decision d) {
        afterBlock(id, name, text, d, "");
    }

    /** @param origin "" pour le chat public, sinon d'où vient le texte : "panneau", "/msg", "/me"… (noté dans les traces) */
    private void afterBlock(UUID id, String name, String text, Decision d, String origin) {
        if (d.source().equals("ai")) sBlockedAi.incrementAndGet();
        else sBlockedRules.incrementAndGet();
        CtxCheck check = d.source().equals("ai") ? ctxChecks.remove(id + "|" + text) : null;
        if (check == null) recordBlock(id, name, text, d, null, null, origin);
        else check.alone().thenAccept(v -> recordBlock(id, name, text, d, check, v, origin));

        Player p = Bukkit.getPlayer(id);
        String reason = (d.reason().isBlank() ? d.category() : d.reason()).replaceAll("[.\\s]+$", "");
        boolean strike = d.severity() >= 2;
        Hist h = hist.computeIfAbsent(id, k -> new Hist());
        long now = System.currentTimeMillis();
        if (!"flood".equals(d.matched()) && !"repeat".equals(d.matched())) note(h, text, true, now);
        if (!strike) {
            synchronized (h) {
                if (now - h.minorAt > 60_000) h.minor = 0;
                h.minorAt = now;
                if (++h.minor >= 3) {
                    h.minor = 0;
                    strike = true;
                }
            }
        }
        String where = origin.isEmpty() ? reason : reason + " (" + origin + ")";
        if (p != null && !strike) p.sendMessage(Msg.prefixed(plugin, "chat-blocked", Map.of("reason", where)));
        if (strike) addStrike(id, name, d.severity() >= 3 ? 2 : 1, where);
    }

    /**
     * Trace d'un blocage : journal, chat-blocked.jsonl et alerte au staff. Pour un blocage par l'IA avec contexte,
     * ou conversation, {@code check} les porte et {@code alone} est le verdict du même message jugé seul (null si indisponible) :
     * on en tire « cause » = message | contexte | conversation.
     */
    private void recordBlock(UUID id, String name, String text, Decision d, CtxCheck check, AiClient.Verdict alone,
                             String origin) {
        String shown = origin.isEmpty() ? text : "[" + origin + "] " + text;
        JsonObject data = J.o("message", shown, "source", d.source(), "category", d.category(),
                "severity", d.severity(), "reason", d.reason(), "matched", d.matched());
        if (!origin.isEmpty()) data.addProperty("origin", origin);
        String cause = null;
        if (check != null) {
            if (!check.ctx().isEmpty()) data.add("context", J.arr(check.ctx()));
            if (!check.convo().isEmpty()) data.add("conversation", J.arr(check.convo()));
            if (alone != null && !"error".equals(alone.category())) {
                boolean aloneBlocked = fromAi(alone).block();
                cause = aloneBlocked ? "message" : check.convo().isEmpty() ? "contexte" : "conversation";
                data.addProperty("cause", cause);
                data.addProperty("alone", aloneBlocked ? "bloqué aussi" : "serait passé");
                if (!aloneBlocked) data.addProperty("alone_reason", alone.reason());
            }
            data.addProperty("hostile_context", hostile(check.ctx()));
        }
        plugin.journal().log("chat_blocked", name, id, null, data.deepCopy());
        persist("blocked", name, data);
        plugin.alertStaff(Msg.prefixed(plugin, "alert-chat", Map.of("player", name, "source", d.source(),
                "category", d.category() + (cause == null || cause.equals("message") ? "" : ", à cause de : " + cause),
                "text", shown.length() > 120 ? shown.substring(0, 120) + "…" : shown)));
    }

    private void addStrike(UUID id, String name, int amount, String reason) {
        Hist h = hist.computeIfAbsent(id, k -> new Hist());
        int n;
        synchronized (h) {
            long now = System.currentTimeMillis();
            if (now - h.lastStrike > decayMin * 60_000L) h.strikes = 0;
            h.lastStrike = now;
            h.strikes += amount;
            n = h.strikes;
        }
        Map.Entry<Integer, String> en = ladder.floorEntry(n);
        String action = en == null ? "warn" : en.getValue();
        plugin.journal().log("chat_strike", name, id, null, J.o("strikes", n, "action", action, "reason", reason));
        persist("strike", name, J.o("strikes", n, "action", action, "reason", reason));
        Player p = Bukkit.getPlayer(id);
        if (action.startsWith("mute:")) {
            long ms = Msg.parseDuration(action.substring(5));
            if (ms <= 0) ms = 5 * 60_000L;
            mute(id, name, ms, reason, "auto");
            if (p != null) p.sendMessage(Msg.prefixed(plugin, "chat-mute-applied", Map.of("duration", Msg.duration(ms), "reason", reason)));
        } else if (action.equals("kick")) {
            if (p != null) plugin.tracker().onPlayer(p, () -> {
                p.kick(Msg.get(plugin, "chat-kick", Map.of()));
                return true;
            });
        } else if (p != null) {
            p.sendMessage(Msg.prefixed(plugin, "chat-warn", Map.of("reason", reason, "strikes", n)));
        }
    }

    public int strikes(UUID id) {
        Hist h = hist.get(id);
        return h == null ? 0 : h.strikes;
    }

    public void clearStrikes(UUID id) {
        Hist h = hist.get(id);
        if (h != null) h.strikes = 0;
    }

    // ------------------------------------------------------------------ commandes privées & panneaux (règles seulement)

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onCommand(PlayerCommandPreprocessEvent e) {
        if (!enabled || filterCommands.isEmpty()) return;
        String msg = e.getMessage();
        int sp = msg.indexOf(' ');
        if (sp < 0) return;
        String label = msg.substring(1, sp).toLowerCase(Locale.ROOT);
        int colon = label.indexOf(':');
        if (colon >= 0) label = label.substring(colon + 1);
        if (!filterCommands.contains(label)) return;
        Player p = e.getPlayer();
        if (p.hasPermission("argus.bypass")) return;
        if (isMuted(p.getUniqueId())) {
            e.setCancelled(true);
            p.sendMessage(Msg.prefixed(plugin, "chat-blocked", Map.of("reason", "tu es muet")));
            return;
        }
        ChatFilter.Result r = filter.analyze(msg.substring(sp + 1));
        if (r.block()) {
            e.setCancelled(true);
            afterBlock(p.getUniqueId(), p.getName(), msg, new Decision(true, "rules", r.category(), r.severity(), r.reason(), r.matched(), null));
            return;
        }

        // Même jugement que le chat public (relecture, IA, contexte). L'événement est synchrone : on retient la
        // commande, on juge en arrière-plan (moins d'une seconde) puis on la relance si le message est accepté.
        // performCommand ne repasse pas par cet événement.
        if (ai == null || scope.equals("off")) return;
        String body = msg.substring(sp + 1).trim();
        if (TARGETED.contains(label)) { // "/msg Pseudo texte" : le pseudo du destinataire n'est pas le message
            int sp2 = body.indexOf(' ');
            if (sp2 < 0) return;
            body = body.substring(sp2 + 1).trim();
        }
        if (!r.suspicious() && !(scope.equals("all") && worthAsking(body))) return;
        e.setCancelled(true);
        final String text = body, command = msg.substring(1), origin = "/" + label;
        final UUID id = p.getUniqueId();
        final String name = p.getName();
        Bukkit.getAsyncScheduler().runNow(plugin, task -> {
            Decision d;
            try {
                d = evaluate(id, name, text, true, null);
            } catch (RuntimeException ex) {
                d = Decision.allow();
            }
            if (d.block()) afterBlock(id, name, text, d, origin);
            else p.getScheduler().run(plugin, t -> p.performCommand(command), null);
        });
    }

    /** Commandes privées dont le premier argument est le destinataire. */
    private static final java.util.Set<String> TARGETED = java.util.Set.of("msg", "tell", "w", "whisper", "t", "m", "pm");

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onSign(SignChangeEvent e) {
        if (!enabled || !filterSigns) return;
        Player p = e.getPlayer();
        if (p.hasPermission("argus.bypass")) return;
        StringBuilder sb = new StringBuilder();
        for (var line : e.lines()) sb.append(PlainTextComponentSerializer.plainText().serialize(line)).append(' ');
        ChatFilter.Result r = filter.analyze(sb.toString());
        if (r.block()) {
            e.setCancelled(true);
            afterBlock(p.getUniqueId(), p.getName(), sb.toString().trim().replaceAll("\\s+", " "),
                    new Decision(true, "rules", r.category(), r.severity(), r.reason(), r.matched(), null), "panneau");
            return;
        }

        // Même jugement que le chat (relecture, IA, contexte). L'événement est synchrone : le panneau est posé, le
        // verdict arrive juste après, et un texte refusé est effacé du panneau.
        String text = sb.toString().trim().replaceAll("\\s+", " ");
        if (ai == null || scope.equals("off") || !(r.suspicious() || (scope.equals("all") && worthAsking(text)))) return;
        final UUID id = p.getUniqueId();
        final String name = p.getName();
        final org.bukkit.block.Block block = e.getBlock();
        final org.bukkit.block.sign.Side side = e.getSide();
        Bukkit.getAsyncScheduler().runNow(plugin, task -> {
            Decision d;
            try {
                d = judgeAsync(id, name, text);
            } catch (RuntimeException ex) {
                return;
            }
            if (!d.block()) return;
            afterBlock(id, name, text, d, "panneau");
            Bukkit.getRegionScheduler().run(plugin, block.getLocation(), t -> {
                if (!(block.getState() instanceof org.bukkit.block.Sign sign)) return;
                for (int i = 0; i < 4; i++) sign.getSide(side).line(i, net.kyori.adventure.text.Component.empty());
                sign.update();
            });
        });
    }

    // ------------------------------------------------------------------ pseudos, livres, enclumes

    /** Les règles sur un texte qui n'est pas du chat : on ignore le « spam » (charabia, majuscules, répétitions). */
    private ChatFilter.Result rulesNoSpam(String text) {
        ChatFilter.Result r = filter.analyze(text);
        return r.block() && r.category().equals("spam") ? null : r;
    }

    /**
     * Pseudo injurieux : refusé à la connexion si les règles ou l'IA sont formelles ; en cas de simple doute de l'IA
     * le joueur entre et le staff est prévenu. Les op et les pseudos de chat.name-allow ne sont jamais refusés.
     * L'événement est asynchrone : on peut attendre l'IA (3 s au plus, sinon le joueur entre).
     */
    @EventHandler(priority = EventPriority.NORMAL)
    public void onPreLogin(org.bukkit.event.player.AsyncPlayerPreLoginEvent e) {
        if (!enabled || !filterNames || e.getLoginResult() != org.bukkit.event.player.AsyncPlayerPreLoginEvent.Result.ALLOWED) return;
        String name = e.getName(), key = name.toLowerCase(Locale.ROOT);
        if (nameAllow.contains(key)) return;
        UUID id = e.getPlayerProfile().getId() != null ? e.getPlayerProfile().getId() : e.getUniqueId();
        try {
            if (Bukkit.getOfflinePlayer(id).isOp()) return;
        } catch (RuntimeException ignored) {
        }
        String verdict = nameVerdicts.get(key);
        String source = "cache";
        if (verdict == null) {
            String split = ChatFilter.splitName(name);
            ChatFilter.Result r = rulesNoSpam(name);
            if (r == null || !r.block()) r = rulesNoSpam(split);
            if (r != null && r.block()) {
                verdict = r.reason() + (r.matched().isBlank() ? "" : " (« " + r.matched() + " »)");
                source = "rules";
            } else {
                verdict = "";
                AiClient client = ai;
                if (client != null && !scope.equals("off")) {
                    try {
                        AiClient.Verdict v = client.nameCheck(name, split).get(3, TimeUnit.SECONDS);
                        if ("error".equals(v.category())) return; // IA indisponible : on n'enregistre rien, on rejugera
                        if (v.flagged()) verdict = (v.severity() >= 2 ? "" : "?") + v.reason();
                        source = "ai";
                    } catch (Exception ex) {
                        return;
                    }
                }
            }
            nameVerdicts.put(key, verdict);
        }
        if (verdict.isEmpty()) return;
        boolean doubt = verdict.startsWith("?");
        String reason = doubt ? verdict.substring(1) : verdict;
        boolean refuse = nameRefuse && !doubt;
        JsonObject data = J.o("message", "[pseudo] " + name, "origin", "pseudo", "source", source, "category", "name",
                "severity", doubt ? 1 : 2, "reason", reason, "refused", refuse);
        plugin.journal().log(refuse ? "name_refused" : "name_flagged", name, id, null, data.deepCopy());
        persist("blocked", name, data);
        plugin.alertStaff(Msg.prefixed(plugin, "alert-chat", Map.of("player", name, "source", source,
                "category", refuse ? "pseudo refusé" : "pseudo douteux, entrée autorisée", "text", reason)));
        plugin.getLogger().info("[Chat] Pseudo " + (refuse ? "refusé" : "signalé") + " : " + name + " — " + reason);
        if (refuse) e.disallow(org.bukkit.event.player.AsyncPlayerPreLoginEvent.Result.KICK_OTHER,
                Msg.get(plugin, "name-refused", Map.of("reason", reason.replaceAll("[.\\s]+$", ""))));
    }

    private static final UUID NO_CONTEXT = new UUID(0, 1);

    private static String plain(net.kyori.adventure.text.Component c) {
        return c == null ? "" : PlainTextComponentSerializer.plainText().serialize(c);
    }

    /** Jugement complet (règles, relecture, IA) d'un texte qui n'est pas du chat, hors du fil du serveur. */
    private Decision judgeAsync(UUID id, String name, String text) {
        String shortText = text.length() > 1500 ? text.substring(0, 1500) : text;
        ChatFilter.Result r = filter.analyze(shortText);
        // Identité neutre : un nom d'objet, un livre ou un panneau ne « prolonge » pas une dispute du chat, on le juge
        // sans le passé du joueur (sinon « Bâton magique » était refusé après un message bloqué).
        Decision d = evaluate(NO_CONTEXT, name, shortText, false);
        if (d.block() && d.source().equals("rules") && d.category().equals("spam")) return Decision.allow();
        if (d.ai() != null) review.record(name, shortText, List.of(), r, d.ai(), d.block());
        return d;
    }

    /**
     * Livres : les règles refusent l'écriture tout de suite ; l'IA juge juste après et, si elle refuse, le livre
     * retrouve son contenu précédent.
     */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBook(org.bukkit.event.player.PlayerEditBookEvent e) {
        if (!enabled || !filterBooks) return;
        Player p = e.getPlayer();
        if (p.hasPermission("argus.bypass")) return;
        org.bukkit.inventory.meta.BookMeta now = e.getNewBookMeta(), before = e.getPreviousBookMeta();
        StringBuilder sb = new StringBuilder();
        if (e.isSigning() && now.hasTitle()) sb.append("Titre : ").append(plain(now.title())).append(" / ");
        for (var page : now.pages()) {
            String t = plain(page).replaceAll("\\s+", " ").trim();
            if (!t.isEmpty()) sb.append(t).append(" / ");
        }
        String text = sb.toString().replaceAll("[ /]+$", "");
        if (text.isBlank()) return;
        ChatFilter.Result r = rulesNoSpam(text);
        if (r != null && r.block()) {
            e.setCancelled(true);
            afterBlock(p.getUniqueId(), p.getName(), text.length() > 300 ? text.substring(0, 300) + "…" : text,
                    new Decision(true, "rules", r.category(), r.severity(), r.reason(), r.matched(), null), "livre");
            return;
        }
        if (ai == null || scope.equals("off") || !worthAsking(text)) return;
        final UUID id = p.getUniqueId();
        final String name = p.getName();
        final int slot = e.getSlot();
        final org.bukkit.inventory.meta.BookMeta previous = before.clone(), written = now.clone();
        Bukkit.getAsyncScheduler().runNow(plugin, task -> {
            Decision d;
            try {
                d = judgeAsync(id, name, text);
            } catch (RuntimeException ex) {
                return;
            }
            if (!d.block()) return;
            afterBlock(id, name, text.length() > 300 ? text.substring(0, 300) + "…" : text, d, "livre");
            p.getScheduler().run(plugin, t -> {
                var inv = p.getInventory();
                int found = -1;
                for (int i : new int[]{slot, inv.getHeldItemSlot(), 40}) {
                    if (i < 0 || i >= inv.getSize()) continue;
                    var it = inv.getItem(i);
                    if (it != null && it.getItemMeta() instanceof org.bukkit.inventory.meta.BookMeta bm && bm.pages().equals(written.pages())) {
                        found = i;
                        break;
                    }
                }
                if (found < 0) for (int i = 0; i < inv.getSize(); i++) {
                    var it = inv.getItem(i);
                    if (it != null && it.getItemMeta() instanceof org.bukkit.inventory.meta.BookMeta bm && bm.pages().equals(written.pages())) {
                        found = i;
                        break;
                    }
                }
                if (found < 0) {
                    plugin.getLogger().warning("[Chat] Livre refusé de " + name + " : introuvable dans l'inventaire, contenu non retiré.");
                    return;
                }
                var back = new org.bukkit.inventory.ItemStack(org.bukkit.Material.WRITABLE_BOOK, inv.getItem(found).getAmount());
                back.setItemMeta(previous);
                inv.setItem(found, back);
            }, null);
        });
    }

    /**
     * Enclume : nom donné à un objet. Les règles refusent le retrait de l'objet renommé ; l'IA juge juste après et,
     * si elle refuse, le nom est retiré des objets du joueur qui le portent.
     */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onAnvil(org.bukkit.event.inventory.InventoryClickEvent e) {
        if (!enabled || !filterAnvils || e.getRawSlot() != 2) return;
        if (!(e.getView() instanceof org.bukkit.inventory.view.AnvilView view) || !(e.getWhoClicked() instanceof Player p)) return;
        if (p.hasPermission("argus.bypass")) return;
        var result = e.getCurrentItem();
        if (result == null || result.getType().isAir()) return;
        String text = view.getRenameText() == null ? "" : view.getRenameText().trim();
        if (text.isEmpty()) return;
        var input = e.getInventory().getItem(0);
        if (input != null && input.hasItemMeta() && text.equals(plain(input.getItemMeta().customName()))) return; // pas un renommage
        ChatFilter.Result r = rulesNoSpam(text);
        if (r != null && r.block()) {
            e.setCancelled(true);
            afterBlock(p.getUniqueId(), p.getName(), text,
                    new Decision(true, "rules", r.category(), r.severity(), r.reason(), r.matched(), null), "enclume");
            return;
        }
        if (ai == null || scope.equals("off") || !worthAsking(text)) return;
        final UUID id = p.getUniqueId();
        final String name = p.getName();
        Bukkit.getAsyncScheduler().runNow(plugin, task -> {
            Decision d;
            try {
                d = judgeAsync(id, name, text);
            } catch (RuntimeException ex) {
                return;
            }
            if (!d.block()) return;
            afterBlock(id, name, text, d, "enclume");
            p.getScheduler().run(plugin, t -> {
                var inv = p.getInventory();
                for (int i = 0; i < inv.getSize(); i++) {
                    var it = inv.getItem(i);
                    if (it == null || !it.hasItemMeta()) continue;
                    var meta = it.getItemMeta();
                    if (!text.equals(plain(meta.customName()))) continue;
                    meta.customName(null);
                    it.setItemMeta(meta);
                    inv.setItem(i, it);
                }
                var cur = p.getItemOnCursor();
                if (cur != null && cur.hasItemMeta() && text.equals(plain(cur.getItemMeta().customName()))) {
                    var meta = cur.getItemMeta();
                    meta.customName(null);
                    cur.setItemMeta(meta);
                    p.setItemOnCursor(cur);
                }
            }, null);
        });
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent e) {
        Hist h = hist.get(e.getPlayer().getUniqueId());
        if (h != null) synchronized (h) {
            h.times.clear();
        }
    }

    // ------------------------------------------------------------------ stats

    public JsonObject stats() {
        long calls = sAiCalls.get();
        return J.o("enabled", enabled, "ai_backend", aiName(), "ai_scope", scope,
                "messages_seen", sMessages.get(), "blocked_by_rules", sBlockedRules.get(), "blocked_by_ai", sBlockedAi.get(),
                "ai_calls", calls, "ai_cache_hits", sCacheHits.get(), "ai_timeouts_fail_open", sAiTimeouts.get(),
                "ai_errors", sAiErrors.get(), "ai_dropped_queue_full", sDropped.get(), "late_verdicts_applied", sLate.get(), "context_blocks_cleared", sCleared.get(),
                "ai_avg_latency_ms", calls == 0 ? 0 : sAiLatency.get() / calls, "ai_inflight", inflight.get(),
                "active_mutes", mutes().size());
    }
}
