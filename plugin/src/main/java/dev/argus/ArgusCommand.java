package dev.argus;

import dev.argus.anticheat.PlayerData;
import dev.argus.util.J;
import dev.argus.util.Msg;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

public final class ArgusCommand implements CommandExecutor, TabCompleter {
    private static final List<String> SUB = List.of("status", "alerts", "player", "vl", "mute", "unmute", "chattest", "mcp", "reload");
    private final ArgusPlugin plugin;

    public ArgusCommand(ArgusPlugin plugin) {
        this.plugin = plugin;
    }

    private static void line(CommandSender s, String text, NamedTextColor color) {
        s.sendMessage(Component.text(text, color));
    }

    @Override
    public boolean onCommand(CommandSender s, Command c, String label, String[] a) {
        if (!s.hasPermission("argus.admin")) {
            line(s, "Permission refusée.", NamedTextColor.RED);
            return true;
        }
        String sub = a.length == 0 ? "status" : a[0].toLowerCase(Locale.ROOT);
        switch (sub) {
            case "status" -> {
                var chat = plugin.chat();
                line(s, "— Argus " + plugin.getPluginMeta().getVersion() + " —", NamedTextColor.GOLD);
                line(s, "Joueurs : " + plugin.tracker().count() + " | TPS région globale : " + J.round(plugin.ticker().tps(), 1)
                        + " (" + J.round(plugin.ticker().avgTickMs(), 1) + " ms)", NamedTextColor.GRAY);
                line(s, "IA du chat : " + chat.aiName() + " [" + chat.scope() + "] | MCP : " + (plugin.mcp().running() ? "actif" : "arrêté")
                        + " (" + plugin.mcp().toolCount() + " outils)", NamedTextColor.GRAY);
                line(s, "Chat : " + chat.stats(), NamedTextColor.DARK_GRAY);
                var top = plugin.antiCheat().topViolators(1.0, 5);
                if (top.isEmpty()) line(s, "Anti-cheat : aucun suspect.", NamedTextColor.GREEN);
                for (PlayerData d : top)
                    line(s, "  ⚠ " + d.name + " VL " + J.round(plugin.antiCheat().totalCurrent(d), 1), NamedTextColor.YELLOW);
            }
            case "alerts" -> {
                if (!(s instanceof Player p)) {
                    line(s, "Réservé aux joueurs.", NamedTextColor.RED);
                    return true;
                }
                boolean on = plugin.toggleAlerts(p.getUniqueId());
                line(s, "Alertes Argus : " + (on ? "activées" : "désactivées"), on ? NamedTextColor.GREEN : NamedTextColor.YELLOW);
            }
            case "player", "vl" -> {
                if (a.length < 2) {
                    line(s, "/argus " + sub + " <joueur>", NamedTextColor.RED);
                    return true;
                }
                Player p = Bukkit.getPlayerExact(a[1]);
                PlayerData d = p == null ? null : plugin.antiCheat().dataOf(p.getUniqueId());
                if (p == null) {
                    line(s, "Joueur non connecté.", NamedTextColor.RED);
                    return true;
                }
                line(s, p.getName() + " — strikes chat : " + plugin.chat().strikes(p.getUniqueId()) + (plugin.chat().isMuted(p.getUniqueId()) ? " (muet)" : ""), NamedTextColor.GOLD);
                line(s, d == null ? "Aucune violation." : plugin.antiCheat().report(d).get("checks").toString(), NamedTextColor.GRAY);
            }
            case "mute" -> {
                if (a.length < 2) {
                    line(s, "/argus mute <joueur> [durée ex. 10m] [raison]", NamedTextColor.RED);
                    return true;
                }
                OfflinePlayer op = Bukkit.getOfflinePlayerIfCached(a[1]);
                if (op == null) {
                    line(s, "Joueur inconnu.", NamedTextColor.RED);
                    return true;
                }
                long ms = a.length > 2 ? Msg.parseDuration(a[2]) : 0;
                String reason = a.length > 3 ? String.join(" ", Arrays.copyOfRange(a, 3, a.length)) : "décision du staff";
                plugin.chat().mute(op.getUniqueId(), op.getName() == null ? a[1] : op.getName(), Math.max(ms, 0), reason, s.getName());
                line(s, a[1] + " est muet" + (ms > 0 ? " pour " + Msg.duration(ms) : " indéfiniment") + ".", NamedTextColor.GREEN);
            }
            case "unmute" -> {
                OfflinePlayer op = a.length > 1 ? Bukkit.getOfflinePlayerIfCached(a[1]) : null;
                if (op == null) {
                    line(s, "/argus unmute <joueur>", NamedTextColor.RED);
                    return true;
                }
                line(s, plugin.chat().unmute(op.getUniqueId(), s.getName()) ? "Mute retiré." : "Ce joueur n'était pas muet.", NamedTextColor.GREEN);
            }
            case "chattest" -> {
                if (a.length < 2) {
                    line(s, "/argus chattest <message>", NamedTextColor.RED);
                    return true;
                }
                String text = String.join(" ", Arrays.copyOfRange(a, 1, a.length));
                var r = plugin.chat().filter().analyze(text);
                line(s, "Règles : " + (r.block() ? "BLOQUÉ (" + r.reason() + ")" : r.suspicious() ? "suspect → IA (" + r.reason() + ")" : "ok"), NamedTextColor.YELLOW);
                // l'IA peut prendre du temps : hors du thread de la commande
                Bukkit.getAsyncScheduler().runNow(plugin, t -> {
                    var d = plugin.chat().evaluate(new java.util.UUID(0, 0), "test", text, false);
                    line(s, "Décision : " + d.toJson(), NamedTextColor.AQUA);
                });
            }
            case "mcp" -> {
                var c2 = plugin.getConfig();
                line(s, "MCP : http://" + c2.getString("mcp.bind") + ":" + c2.getInt("mcp.port") + c2.getString("mcp.path"), NamedTextColor.GOLD);
                line(s, "Jeton : plugins/Argus/config.yml → mcp.token (jamais affiché en jeu)", NamedTextColor.GRAY);
            }
            case "reload" -> {
                plugin.reloadConfig();
                plugin.reloadAll();
                line(s, "Configuration rechargée (le port/jeton MCP nécessitent un redémarrage).", NamedTextColor.GREEN);
            }
            default -> line(s, "/argus <" + String.join("|", SUB) + ">", NamedTextColor.RED);
        }
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender s, Command c, String l, String[] a) {
        if (!s.hasPermission("argus.admin")) return List.of();
        if (a.length == 1) return SUB.stream().filter(x -> x.startsWith(a[0].toLowerCase(Locale.ROOT))).toList();
        if (a.length == 2 && List.of("player", "vl", "mute", "unmute").contains(a[0].toLowerCase(Locale.ROOT))) {
            List<String> names = new ArrayList<>();
            for (Player p : Bukkit.getOnlinePlayers()) if (p.getName().toLowerCase(Locale.ROOT).startsWith(a[1].toLowerCase(Locale.ROOT))) names.add(p.getName());
            return names;
        }
        return List.of();
    }
}
