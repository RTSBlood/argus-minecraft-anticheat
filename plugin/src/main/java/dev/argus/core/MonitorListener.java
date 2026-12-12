package dev.argus.core;

import com.google.gson.JsonObject;
import dev.argus.ArgusPlugin;
import dev.argus.util.J;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.event.player.PlayerBucketEmptyEvent;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.player.PlayerGameModeChangeEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerKickEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.event.server.ServerCommandEvent;
import io.papermc.paper.event.player.AsyncChatEvent;

import java.util.EnumSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** Traduit les événements Bukkit en entrées du journal. */
public final class MonitorListener implements Listener {
    private final ArgusPlugin plugin;
    private final EventJournal journal;
    private final Set<Material> watch = EnumSet.noneOf(Material.class);
    private final Set<String> maskCommands;
    private final String blockMode;
    private final double tpMin;
    private final boolean containers;
    private final Map<UUID, Long> lastContainer = new ConcurrentHashMap<>();
    private volatile long lastExplosion = 0;

    public MonitorListener(ArgusPlugin plugin) {
        this.plugin = plugin;
        this.journal = plugin.journal();
        var c = plugin.getConfig();
        for (String s : c.getStringList("monitor.watch-blocks")) {
            Material m = Material.matchMaterial(s);
            if (m != null) watch.add(m);
            else plugin.getLogger().warning("monitor.watch-blocks : matériau inconnu " + s);
        }
        maskCommands = new java.util.HashSet<>();
        for (String s : c.getStringList("monitor.mask-commands")) maskCommands.add(s.toLowerCase(Locale.ROOT));
        blockMode = c.getString("monitor.log-blocks", "watch").toLowerCase(Locale.ROOT);
        tpMin = c.getDouble("monitor.teleport-min-distance", 100);
        containers = c.getBoolean("monitor.log-containers", true);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent e) {
        Player p = e.getPlayer();
        JsonObject d = J.o("gamemode", p.getGameMode().name(), "first_join", !p.hasPlayedBefore(), "op", p.isOp());
        if (plugin.getConfig().getBoolean("monitor.log-ip", false) && p.getAddress() != null)
            d.addProperty("ip", p.getAddress().getAddress().getHostAddress());
        journal.log("join", p, d);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent e) {
        journal.log("quit", e.getPlayer(), J.o("reason", e.getReason().name()));
        lastContainer.remove(e.getPlayer().getUniqueId());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onKick(PlayerKickEvent e) {
        journal.log("kick", e.getPlayer(), J.o("reason", PlainTextComponentSerializer.plainText().serialize(e.reason()),
                "cause", e.getCause().name()));
    }

    /** Messages réellement diffusés (les bloqués sont journalisés par le modérateur de chat). */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onChat(AsyncChatEvent e) {
        journal.log("chat", e.getPlayer(), J.o("message", PlainTextComponentSerializer.plainText().serialize(e.message())));
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onCommand(PlayerCommandPreprocessEvent e) {
        String msg = e.getMessage();
        String label = msg.length() > 1 ? msg.substring(1).split(" ", 2)[0].toLowerCase(Locale.ROOT) : "";
        int colon = label.indexOf(':');
        if (colon >= 0) label = label.substring(colon + 1);
        String shown = maskCommands.contains(label) ? "/" + label + " [masqué]" : msg;
        journal.log("command", e.getPlayer(), J.o("command", shown));
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onConsole(ServerCommandEvent e) {
        journal.log("console_command", "CONSOLE", null, null, J.o("command", e.getCommand(), "sender", e.getSender().getName()));
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onDeath(PlayerDeathEvent e) {
        Player p = e.getEntity();
        JsonObject d = J.o("message", PlainTextComponentSerializer.plainText().serialize(
                e.deathMessage() == null ? net.kyori.adventure.text.Component.empty() : e.deathMessage()));
        Player k = p.getKiller();
        if (k != null) d.addProperty("killer", k.getName());
        var dc = p.getLastDamageCause();
        if (dc != null) d.addProperty("cause", dc.getCause().name());
        journal.log("death", p, d);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPvp(EntityDamageByEntityEvent e) {
        if (!(e.getEntity() instanceof Player victim)) return;
        Player attacker = null;
        if (e.getDamager() instanceof Player a) attacker = a;
        else if (e.getDamager() instanceof org.bukkit.entity.Projectile pr && pr.getShooter() instanceof Player a) attacker = a;
        if (attacker == null) return;
        journal.log("pvp", attacker, J.o("victim", victim.getName(), "damage", J.round(e.getFinalDamage(), 1),
                "cause", e.getCause().name(),
                "weapon", attacker.getInventory().getItemInMainHand().getType().name()));
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBreak(BlockBreakEvent e) {
        if (blockMode.equals("off")) return;
        Material m = e.getBlock().getType();
        if (blockMode.equals("watch") && !watch.contains(m)) return;
        journal.log("block_break", e.getPlayer().getName(), e.getPlayer().getUniqueId(), e.getBlock().getLocation(),
                J.o("block", m.name()));
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlace(BlockPlaceEvent e) {
        if (blockMode.equals("off")) return;
        Material m = e.getBlockPlaced().getType();
        if (blockMode.equals("watch") && !watch.contains(m)) return;
        journal.log("block_place", e.getPlayer().getName(), e.getPlayer().getUniqueId(), e.getBlockPlaced().getLocation(),
                J.o("block", m.name()));
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBucket(PlayerBucketEmptyEvent e) {
        if (e.getBucket() != Material.LAVA_BUCKET) return;
        journal.log("lava_bucket", e.getPlayer().getName(), e.getPlayer().getUniqueId(), e.getBlock().getLocation(), J.o());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onContainer(InventoryOpenEvent e) {
        if (!containers || !(e.getPlayer() instanceof Player p)) return;
        InventoryType t = e.getInventory().getType();
        if (t != InventoryType.CHEST && t != InventoryType.BARREL && t != InventoryType.ENDER_CHEST
                && t != InventoryType.SHULKER_BOX && t != InventoryType.HOPPER && t != InventoryType.DISPENSER
                && t != InventoryType.DROPPER) return;
        long now = System.currentTimeMillis();
        Long prev = lastContainer.put(p.getUniqueId(), now);
        if (prev != null && now - prev < 2000) return;
        Location l = e.getInventory().getLocation();
        journal.log("container_open", p.getName(), p.getUniqueId(), l != null ? l : p.getLocation(), J.o("type", t.name()));
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onTeleport(PlayerTeleportEvent e) {
        Location a = e.getFrom(), b = e.getTo();
        boolean worldChange = a.getWorld() != b.getWorld();
        double dist = worldChange ? Double.MAX_VALUE : a.distance(b);
        if (dist < tpMin) return;
        journal.log("teleport", e.getPlayer(), J.o("cause", e.getCause().name(),
                "from", fmt(a), "to", fmt(b), "distance", worldChange ? -1 : J.round(dist, 0)));
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onGamemode(PlayerGameModeChangeEvent e) {
        journal.log("gamemode", e.getPlayer(), J.o("to", e.getNewGameMode().name(),
                "from", e.getPlayer().getGameMode().name(), "cause", e.getCause().name()));
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onWorld(PlayerChangedWorldEvent e) {
        journal.log("world_change", e.getPlayer(), J.o("from", e.getFrom().getName(), "to", e.getPlayer().getWorld().getName()));
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onExplode(EntityExplodeEvent e) {
        long now = System.currentTimeMillis();
        if (now - lastExplosion < 500) return; // anti-spam (chaînes de TNT)
        lastExplosion = now;
        journal.log("explosion", null, null, e.getLocation(), J.o("entity", e.getEntityType().name(), "blocks", e.blockList().size()));
    }

    private static String fmt(Location l) {
        return l.getWorld().getName() + " " + l.getBlockX() + " " + l.getBlockY() + " " + l.getBlockZ();
    }
}
