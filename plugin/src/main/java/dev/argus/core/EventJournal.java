package dev.argus.core;

import com.google.gson.JsonObject;
import dev.argus.ArgusPlugin;
import dev.argus.util.J;
import org.bukkit.Location;
import org.bukkit.entity.Player;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * Journal central de tout ce qui se passe sur le serveur.
 * Thread-safe : appelé depuis n'importe quel thread de région Folia.
 * Gardé en mémoire (anneau) pour les requêtes MCP, et écrit en JSONL sur disque.
 */
public final class EventJournal {

    public record Entry(long id, long ts, String type, String player, String uuid, String world,
                        Double x, Double y, Double z, JsonObject data) {
        public JsonObject toJson() {
            JsonObject j = J.o("id", id, "ts", ts, "time", java.time.Instant.ofEpochMilli(ts).toString(), "type", type);
            if (player != null) j.addProperty("player", player);
            if (uuid != null) j.addProperty("uuid", uuid);
            if (world != null) j.addProperty("world", world);
            if (x != null) j.add("pos", J.o("x", J.round(x, 1), "y", J.round(y, 1), "z", J.round(z, 1)));
            if (data != null && !data.isEmpty()) j.add("data", data);
            return j;
        }
    }

    private final ArgusPlugin plugin;
    private final AtomicLong seq = new AtomicLong();
    private final ConcurrentLinkedDeque<Entry> ring = new ConcurrentLinkedDeque<>();
    private final AtomicInteger size = new AtomicInteger();
    private final BlockingQueue<String> writeQueue = new LinkedBlockingQueue<>(20000);
    private final List<Consumer<Entry>> listeners = new CopyOnWriteArrayList<>();
    private final int max;
    private final boolean writeFiles;
    private final Path dir;
    private volatile boolean running = true;
    private Thread writer;

    public EventJournal(ArgusPlugin plugin) {
        this.plugin = plugin;
        this.max = Math.max(100, plugin.getConfig().getInt("monitor.journal-size", 5000));
        this.writeFiles = plugin.getConfig().getBoolean("monitor.write-files", true);
        this.dir = plugin.getDataFolder().toPath().resolve("journal");
        if (writeFiles) {
            try {
                Files.createDirectories(dir);
            } catch (IOException e) {
                plugin.getLogger().warning("Impossible de créer " + dir + " : " + e.getMessage());
            }
            writer = new Thread(this::writeLoop, "Argus-Journal");
            writer.setDaemon(true);
            writer.start();
        }
    }

    public void addListener(Consumer<Entry> l) {
        listeners.add(l);
    }

    public Entry log(String type, Player p, JsonObject data) {
        Location l = p == null ? null : p.getLocation();
        return log(type, p == null ? null : p.getName(), p == null ? null : p.getUniqueId(), l, data);
    }

    public Entry log(String type, String player, UUID uuid, Location loc, JsonObject data) {
        Entry e = new Entry(seq.incrementAndGet(), System.currentTimeMillis(), type, player,
                uuid == null ? null : uuid.toString(),
                loc == null || loc.getWorld() == null ? null : loc.getWorld().getName(),
                loc == null ? null : loc.getX(), loc == null ? null : loc.getY(), loc == null ? null : loc.getZ(), data);
        ring.addLast(e);
        if (size.incrementAndGet() > max) {
            if (ring.pollFirst() != null) size.decrementAndGet();
        }
        if (writeFiles) writeQueue.offer(e.toJson().toString());
        for (Consumer<Entry> l : listeners) {
            try {
                l.accept(e);
            } catch (RuntimeException ex) {
                plugin.getLogger().warning("Journal listener : " + ex);
            }
        }
        return e;
    }

    public long lastId() {
        return seq.get();
    }

    /** Requête filtrée. Résultats du plus ancien au plus récent (les {@code limit} derniers). */
    public List<Entry> query(long sinceId, Set<String> types, String player, String contains, int limit) {
        String pl = player == null ? null : player.toLowerCase(Locale.ROOT);
        String ct = contains == null ? null : contains.toLowerCase(Locale.ROOT);
        ArrayList<Entry> out = new ArrayList<>();
        for (Entry e : ring) {
            if (e.id() <= sinceId) continue;
            if (types != null && !types.isEmpty() && !types.contains(e.type())) continue;
            if (pl != null && (e.player() == null || !e.player().toLowerCase(Locale.ROOT).equals(pl))) continue;
            if (ct != null && !(e.toJson().toString().toLowerCase(Locale.ROOT).contains(ct))) continue;
            out.add(e);
        }
        int from = Math.max(0, out.size() - Math.max(1, limit));
        return new ArrayList<>(out.subList(from, out.size()));
    }

    public java.util.Map<String, Integer> countsByType(long sinceTs) {
        java.util.TreeMap<String, Integer> m = new java.util.TreeMap<>();
        for (Entry e : ring) if (e.ts() >= sinceTs) m.merge(e.type(), 1, Integer::sum);
        return m;
    }

    public Collection<Entry> all() {
        return ring;
    }

    private void writeLoop() {
        BufferedWriter w = null;
        LocalDate day = null;
        try {
            while (running || !writeQueue.isEmpty()) {
                String line = writeQueue.poll(500, TimeUnit.MILLISECONDS);
                if (line == null) {
                    if (w != null) w.flush();
                    continue;
                }
                LocalDate today = LocalDate.now();
                if (w == null || !today.equals(day)) {
                    if (w != null) w.close();
                    w = Files.newBufferedWriter(dir.resolve(today + ".jsonl"), StandardCharsets.UTF_8,
                            StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                    day = today;
                }
                w.write(line);
                w.newLine();
            }
        } catch (InterruptedException | IOException e) {
            plugin.getLogger().warning("Écriture du journal interrompue : " + e);
        } finally {
            try {
                if (w != null) w.close();
            } catch (IOException ignored) {
            }
        }
    }

    public void close() {
        running = false;
        if (writer != null) {
            try {
                writer.join(3000);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
