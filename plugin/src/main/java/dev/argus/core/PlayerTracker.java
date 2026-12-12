package dev.argus.core;

import com.google.gson.JsonObject;
import dev.argus.ArgusPlugin;
import dev.argus.util.J;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

/**
 * Sous Folia chaque joueur vit sur le thread de sa région : on ne peut pas lire ses données depuis un thread
 * quelconque (HTTP MCP par exemple). Chaque joueur est donc "photographié" toutes les secondes sur son propre
 * thread ; le reste du plugin lit ces snapshots immuables.
 */
public final class PlayerTracker implements Listener {

    public record Snapshot(String name, UUID uuid, String world, double x, double y, double z, float yaw, float pitch,
                           double health, int food, int level, String gameMode, int ping, boolean flying, boolean op,
                           boolean sneaking, boolean sprinting, long joinedAt, long updatedAt, String brand, String ip) {
        public JsonObject toJson() {
            JsonObject j = J.o("name", name, "uuid", uuid.toString(), "world", world,
                    "pos", J.o("x", J.round(x, 1), "y", J.round(y, 1), "z", J.round(z, 1)),
                    "yaw", J.round(yaw, 0), "pitch", J.round(pitch, 0),
                    "health", J.round(health, 1), "food", food, "xp_level", level, "gamemode", gameMode,
                    "ping_ms", ping, "flying", flying, "op", op, "sneaking", sneaking, "sprinting", sprinting,
                    "online_seconds", (System.currentTimeMillis() - joinedAt) / 1000, "client_brand", brand);
            if (ip != null) j.addProperty("ip", ip);
            return j;
        }
    }

    private final ArgusPlugin plugin;
    private final Map<UUID, Snapshot> snaps = new ConcurrentHashMap<>();
    private final Map<UUID, Long> joined = new ConcurrentHashMap<>();
    private final boolean logIp;

    public PlayerTracker(ArgusPlugin plugin) {
        this.plugin = plugin;
        this.logIp = plugin.getConfig().getBoolean("monitor.log-ip", false);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent e) {
        Player p = e.getPlayer();
        joined.put(p.getUniqueId(), System.currentTimeMillis());
        capture(p);
        p.getScheduler().runAtFixedRate(plugin, t -> capture(p), () -> {}, 20L, 20L);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent e) {
        snaps.remove(e.getPlayer().getUniqueId());
        joined.remove(e.getPlayer().getUniqueId());
    }

    /** Doit être appelé sur le thread du joueur. */
    public void capture(Player p) {
        try {
            var l = p.getLocation();
            String ip = null;
            if (logIp && p.getAddress() != null) ip = p.getAddress().getAddress().getHostAddress();
            snaps.put(p.getUniqueId(), new Snapshot(p.getName(), p.getUniqueId(), l.getWorld().getName(),
                    l.getX(), l.getY(), l.getZ(), l.getYaw(), l.getPitch(), p.getHealth(), p.getFoodLevel(),
                    p.getLevel(), p.getGameMode().name(), p.getPing(), p.isFlying(), p.isOp(), p.isSneaking(),
                    p.isSprinting(), joined.getOrDefault(p.getUniqueId(), System.currentTimeMillis()),
                    System.currentTimeMillis(), String.valueOf(p.getClientBrandName()), ip));
        } catch (RuntimeException ex) {
            plugin.getLogger().fine("capture " + p.getName() + " : " + ex);
        }
    }

    public List<Snapshot> all() {
        return new ArrayList<>(snaps.values());
    }

    public Snapshot byName(String name) {
        if (name == null) return null;
        String n = name.toLowerCase(Locale.ROOT);
        for (Snapshot s : snaps.values()) if (s.name().toLowerCase(Locale.ROOT).equals(n)) return s;
        return null;
    }

    public Snapshot byUuid(UUID id) {
        return snaps.get(id);
    }

    public int count() {
        return snaps.size();
    }

    /** Exécute {@code fn} sur le thread propriétaire du joueur et rend le résultat. */
    public <T> CompletableFuture<T> onPlayer(Player p, Supplier<T> fn) {
        CompletableFuture<T> f = new CompletableFuture<>();
        var task = p.getScheduler().run(plugin, t -> {
            try {
                f.complete(fn.get());
            } catch (Throwable ex) {
                f.completeExceptionally(ex);
            }
        }, () -> f.completeExceptionally(new IllegalStateException("Le joueur n'est plus connecté")));
        if (task == null) f.completeExceptionally(new IllegalStateException("Le joueur n'est plus connecté"));
        return f;
    }
}
