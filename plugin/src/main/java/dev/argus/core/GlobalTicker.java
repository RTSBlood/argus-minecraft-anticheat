package dev.argus.core;

import dev.argus.ArgusPlugin;
import org.bukkit.Bukkit;

/**
 * Sous Folia il n'y a pas de "TPS du serveur" mais un TPS par région.
 * On mesure ici celui de la région globale (horloge, météo, commandes) : c'est un bon indicateur de santé.
 */
public final class GlobalTicker {
    private static final int N = 100;
    private final long[] deltas = new long[N];
    private int idx = 0;
    private long last = 0;
    private int filled = 0;
    private volatile double tps = 20.0;
    private volatile double avgMs = 50.0;
    private volatile double maxMs = 50.0;

    public GlobalTicker(ArgusPlugin plugin) {
        Bukkit.getGlobalRegionScheduler().runAtFixedRate(plugin, t -> {
            long now = System.nanoTime();
            if (last != 0) {
                deltas[idx] = now - last;
                idx = (idx + 1) % N;
                if (filled < N) filled++;
                long sum = 0, mx = 0;
                for (int i = 0; i < filled; i++) {
                    sum += deltas[i];
                    mx = Math.max(mx, deltas[i]);
                }
                avgMs = sum / (double) filled / 1e6;
                maxMs = mx / 1e6;
                tps = Math.min(20.0, 1000.0 / Math.max(1.0, avgMs));
            }
            last = now;
        }, 1L, 1L);
    }

    public double tps() {
        return tps;
    }

    public double avgTickMs() {
        return avgMs;
    }

    public double maxTickMs() {
        return maxMs;
    }
}
