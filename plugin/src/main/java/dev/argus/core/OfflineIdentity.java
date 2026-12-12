package dev.argus.core;

import com.destroystokyo.paper.profile.PlayerProfile;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.argus.ArgusPlugin;
import dev.argus.util.J;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.AsyncPlayerPreLoginEvent;

import java.io.File;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * Mode hors ligne (online-mode=false) : garde à chaque joueur l'UUID de son compte Mojang.
 *
 * Sans cela le serveur fabrique un UUID à partir du pseudo, et le joueur perd inventaire, whitelist et op.
 * À la pré-connexion on cherche l'UUID du pseudo (cache local, puis whitelist/usercache, puis API Mojang)
 * et on le pose sur le profil ; le serveur reprend ce profil pour la suite (whitelist comprise).
 * Un pseudo sans compte Mojang garde l'UUID hors ligne habituel.
 *
 * ATTENTION : en mode hors ligne, personne n'est authentifié. Quiconque atteint le port peut entrer
 * sous n'importe quel pseudo, y compris celui d'un op. D'où "local-only" (actif par défaut).
 */
public final class OfflineIdentity implements Listener {
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9_]{1,16}");
    private static final long NEGATIVE_MS = 10 * 60_000L;

    private final ArgusPlugin plugin;
    private final File file;
    private final Map<String, UUID> cache = new ConcurrentHashMap<>();
    private final Map<String, Long> unknown = new ConcurrentHashMap<>();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

    public OfflineIdentity(ArgusPlugin plugin) {
        this.plugin = plugin;
        this.file = new File(plugin.getDataFolder(), "uuid-cache.yml");
        load();
    }

    private void load() {
        if (file.exists()) {
            YamlConfiguration y = YamlConfiguration.loadConfiguration(file);
            for (String k : y.getKeys(false)) {
                try {
                    cache.put(k.toLowerCase(Locale.ROOT), UUID.fromString(y.getString(k, "")));
                } catch (IllegalArgumentException ignored) {
                }
            }
        }
        // Amorçage : la whitelist et le cache du serveur ont été remplis en mode en ligne (UUID de compte).
        // On n'y touche plus dès que le serveur est hors ligne : ils contiendraient alors des UUID fabriqués.
        if (Bukkit.getOnlineMode() || cache.isEmpty()) {
            boolean added = seed(new File("whitelist.json")) | seed(new File("usercache.json")) | seed(new File("ops.json"));
            if (added) save();
        }
    }

    private boolean seed(File f) {
        if (!f.exists()) return false;
        boolean added = false;
        try {
            JsonElement root = JsonParser.parseString(Files.readString(f.toPath(), StandardCharsets.UTF_8));
            if (!root.isJsonArray()) return false;
            JsonArray a = root.getAsJsonArray();
            for (JsonElement el : a) {
                JsonObject o = el.getAsJsonObject();
                if (!o.has("name") || !o.has("uuid")) continue;
                UUID id = UUID.fromString(o.get("uuid").getAsString());
                if (id.version() != 4) continue; // les UUID hors ligne sont de version 3
                added |= cache.putIfAbsent(o.get("name").getAsString().toLowerCase(Locale.ROOT), id) == null;
            }
        } catch (Exception ex) {
            plugin.getLogger().warning("uuid-cache : lecture de " + f.getName() + " impossible (" + ex.getMessage() + ")");
        }
        return added;
    }

    private synchronized void save() {
        YamlConfiguration y = new YamlConfiguration();
        cache.forEach((k, v) -> y.set(k, v.toString()));
        try {
            y.save(file);
        } catch (Exception ex) {
            plugin.getLogger().warning("uuid-cache : écriture impossible (" + ex.getMessage() + ")");
        }
    }

    /** En mode en ligne : on retient l'UUID authentifié, pour le jour où le serveur passe hors ligne. */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void remember(AsyncPlayerPreLoginEvent e) {
        if (!Bukkit.getOnlineMode() || e.getLoginResult() != AsyncPlayerPreLoginEvent.Result.ALLOWED) return;
        UUID old = cache.put(e.getName().toLowerCase(Locale.ROOT), e.getUniqueId());
        if (!e.getUniqueId().equals(old)) save();
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onPreLogin(AsyncPlayerPreLoginEvent e) {
        if (Bukkit.getOnlineMode()) return;
        var cfg = plugin.getConfig();
        if (cfg.getBoolean("offline-mode.local-only", true) && !e.getAddress().isLoopbackAddress()) {
            e.disallow(AsyncPlayerPreLoginEvent.Result.KICK_OTHER,
                    Component.text("Serveur en mode hors ligne : connexions limitées à la machine locale."));
            plugin.journal().log("offline_refused", e.getName(), null, null, J.o("reason", "non local"));
            return;
        }
        if (!cfg.getBoolean("offline-mode.keep-online-uuid", true)) return;
        String name = e.getName();
        if (!NAME.matcher(name).matches()) return;

        String key = name.toLowerCase(Locale.ROOT);
        UUID id = cache.get(key);
        String source = "cache";
        if (id == null) {
            Long miss = unknown.get(key);
            if (miss != null && System.currentTimeMillis() - miss < NEGATIVE_MS) return;
            id = lookup(name);
            source = "mojang";
            if (id == null) {
                unknown.put(key, System.currentTimeMillis());
                plugin.getLogger().info("Hors ligne : pas de compte Mojang trouvé pour " + name + ", UUID hors ligne conservé ("
                        + e.getUniqueId() + ")");
                return;
            }
            cache.put(key, id);
            save();
        }
        if (id.equals(e.getUniqueId())) return;
        PlayerProfile profile = Bukkit.createProfileExact(id, name);
        try {
            profile.complete(true, true); // textures (skin) depuis le serveur de session ; sans gravité si ça échoue
        } catch (Exception ignored) {
        }
        e.setPlayerProfile(profile);
        plugin.getLogger().info("Hors ligne : " + name + " garde son UUID de compte " + id + " (" + source + ")");
        plugin.journal().log("offline_uuid", name, id, null, J.o("source", source));
    }

    /** UUID du compte Mojang portant ce pseudo, ou null (pas de compte, ou service injoignable). */
    private UUID lookup(String name) {
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create("https://api.mojang.com/users/profiles/minecraft/" + name))
                    .timeout(Duration.ofSeconds(4)).header("Accept", "application/json").GET().build();
            HttpResponse<String> r = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (r.statusCode() != 200) return null;
            String hex = JsonParser.parseString(r.body()).getAsJsonObject().get("id").getAsString();
            if (hex.length() != 32) return null;
            return UUID.fromString(hex.replaceFirst("(.{8})(.{4})(.{4})(.{4})(.{12})", "$1-$2-$3-$4-$5"));
        } catch (Exception ex) {
            plugin.getLogger().warning("Hors ligne : recherche de l'UUID de " + name + " impossible (" + ex.getMessage() + ")");
            return null;
        }
    }
}
