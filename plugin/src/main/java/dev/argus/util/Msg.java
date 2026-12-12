package dev.argus.util;

import dev.argus.ArgusPlugin;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;

import java.util.Map;

/** Messages MiniMessage configurables avec placeholders {nom}. */
public final class Msg {
    private static final MiniMessage MM = MiniMessage.miniMessage();

    private Msg() {}

    public static String raw(ArgusPlugin pl, String key) {
        return pl.getConfig().getString("messages." + key, key);
    }

    /** Message de config, valeurs échappées (le contenu des joueurs ne peut pas injecter de balises). */
    public static Component get(ArgusPlugin pl, String key, Map<String, ?> vars) {
        return render(raw(pl, key), vars, true);
    }

    public static Component prefixed(ArgusPlugin pl, String key, Map<String, ?> vars) {
        return render(raw(pl, "prefix"), Map.of(), true).append(get(pl, key, vars));
    }

    public static Component render(String template, Map<String, ?> vars, boolean escapeValues) {
        String s = template;
        for (Map.Entry<String, ?> e : vars.entrySet()) {
            String v = String.valueOf(e.getValue());
            s = s.replace("{" + e.getKey() + "}", escapeValues ? MM.escapeTags(v) : v);
        }
        return MM.deserialize(s);
    }

    public static Component parse(String mini) {
        return MM.deserialize(mini);
    }

    public static String duration(long ms) {
        long s = Math.max(0, ms / 1000);
        if (s < 60) return s + " s";
        long m = s / 60;
        if (m < 60) return m + " min";
        long h = m / 60;
        if (h < 48) return h + " h " + (m % 60) + " min";
        return (h / 24) + " j";
    }

    /** "30s", "5m", "2h", "1d" -> ms ; -1 si invalide. */
    public static long parseDuration(String t) {
        if (t == null || t.isBlank()) return -1;
        try {
            char u = t.charAt(t.length() - 1);
            if (Character.isDigit(u)) return Long.parseLong(t) * 60_000L;
            long n = Long.parseLong(t.substring(0, t.length() - 1));
            return switch (Character.toLowerCase(u)) {
                case 's' -> n * 1000L;
                case 'm' -> n * 60_000L;
                case 'h' -> n * 3_600_000L;
                case 'd' -> n * 86_400_000L;
                default -> -1;
            };
        } catch (NumberFormatException e) {
            return -1;
        }
    }
}
