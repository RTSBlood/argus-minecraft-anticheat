package dev.argus;

import dev.argus.anticheat.AntiCheat;
import dev.argus.chat.ChatModerator;
import dev.argus.core.EventJournal;
import dev.argus.core.GlobalTicker;
import dev.argus.core.MonitorListener;
import dev.argus.core.PlayerTracker;
import dev.argus.mcp.McpServer;
import dev.argus.mcp.McpTools;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Argus — surveillance complète du serveur, anti-cheat, modération du chat assistée par IA,
 * le tout pilotable par un serveur MCP intégré. Compatible Folia (aucune API "main thread").
 */
public final class ArgusPlugin extends JavaPlugin {
    private EventJournal journal;
    private PlayerTracker tracker;
    private GlobalTicker ticker;
    private AntiCheat antiCheat;
    private ChatModerator chat;
    private McpServer mcp;
    private final Set<UUID> alertsOff = ConcurrentHashMap.newKeySet();

    @Override
    public void onEnable() {
        saveDefaultConfig();
        if (!getDataFolder().toPath().resolve("wordlist.yml").toFile().exists()) saveResource("wordlist.yml", false);
        ensureToken();

        journal = new EventJournal(this);
        tracker = new PlayerTracker(this);
        ticker = new GlobalTicker(this);
        antiCheat = new AntiCheat(this);
        chat = new ChatModerator(this);

        var pm = getServer().getPluginManager();
        pm.registerEvents(tracker, this);
        pm.registerEvents(new MonitorListener(this), this);
        pm.registerEvents(antiCheat, this);
        pm.registerEvents(chat, this);
        pm.registerEvents(new dev.argus.core.OfflineIdentity(this), this);

        var cmd = new ArgusCommand(this);
        var pc = getCommand("argus");
        if (pc != null) {
            pc.setExecutor(cmd);
            pc.setTabCompleter(cmd);
        }

        // Joueurs déjà connectés (rechargement à chaud)
        for (Player p : Bukkit.getOnlinePlayers()) {
            p.getScheduler().run(this, t -> {
                tracker.capture(p);
                p.getScheduler().runAtFixedRate(this, tt -> tracker.capture(p), () -> {}, 20L, 20L);
            }, null);
        }

        mcp = new McpServer(this);
        McpTools.register(this, mcp);
        mcp.start();

        journal.log("server_start", "SERVER", null, null, dev.argus.util.J.o("plugin_version", getPluginMeta().getVersion(),
                "chat_ai", chat.aiName(), "mcp", mcp.running()));
        getLogger().info("Argus activé — anti-cheat: " + getConfig().getBoolean("anticheat.enabled") + ", IA du chat: " + chat.aiName()
                + " (" + chat.scope() + ")");
    }

    @Override
    public void onDisable() {
        if (mcp != null) mcp.stop();
        if (chat != null) chat.save();
        if (journal != null) {
            journal.log("server_stop", "SERVER", null, null, dev.argus.util.J.o());
            journal.close();
        }
    }

    /** Recharge ce qui dépend de la config (le serveur MCP et le journal gardent leurs réglages de démarrage). */
    public void reloadAll() {
        antiCheat.reload();
        chat.reload();
    }

    private void ensureToken() {
        String t = getConfig().getString("mcp.token", "");
        if (t != null && t.length() >= 16) return;
        byte[] b = new byte[32];
        new SecureRandom().nextBytes(b);
        getConfig().set("mcp.token", Base64.getUrlEncoder().withoutPadding().encodeToString(b));
        saveConfig();
        getLogger().info("Jeton MCP généré : voir mcp.token dans plugins/Argus/config.yml");
    }

    /** Envoie un message aux membres du staff (permission argus.alerts) qui n'ont pas coupé les alertes. */
    public void alertStaff(Component c) {
        for (Player p : Bukkit.getOnlinePlayers()) {
            if (alertsOff.contains(p.getUniqueId()) || !p.hasPermission("argus.alerts")) continue;
            p.getScheduler().run(this, t -> p.sendMessage(c), null);
        }
    }

    public boolean toggleAlerts(UUID id) {
        if (alertsOff.remove(id)) return true;
        alertsOff.add(id);
        return false;
    }

    public EventJournal journal() {
        return journal;
    }

    public PlayerTracker tracker() {
        return tracker;
    }

    public GlobalTicker ticker() {
        return ticker;
    }

    public AntiCheat antiCheat() {
        return antiCheat;
    }

    public ChatModerator chat() {
        return chat;
    }

    public McpServer mcp() {
        return mcp;
    }
}
