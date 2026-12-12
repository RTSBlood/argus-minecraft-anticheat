package dev.argus.anticheat;

import com.google.gson.JsonObject;
import dev.argus.ArgusPlugin;
import dev.argus.util.J;
import dev.argus.util.Msg;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Tag;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.block.Block;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockDamageEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.player.PlayerAnimationEvent;
import org.bukkit.event.player.PlayerAnimationType;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.event.player.PlayerVelocityEvent;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.util.BoundingBox;
import org.bukkit.util.Vector;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Anti-cheat compatible Folia : chaque événement est traité sur le thread de la région du joueur, donc l'état
 * par joueur n'a besoin d'aucun verrou. Les contrôles sont volontairement prudents (peu de faux positifs) :
 * ils accumulent des niveaux de violation (VL) qui décroissent avec le temps, alertent le staff, puis sanctionnent.
 */
public final class AntiCheat implements Listener {

    public static final List<String> CHECKS = List.of("speed", "fly", "nofall", "jesus", "timer", "reach",
            "killaura", "autoclick", "fastbreak", "scaffold");

    /**
     * Grâce après un rappel au sol d'Argus. Bien plus courte que pour une téléportation ordinaire (2 s de mouvement,
     * 5 s de surveillance en l'air) : la destination est un sol sûr tout proche, chunks déjà chargés. Avec la grâce
     * longue, un vol repris juste après le rappel n'était plus surveillé et le serveur vanilla kickait avant Argus.
     */
    private static final long SETBACK_GRACE_MS = 750;
    private static final Set<Material> ICE = EnumSet.of(Material.ICE, Material.PACKED_ICE, Material.BLUE_ICE, Material.FROSTED_ICE);

    private final ArgusPlugin plugin;
    private final Map<UUID, PlayerData> data = new ConcurrentHashMap<>();
    private volatile boolean enabled;
    private volatile double decay;
    private volatile long alertCooldown;
    private volatile boolean setback;

    public AntiCheat(ArgusPlugin plugin) {
        this.plugin = plugin;
        reload();
    }

    public void reload() {
        var c = plugin.getConfig();
        enabled = c.getBoolean("anticheat.enabled", true);
        decay = c.getDouble("anticheat.decay-per-second", 0.15);
        alertCooldown = c.getLong("anticheat.alert-cooldown-ms", 2500);
        setback = c.getBoolean("anticheat.setback", true);
    }

    // ------------------------------------------------------------------ config helpers

    private boolean on(String check) {
        return enabled && plugin.getConfig().getBoolean("anticheat.checks." + check + ".enabled", true);
    }

    private double num(String check, String key, double def) {
        return plugin.getConfig().getDouble("anticheat.checks." + check + "." + key, def);
    }

    // ------------------------------------------------------------------ données

    public PlayerData data(Player p) {
        return data.computeIfAbsent(p.getUniqueId(), id -> new PlayerData(id, p.getName()));
    }

    public PlayerData dataOf(UUID id) {
        return data.get(id);
    }

    public Map<UUID, PlayerData> all() {
        return data;
    }

    /** Valeur actuelle (avec décroissance appliquée) d'un VL. */
    public double currentVl(PlayerData.Vl v) {
        double secs = (System.currentTimeMillis() - v.updated) / 1000.0;
        return Math.max(0, v.value - secs * (v.decay >= 0 ? v.decay : decay));
    }

    public JsonObject report(PlayerData d) {
        JsonObject checks = new JsonObject();
        for (Map.Entry<String, PlayerData.Vl> e : d.vl.entrySet()) {
            double cur = currentVl(e.getValue());
            if (cur < 0.05 && e.getValue().flags == 0) continue;
            checks.add(e.getKey(), J.o("vl", J.round(cur, 2), "flags", e.getValue().flags, "last_detail", e.getValue().lastDetail));
        }
        return J.o("player", d.name, "uuid", d.uuid.toString(), "total_vl", J.round(totalCurrent(d), 2),
                "frozen", d.frozen, "speed_last_bps", J.round(d.lastBps, 1), "speed_peak_bps", J.round(d.peakBps, 1),
                "speed_limit_at_peak", J.round(d.peakLimit, 1),
                "hits", J.o("total", d.hitsTotal, "too_close_to_judge", d.hitsTooClose, "off_aim", d.hitsOffAim,
                        "last_distance", J.round(d.hitLastDist, 2), "last_angle", J.round(d.hitLastAngle, 0),
                        "max_angle", J.round(d.hitMaxAngle, 0)),
                "checks", checks);
    }

    public double totalCurrent(PlayerData d) {
        double t = 0;
        for (PlayerData.Vl v : d.vl.values()) t += currentVl(v);
        return t;
    }

    public void resetVl(PlayerData d, String check) {
        if (check == null || check.isBlank()) d.vl.clear();
        else d.vl.remove(check);
        d.kicked = false;
    }

    // ------------------------------------------------------------------ cycle de vie

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent e) {
        PlayerData d = data(e.getPlayer());
        d.name = e.getPlayer().getName();
        d.lastTeleport = System.currentTimeMillis();
        d.kicked = false;
        d.spStart = 0;
        d.lastMoveAt = 0;
        d.timerBalance = 0;
        d.airSampleY = Double.NaN;
        d.airStill = d.airStillActive = 0;
        d.lastMoveDy = 0;
        d.fallActive = false;
        d.hitsTotal = d.hitsTooClose = d.hitsOffAim = 0;
        d.hitLastDist = d.hitLastAngle = d.hitMaxAngle = 0;
        startAirWatch(e.getPlayer());
        if (data.size() > 400) data.entrySet().removeIf(en -> en.getValue().lastSeen < System.currentTimeMillis() - 3_600_000L
                && Bukkit.getPlayer(en.getKey()) == null);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent e) {
        PlayerData d = data.get(e.getPlayer().getUniqueId());
        if (d == null) return;
        d.lastSeen = System.currentTimeMillis();
        if (totalCurrent(d) < 1.0) data.remove(e.getPlayer().getUniqueId());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onTeleport(PlayerTeleportEvent e) {
        PlayerData d = data(e.getPlayer());
        long now = System.currentTimeMillis();
        Location to = e.getTo();
        // Notre propre rappel au sol : grâce courte, et le point sûr reste valable (c'est là que le joueur arrive).
        boolean own = d.setbackTo != null && now - d.lastSetback < 2000 && to != null
                && to.getWorld() == d.setbackTo.getWorld() && to.distanceSquared(d.setbackTo) < 0.01;
        d.setbackTo = null;
        if (own) {
            d.lastSetback = now;
        } else {
            d.lastTeleport = now;
            d.lastSafe = null;
        }
        d.spStart = 0;
        d.hover = d.slowFall = d.airTicks = d.jesus = 0;
        d.timerBalance = 0;
        d.lastMoveAt = 0;
        if (to != null) {
            d.lastGroundY = to.getY();
            d.fallActive = false;
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onRespawn(PlayerRespawnEvent e) {
        PlayerData d = data(e.getPlayer());
        d.lastTeleport = System.currentTimeMillis();
        d.lastSafe = null;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onVelocity(PlayerVelocityEvent e) {
        data(e.getPlayer()).lastVelocity = System.currentTimeMillis();
    }

    /**
     * Recul imposé par le serveur sans dégâts (charge de vent, enchantement Wind Burst, explosion) : il n'émet pas de
     * PlayerVelocityEvent, alors qu'il projette le joueur plusieurs blocs en l'air et annule ses dégâts de chute.
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onKnockback(io.papermc.paper.event.entity.EntityKnockbackEvent e) {
        if (e.getEntity() instanceof Player p) data(p).lastVelocity = System.currentTimeMillis();
    }

    /** Dégâts de chute vus par le serveur (même annulés : le but est de savoir s'ils ont été « tentés »). */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onFallDamage(EntityDamageEvent e) {
        if (e.getCause() == EntityDamageEvent.DamageCause.FALL && e.getEntity() instanceof Player p)
            data(p).lastFallDamage = System.currentTimeMillis();
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onDamage(EntityDamageEvent e) {
        if (e.getEntity() instanceof Player p) data(p).lastDamage = System.currentTimeMillis();
    }

    // ------------------------------------------------------------------ exemptions

    private boolean bypass(Player p, PlayerData d, long now) {
        if (now - d.lastBypassCheck > 5000) {
            d.bypass = p.hasPermission("argus.bypass");
            d.lastBypassCheck = now;
        }
        return d.bypass;
    }

    private boolean movementExempt(Player p, PlayerData d, long now) {
        GameMode gm = p.getGameMode();
        if (gm == GameMode.CREATIVE || gm == GameMode.SPECTATOR) return true;
        if (p.isGliding() || p.isRiptiding()) {
            // L'élan d'un trident (Riptide) ou d'élytres dure plus longtemps que l'état lui-même : on le traite comme
            // une vélocité imposée, ce qui garde la période de grâce après la fin du vol ou de la vrille.
            d.lastVelocity = now;
            return true;
        }
        if (p.getAllowFlight() || p.isFlying() || p.isInsideVehicle() || p.isDead() || p.isSleeping()) return true;
        if (now - d.lastTeleport < 2000 || now - d.lastSetback < SETBACK_GRACE_MS
                || now - d.lastVelocity < 2500 || now - d.lastDamage < 1200) return true;
        return false;
    }

    /** Bloc qui change la physique du joueur (liquide, échelle, toile, glace, slime…). */
    private static boolean specialBlock(Block b) {
        Material m = b.getType();
        if (b.isLiquid() || Tag.CLIMBABLE.isTagged(m)) return true;
        switch (m) {
            case COBWEB, SWEET_BERRY_BUSH, POWDER_SNOW, SCAFFOLDING, BUBBLE_COLUMN, HONEY_BLOCK, SLIME_BLOCK,
                 SOUL_SAND, MUD, WATER_CAULDRON, LAVA_CAULDRON, POWDER_SNOW_CAULDRON, LIGHT -> {
                return true;
            }
            default -> {
            }
        }
        return m.name().endsWith("_BED") || ICE.contains(m);
    }

    /**
     * Terrain particulier (liquide, échelle, toile…) qui perturbe les contrôles de mouvement. On regarde toute
     * l'empreinte du joueur (0,6 bloc de large), pas seulement la colonne de son centre : on glisse le long d'un bloc
     * de miel, on rebondit sur le bord d'un bloc de slime et on tient sur le bord d'un échafaudage sans être centré
     * dessus.
     */
    private boolean specialTerrain(Location l) {
        org.bukkit.World w = l.getWorld();
        int y = l.getBlockY();
        int x0 = (int) Math.floor(l.getX() - 0.3), x1 = (int) Math.floor(l.getX() + 0.3);
        int z0 = (int) Math.floor(l.getZ() - 0.3), z1 = (int) Math.floor(l.getZ() + 0.3);
        for (int x = x0; x <= x1; x++)
            for (int z = z0; z <= z1; z++)
                for (int dy = -1; dy <= 1; dy++)
                    if (specialBlock(w.getBlockAt(x, y + dy, z))) return true;
        return false;
    }

    /**
     * Le joueur est-il porté ? Vrai si la boîte de ses pieds, descendue de {@code depth} blocs, touche la forme de
     * collision réelle d'un bloc ou d'une entité solide (bateau, shulker, happy ghast). On teste les vraies formes et
     * non la case entière : une clôture, une vitre ou un bambou que l'on frôle en tombant ne sont pas un sol.
     * {@code grow} élargit (positif) ou rétrécit (négatif) la boîte : large pour les contrôles où le doute profite au
     * joueur (fly), étroite pour celui qui doit savoir s'il a vraiment atterri (nofall), où longer un mur ne compte pas.
     */
    private static boolean supported(Location l, double depth, double grow) {
        double r = 0.3 + grow;
        return l.getWorld().hasCollisionsIn(new BoundingBox(l.getX() - r, l.getY() - depth, l.getZ() - r,
                l.getX() + r, l.getY(), l.getZ() + r));
    }

    /** Sol « au bénéfice du doute » : quelque chose de solide dans les {@code depth} blocs sous l'empreinte élargie. */
    private static boolean solidBelow(Location l, double depth) {
        return supported(l, depth, 0.01);
    }

    /** États où le serveur vanilla remet lui-même la distance de chute à zéro, ou ralentit la chute. */
    private static boolean softAir(Player p) {
        return p.hasPotionEffect(PotionEffectType.SLOW_FALLING) || p.hasPotionEffect(PotionEffectType.LEVITATION)
                || p.isClimbing() || p.isInWater() || p.isInLava() || p.isInBubbleColumn() || p.isInPowderedSnow();
    }

    /** Un bloc de ce type se trouve-t-il juste sous l'empreinte du joueur ? */
    private static boolean standsOn(Location l, Material type) {
        int y = (int) Math.floor(l.getY() - 0.01);
        for (int x = (int) Math.floor(l.getX() - 0.3); x <= (int) Math.floor(l.getX() + 0.3); x++)
            for (int z = (int) Math.floor(l.getZ() - 0.3); z <= (int) Math.floor(l.getZ() + 0.3); z++)
                if (l.getWorld().getBlockAt(x, y, z).getType() == type) return true;
        return false;
    }

    // ------------------------------------------------------------------ sanction

    private void flag(Player p, PlayerData d, String check, double weight, String detail) {
        long now = System.currentTimeMillis();
        PlayerData.Vl v = d.vl.computeIfAbsent(check, k -> new PlayerData.Vl());
        v.decay = plugin.getConfig().getDouble("anticheat.checks." + check + ".decay-per-second", -1);
        double cur = v.updated == 0 ? 0 : currentVl(v);
        v.value = cur + weight;
        v.updated = now;
        v.flags++;
        v.lastDetail = detail;

        var c = plugin.getConfig();
        double alertVl = c.getDouble("anticheat.checks." + check + ".alert-vl", 4);
        double kickVl = c.getDouble("anticheat.checks." + check + ".kick-vl", 15);
        double banVl = c.getDouble("anticheat.checks." + check + ".ban-vl", 0);

        plugin.journal().log("anticheat_flag", p, J.o("check", check, "vl", J.round(v.value, 2), "weight", J.round(weight, 2),
                "detail", detail));

        if (v.value >= alertVl && now - v.lastAlert >= alertCooldown) {
            v.lastAlert = now;
            plugin.alertStaff(Msg.prefixed(plugin, "alert-ac", Map.of("player", p.getName(), "check", check,
                    "vl", J.round(v.value, 1), "detail", detail)));
            plugin.getLogger().info("[AC] " + p.getName() + " " + check + " VL=" + J.round(v.value, 1) + " " + detail);
        }
        if (setback && d.lastSafe != null && v.value >= alertVl
                && (check.equals("speed") || check.equals("fly") || check.equals("nofall") || check.equals("jesus"))) {
            Location back = d.lastSafe.clone();
            // Le rappel ne doit pas être re-détecté, mais sans la longue grâce d'une téléportation ordinaire.
            d.setbackTo = back;
            d.lastSetback = now;
            p.teleportAsync(back);
        }
        if (banVl > 0 && v.value >= banVl && !d.kicked) {
            d.kicked = true;
            plugin.journal().log("anticheat_ban", p, J.o("check", check, "vl", J.round(v.value, 1)));
            String name = p.getName();
            Bukkit.getGlobalRegionScheduler().run(plugin, t -> Bukkit.dispatchCommand(Bukkit.getConsoleSender(),
                    "ban " + name + " Argus anti-cheat : " + check));
        } else if (kickVl > 0 && v.value >= kickVl && !d.kicked) {
            d.kicked = true;
            plugin.journal().log("anticheat_kick", p, J.o("check", check, "vl", J.round(v.value, 1)));
            p.kick(Msg.render(c.getString("anticheat.kick-message", "<red>Argus : {check}</red>"), Map.of("check", check), true));
        }
    }

    // ------------------------------------------------------------------ MOUVEMENT

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onMove(PlayerMoveEvent e) {
        if (!enabled) return;
        Player p = e.getPlayer();
        Location from = e.getFrom(), to = e.getTo();
        if (to == null || from.getWorld() != to.getWorld()) return;
        long now = System.currentTimeMillis();
        PlayerData d = data(p);
        d.lastSeen = now;
        d.lastInput = now;
        if (bypass(p, d, now)) return;

        if (d.frozen) {
            // Joueur figé par le staff : on le ramène (le déplacement latéral est refusé, le regard reste libre).
            return;
        }

        timerCheck(p, d, now);

        double dx = to.getX() - from.getX(), dy = to.getY() - from.getY(), dz = to.getZ() - from.getZ();
        if (dx == 0 && dy == 0 && dz == 0) return;
        double h = Math.sqrt(dx * dx + dz * dz);
        d.lastMoveDy = dy;

        if (movementExempt(p, d, now)) {
            d.spStart = 0;
            d.hover = d.slowFall = d.airTicks = d.jesus = 0;
            d.fallActive = false;
            d.lastGroundY = to.getY();
            return;
        }
        boolean special = specialTerrain(to);
        if (special) {
            d.spStart = 0;
            d.hover = d.slowFall = d.airTicks = 0;
            d.fallActive = false;
            d.lastGroundY = to.getY();
            d.lastBounce = now;
            // « Marcher sur l'eau » est justement du terrain spécial : le contrôle jesus doit être évalué ici,
            // sinon il n'est jamais atteint (l'eau sous les pieds fait sortir de onMove avant lui).
            jesusCheck(p, d, to, dy, h);
            return;
        }
        d.jesus = 0;

        // Sol jugé par le serveur, une fois pour tous les contrôles : jamais sur la foi du « onGround » du client.
        boolean ground = solidBelow(to, 0.55);

        boolean flagged = false;
        flagged |= fallConsistencyCheck(p, d, from, to, dy, now);
        flagged |= speedCheck(p, d, h, now);
        flagged |= flyCheck(p, d, to, dy, now, ground);
        flagged |= noFallCheck(p, d, to, dy, now);
        flagged |= jesusCheck(p, d, to, dy, h);

        if (!flagged && ground && now - d.lastSafeAt > 500 && supported(to, 0.1, -0.005)) {
            d.lastSafe = to.clone();
            d.lastSafeAt = now;
        }
    }

    private void timerCheck(Player p, PlayerData d, long now) {
        if (!on("timer")) return;
        // Durée d'un tick client : 50 ms, moins si le serveur impose une cadence plus rapide (/tick rate).
        double tickMs = 1000.0 / Math.max(20.0, tickRate());
        if (d.lastMoveAt != 0) {
            long gap = now - d.lastMoveAt;
            if (gap > 1500) {
                // Silence (joueur immobile, lag du client ou gel du serveur). Les paquets retenus pendant ce temps
                // arrivent ensuite en rafale : on leur accorde un crédit égal au silence, plafonné, valable un court
                // instant. Sans cela un gel de 3 s déclenchait le contrôle à lui seul (60 paquets d'un coup).
                d.timerBalance = -Math.min(gap / tickMs, num("timer", "lag-credit", 100));
                d.timerCreditUntil = now + 1500;
            } else d.timerBalance -= gap / tickMs;
        }
        d.lastMoveAt = now;
        d.timerBalance += 1;
        if (d.timerBalance < -10 && now > d.timerCreditUntil) d.timerBalance = -10;
        double max = num("timer", "max-surplus", 40);
        if (d.timerBalance > max) {
            flag(p, d, "timer", 3.0, "surplus=" + J.round(d.timerBalance, 0) + " paquets");
            d.timerBalance = 0;
        }
    }

    private volatile boolean tickApi = true;

    /** Cadence de tick imposée par le serveur (20 par défaut) ; 20 si l'API n'est pas disponible sur cette plateforme. */
    private double tickRate() {
        if (!tickApi) return 20.0;
        try {
            return Bukkit.getServerTickManager().getTickRate();
        } catch (Throwable t) {
            tickApi = false;
            return 20.0;
        }
    }

    private boolean speedCheck(Player p, PlayerData d, double h, long now) {
        if (d.spStart == 0) {
            d.spStart = now;
            d.spDist = 0;
        }
        d.spDist += h;
        long el = now - d.spStart;
        if (el < 1000) return false;
        double bps = d.spDist * 1000.0 / el;
        d.spStart = now;
        d.spDist = 0;

        double limit = num("speed", "max-bps", 10.5) * Math.max(p.getWalkSpeed() / 0.2, moveSpeedScale(p));
        PotionEffect sp = p.getPotionEffect(PotionEffectType.SPEED);
        if (sp != null) limit *= 1.0 + 0.2 * (sp.getAmplifier() + 1);
        d.lastBps = bps;
        if (bps > d.peakBps) {
            d.peakBps = bps;
            d.peakLimit = limit;
        }
        if (on("speed") && bps > limit) {
            double w = 1.0 + Math.min(3.0, (bps / limit - 1.0) * 4.0);
            flag(p, d, "speed", w, J.round(bps, 1) + " b/s (max " + J.round(limit, 1) + ")");
            return true;
        }
        return false;
    }

    /**
     * Vitesse de déplacement « de base » du joueur rapportée à la valeur vanilla (0.1), hors sprint et hors effets de
     * potion (déjà gérés à part). Sert à ne pas flagger un joueur dont movement_speed a été modifié par une commande
     * (/attribute) ou un plugin. Ne descend jamais sous 1.
     */
    private static double moveSpeedScale(Player p) {
        AttributeInstance ai = p.getAttribute(Attribute.MOVEMENT_SPEED);
        if (ai == null) return 1.0;
        double add = 0, scalar = 0, mult = 1;
        for (org.bukkit.attribute.AttributeModifier m : ai.getModifiers()) {
            String key = String.valueOf(m.getKey());
            if (key.contains("sprint") || key.contains("effect.")) continue;
            switch (m.getOperation()) {
                case ADD_NUMBER -> add += m.getAmount();
                case ADD_SCALAR -> scalar += m.getAmount();
                case MULTIPLY_SCALAR_1 -> mult *= 1.0 + m.getAmount();
            }
        }
        double v = (ai.getBaseValue() + add) * (1.0 + scalar) * mult;
        return Math.max(1.0, Math.min(v / 0.1, 20.0));
    }

    private static double attr(Player p, Attribute a, double def) {
        AttributeInstance ai = p.getAttribute(a);
        return ai == null ? def : ai.getValue();
    }

    /**
     * Vol « stationnaire » : un joueur parfaitement immobile en l'air ne génère AUCUN événement de mouvement (Paper
     * ignore les déplacements inférieurs à 1/16 de bloc), donc onMove ne le voit jamais. On échantillonne donc sa
     * position toutes les 0,5 s sur son thread de région : sans bloc ni entité porteuse sous les pieds et sans bouger
     * pendant plusieurs échantillons, c'est du vol.
     */
    private void startAirWatch(Player p) {
        p.getScheduler().runAtFixedRate(plugin, task -> {
            if (!p.isOnline()) {
                task.cancel();
                return;
            }
            if (!enabled || !on("fly")) return;
            long now = System.currentTimeMillis();
            PlayerData d = data(p);
            Location l = p.getLocation();
            // Hors sujet : joueur exempté, figé par le staff, en terrain spécial, porté par un bloc ou une entité,
            // gravité réduite, ou téléporté il y a peu (le client flotte tant que ses chunks ne sont pas chargés).
            if (bypass(p, d, now) || d.frozen || movementExempt(p, d, now) || now - d.lastTeleport < 5000
                    || specialTerrain(l) || solidBelow(l, 0.55) || softAir(p)
                    || attr(p, Attribute.GRAVITY, 0.08) < 0.07) {
                d.airStill = d.airStillActive = 0;
                d.airSampleY = Double.NaN;
                d.airSampleAt = now;
                return;
            }
            boolean still = !Double.isNaN(d.airSampleY) && Math.abs(l.getY() - d.airSampleY) < 0.02;
            // Le client a-t-il donné signe de vie depuis l'échantillon précédent ? Un client figé par un lag reste
            // lui aussi suspendu en l'air côté serveur : ce n'est pas un vol.
            boolean active = d.lastInput >= d.airSampleAt;
            d.airSampleY = l.getY();
            d.airSampleX = l.getX();
            d.airSampleZ = l.getZ();
            d.airSampleAt = now;
            if (still) {
                d.airStill++;
                if (active) d.airStillActive++;
            } else d.airStill = d.airStillActive = 0;
            // Client vivant et suspendu : vol certain au bout de quelques échantillons. Client muet : on attend deux fois
            // plus longtemps, et on ne conclut jamais si son dernier mouvement était une chute (client figé par un lag).
            boolean hover = d.airStillActive >= (int) num("fly", "air-still-samples", 3)
                    || (d.airStill >= (int) num("fly", "air-still-idle-samples", 6) && d.lastMoveDy > -0.08);
            if (hover) flag(p, d, "fly", 3.0, "immobile en l'air depuis " + J.round(d.airStill * 0.5, 1) + " s");
        }, null, 10L, 10L);
    }

    private boolean flyCheck(Player p, PlayerData d, Location to, double dy, long now, boolean ground) {
        if (!on("fly")) return false;
        // « ground » vient du serveur (forme de collision d'un bloc ou d'une entité solide sous les pieds), jamais de
        // l'indicateur « onGround » du client : un vol qui l'annonce en permanence passerait sinon.
        if (ground) {
            d.airTicks = d.hover = d.slowFall = 0;
            d.lastGroundY = to.getY();
            return false;
        }
        if (softAir(p) || now - d.lastBounce < 2500) {
            d.airTicks = d.hover = d.slowFall = 0;
            d.lastGroundY = to.getY();
            return false;
        }
        // Gravité réduite ou nulle (attribut modifié par commande/plugin) : le vol « stationnaire » est légitime.
        double gravity = attr(p, Attribute.GRAVITY, 0.08) / 0.08;
        if (gravity < 0.9) {
            d.airTicks = d.hover = d.slowFall = 0;
            d.lastGroundY = to.getY();
            return false;
        }
        d.airTicks++;
        // 1) vol stationnaire
        if (Math.abs(dy) < 0.003) d.hover++;
        else d.hover = 0;
        // 2) chute anormalement lente (gravité = -0.08/tick, accélérant)
        if (dy < 0 && dy > -0.2 && d.airTicks > 6) d.slowFall++;
        else d.slowFall = 0;
        // 3) montée au-delà d'un saut
        double allowed = 1.4;
        double js = attr(p, Attribute.JUMP_STRENGTH, 0.42) / 0.42;
        if (js > 1.0) allowed = 1.4 * Math.min(js * js, 100.0); // hauteur de saut ~ force²
        PotionEffect jb = p.getPotionEffect(PotionEffectType.JUMP_BOOST);
        if (jb != null) allowed += 0.55 * (jb.getAmplifier() + 1);
        double rise = to.getY() - d.lastGroundY;

        if (d.hover >= (int) num("fly", "hover-ticks", 12)) {
            flag(p, d, "fly", 1.5, "stationnaire " + d.hover + " ticks");
            d.hover = 0;
            return true;
        }
        if (d.slowFall >= (int) num("fly", "slowfall-ticks", 16)) {
            flag(p, d, "fly", 1.0, "chute lente " + d.slowFall + " ticks");
            d.slowFall = 0;
            return true;
        }
        if (dy > 0 && rise > allowed) {
            flag(p, d, "fly", 1.5, "montée " + J.round(rise, 2) + " blocs (max " + J.round(allowed, 2) + ")");
            return true;
        }
        return false;
    }

    /**
     * NoFall côté serveur : on suit nous-mêmes la chute (sommet atteint depuis la dernière fois au sol, sans croire
     * l'indicateur « onGround » du client) et, à l'atterrissage, on vérifie que le serveur a bien enregistré des
     * dégâts de chute. Un client qui annonce « au sol » en plein vol (NoFall) n'en subit pas : c'est détecté.
     */
    private boolean fallConsistencyCheck(Player p, PlayerData d, Location from, Location to, double dy, long now) {
        if (!on("nofall")) return false;
        // Atterrissage : les pieds reposent vraiment sur une forme de collision (boîte étroite : longer un mur ou
        // frôler une clôture en tombant n'est pas atterrir).
        boolean ground = supported(to, 0.05, -0.005);
        if (!ground) {
            // Comme le serveur vanilla, on repart de zéro tant que le joueur est dans l'eau, sur une échelle, sous
            // chute lente ou lévitation : la hauteur qui comptera est celle parcourue ensuite.
            boolean reset = softAir(p);
            if (!d.fallActive) {
                d.fallActive = true;
                d.fallStartAt = now;
                d.fallPeakY = reset ? to.getY() : from.getY();
            } else if (reset || to.getY() > d.fallPeakY) {
                d.fallPeakY = to.getY();
            }
            return false;
        }
        if (!d.fallActive) return false;
        d.fallActive = false;

        double fell = d.fallPeakY - to.getY();
        double safe = attr(p, Attribute.SAFE_FALL_DISTANCE, 3.0);
        double min = safe + num("nofall", "min-fall-margin", 1.5);
        if (fell < min) return false;
        // Situations où le serveur n'applique légitimement pas (ou pas tout de suite) de dégâts de chute.
        if (p.isInvulnerable() || p.getNoDamageTicks() > 0
                || (fell - safe) * attr(p, Attribute.FALL_DAMAGE_MULTIPLIER, 1.0) < 1.0 // dégâts arrondis à zéro
                || softAir(p) || p.hasPotionEffect(PotionEffectType.RESISTANCE)
                || now - Math.max(d.lastTeleport, d.lastSetback) < 4000 // invulnérabilité d'apparition (3 s après connexion ou réapparition)
                || now - d.lastVelocity < 8000 // élan imposé (charge de vent, masse, élytres) : chute annulée
                || standsOn(to, Material.HAY_BLOCK) // botte de foin : 80 % de dégâts en moins, souvent zéro
                || !fallDamageRule(p)) return false;
        GameMode gm = p.getGameMode();
        if (gm != GameMode.SURVIVAL && gm != GameMode.ADVENTURE) return false;

        final long landedAt = now;
        final long fallStart = d.fallStartAt;
        final double fellF = fell;
        // Les dégâts sont émis dans les ticks qui suivent : on juge 0,6 s plus tard.
        p.getScheduler().runDelayed(plugin, t -> {
            if (!p.isOnline() || p.isDead() || d.lastTeleport > landedAt || d.lastSetback > landedAt
                    || d.lastVelocity > landedAt) return;
            // Dégâts bien reçus. On accepte tout dégât de chute depuis le début de CETTE chute, et pas seulement à
            // l'instant de l'événement : Paper n'émet pas d'événement pour un déplacement de moins de 1/16 de bloc,
            // donc l'atterrissage peut n'être vu que plus tard, quand le joueur se remet à bouger.
            if (d.lastFallDamage >= fallStart) return;
            if (p.getAllowFlight() || p.isGliding() || p.isInsideVehicle()) return;
            flag(p, d, "nofall", 6.0, "chute de " + J.round(fellF, 1) + " blocs sans dégâts");
        }, null, 12L);
        return false;
    }

    /** Règle de jeu « dégâts de chute » du monde du joueur (vraie par défaut, y compris si la lecture échoue). */
    private static boolean fallDamageRule(Player p) {
        try {
            Boolean v = p.getWorld().getGameRuleValue(org.bukkit.GameRules.FALL_DAMAGE);
            return v == null || v;
        } catch (Throwable t) {
            return true;
        }
    }

    private boolean noFallCheck(Player p, PlayerData d, Location to, double dy, long now) {
        if (!on("nofall")) return false;
        // Le client prétend être au sol alors qu'il tombe et qu'aucun bloc ni entité solide ne le soutient.
        if (p.isOnGround() && dy < -0.5 && !solidBelow(to, 1.1) && now - d.nofallCooldown > 250) {
            d.nofallCooldown = now;
            flag(p, d, "nofall", 1.0, "onGround falsifié (dy=" + J.round(dy, 2) + ")");
            return true;
        }
        return false;
    }

    private boolean jesusCheck(Player p, PlayerData d, Location to, double dy, double h) {
        if (!on("jesus")) return false;
        Block feet = to.getBlock();
        Block below = feet.getRelative(0, -1, 0);
        // Pas de bloc ni d'entité solide sous l'empreinte : marcher au bord d'un ponton, le centre au-dessus de l'eau,
        // ou sur le pont d'un bateau n'est pas marcher sur l'eau.
        boolean surface = below.getType() == Material.WATER && feet.getType().isAir() && !p.isInWater()
                && Math.abs(dy) < 0.02 && h > 0.1 && !solidBelow(to, 0.55);
        if (surface) d.jesus++;
        else d.jesus = Math.max(0, d.jesus - 2);
        if (d.jesus >= 15) {
            d.jesus = 0;
            flag(p, d, "jesus", 1.5, "marche sur l'eau");
            return true;
        }
        return false;
    }

    // ------------------------------------------------------------------ COMBAT

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onHit(EntityDamageByEntityEvent e) {
        if (!enabled || !(e.getDamager() instanceof Player p)) return;
        long now = System.currentTimeMillis();
        PlayerData d = data(p);
        d.lastInput = now;
        // Coup de masse : le serveur relance le joueur vers le haut et annule ses dégâts de chute, sans événement de
        // vélocité. Même traitement qu'une vélocité imposée.
        if (p.getInventory().getItemInMainHand().getType() == Material.MACE) d.lastVelocity = now;
        if (e.getCause() != EntityDamageEvent.DamageCause.ENTITY_ATTACK) return;
        if (bypass(p, d, now)) return;
        GameMode gm = p.getGameMode();
        if (gm == GameMode.CREATIVE || gm == GameMode.SPECTATOR) return;
        Entity victim = e.getEntity();

        Location eye = p.getEyeLocation();
        BoundingBox bb = victim.getBoundingBox();
        double cx = Math.max(bb.getMinX(), Math.min(eye.getX(), bb.getMaxX()));
        double cy = Math.max(bb.getMinY(), Math.min(eye.getY(), bb.getMaxY()));
        double cz = Math.max(bb.getMinZ(), Math.min(eye.getZ(), bb.getMaxZ()));
        double dist = Math.sqrt(Math.pow(eye.getX() - cx, 2) + Math.pow(eye.getY() - cy, 2) + Math.pow(eye.getZ() - cz, 2));

        // --- reach ---
        if (on("reach")) {
            double range = 3.0;
            AttributeInstance ai = p.getAttribute(Attribute.ENTITY_INTERACTION_RANGE);
            if (ai != null) range = ai.getValue();
            double lag = Math.min(p.getPing(), 300) / 1000.0 * 8.0;
            double allowed = range + num("reach", "tolerance", 0.5) + lag;
            if (dist > allowed) {
                flag(p, d, "reach", 1.0 + Math.min(2.0, dist - allowed), J.round(dist, 2) + " blocs (max " + J.round(allowed, 2) + ")");
            }
        }

        // --- killaura : angle ---
        // Un client vanilla ne peut frapper que l'entité sous son viseur. On mesure donc l'écart entre le regard et la
        // boîte de collision de la cible (pas son centre, qui pénalise les cibles proches ou hautes). La marge couvre
        // le regard connu du serveur (en retard d'un tick) et le décalage de position de la cible dû à la latence.
        // Trop près, l'angle ne veut plus rien dire : une cible vue de face peut déjà être passée derrière le joueur.
        boolean unaimed = false;
        double aim = aimAngle(eye, bb);
        boolean tooClose = dist <= num("killaura", "min-distance", 1.2);
        d.hitsTotal++;
        d.hitLastDist = dist;
        d.hitLastAngle = aim;
        if (aim > d.hitMaxAngle) d.hitMaxAngle = aim;
        if (tooClose) d.hitsTooClose++;
        else if (aim > num("killaura", "max-angle", 65)) d.hitsOffAim++;
        if (on("killaura") && !tooClose) {
            double ang = aim;
            unaimed = ang > num("killaura", "multi-angle", 45);
            if (ang > num("killaura", "max-angle", 65)) {
                d.badAngle++;
                if (d.badAngle >= 2) flag(p, d, "killaura", 3.0, "regard à " + J.round(ang, 0) + "° de la cible");
            } else if (d.badAngle > 0) d.badAngle--;
        }

        // --- killaura : multi-cibles ---
        // Trois cibles différentes en 350 ms ne suffisent pas : un joueur qui clique vite dans une ferme à mobs y
        // arrive honnêtement, en frappant ce qui passe sous son viseur. Il faut en plus un coup hors du viseur, ou les
        // trois dans le même tick (le client vanilla ne frappe qu'une entité par tick).
        if (on("killaura")) {
            d.hits.addLast(new double[]{victim.getEntityId(), now, unaimed ? 1 : 0});
            while (d.hits.size() > 8) d.hits.pollFirst();
            while (!d.hits.isEmpty() && now - d.hits.peekFirst()[1] > 350) d.hits.pollFirst();
            long distinct = d.hits.stream().mapToInt(a -> (int) a[0]).distinct().count();
            if (distinct >= 3) {
                boolean blind = d.hits.stream().anyMatch(a -> a[2] > 0);
                boolean burst = d.hits.stream().filter(a -> now - a[1] <= 60).mapToInt(a -> (int) a[0])
                        .distinct().count() >= 3;
                if (blind || burst) {
                    flag(p, d, "killaura", 4.0, distinct + " cibles différentes en "
                            + (long) (now - d.hits.peekFirst()[1]) + " ms" + (blind ? ", sans les viser" : ""));
                    d.hits.clear();
                }
            }
        }
    }

    /**
     * Écart, en degrés, entre le regard et une boîte : 0 si la ligne de visée la traverse, sinon l'angle jusqu'au point
     * de la boîte le plus proche de cette ligne.
     */
    private static double aimAngle(Location eye, BoundingBox bb) {
        Vector o = eye.toVector(), dir = eye.getDirection();
        double t = Math.max(0, bb.getCenter().subtract(o).dot(dir));
        Vector q = o.clone().add(dir.clone().multiply(t));
        Vector v = new Vector(Math.max(bb.getMinX(), Math.min(q.getX(), bb.getMaxX())),
                Math.max(bb.getMinY(), Math.min(q.getY(), bb.getMaxY())),
                Math.max(bb.getMinZ(), Math.min(q.getZ(), bb.getMaxZ()))).subtract(o);
        if (v.lengthSquared() < 1.0E-4) return 0;
        return Math.toDegrees(dir.angle(v));
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onSwing(PlayerAnimationEvent e) {
        if (!on("autoclick") || e.getAnimationType() != PlayerAnimationType.ARM_SWING) return;
        Player p = e.getPlayer();
        long now = System.currentTimeMillis();
        PlayerData d = data(p);
        if (bypass(p, d, now)) return;
        d.clicks.addLast(now);
        while (!d.clicks.isEmpty() && now - d.clicks.peekFirst() > 1000) d.clicks.pollFirst();
        int cps = d.clicks.size();
        double max = num("autoclick", "max-cps", 24);
        if (now - d.cpsWindow >= 1000) {
            d.cpsWindow = now;
            // Deux secondes consécutives au-dessus du seuil (les ticks serveur regroupent parfois les paquets)
            if (cps > max) {
                d.cpsHigh++;
                if (d.cpsHigh >= 2) flag(p, d, "autoclick", 1.0 + Math.min(2.0, (cps - max) / 5.0), cps + " CPS (max " + (int) max + ")");
            } else d.cpsHigh = 0;
        }
    }

    // ------------------------------------------------------------------ BLOCS

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onDamageBlock(BlockDamageEvent e) {
        if (!enabled) return;
        PlayerData d = data(e.getPlayer());
        long key = blockKey(e.getBlock());
        long now = System.currentTimeMillis();
        if (d.breakStart.size() > 64) d.breakStart.clear();
        d.breakStart.put(key, now);

        // Nuker. Le serveur refuse de casser trop vite, mais on voit chaque début de minage, même sans casse.
        Player p = e.getPlayer();
        if (!on("fastbreak") || p.getGameMode() == GameMode.CREATIVE || bypass(p, d, now)) return;

        // 1) Blocs attaqués hors du viseur : un client vanilla ne mine que le bloc qu'il regarde. C'est le signe le
        //    plus sûr, quel que soit le rythme.
        while (!d.offAim.isEmpty() && now - d.offAim.peekFirst() > 1000) d.offAim.pollFirst();
        double ang = aimAngle(p.getEyeLocation(), BoundingBox.of(e.getBlock()));
        if (ang > num("fastbreak", "nuker-angle", 60)) {
            d.offAim.addLast(now);
            if (d.offAim.size() >= 3) {
                flag(p, d, "fastbreak", 2.0, d.offAim.size() + " blocs attaqués hors du viseur en 1 s, dont un à "
                        + J.round(ang, 0) + "° (nuker)");
                d.offAim.clear();
                return;
            }
        }

        if (e.getInstaBreak()) {
            // 2) Casse instantanée (herbes, cultures, pioche très rapide) : au plus une par tick en vanilla, soit
            //    20 par seconde en maintenant le clic. On ne s'inquiète que nettement au-delà.
            d.instaAttempts.addLast(now);
            while (!d.instaAttempts.isEmpty() && now - d.instaAttempts.peekFirst() > 1000) d.instaAttempts.pollFirst();
            if (d.instaAttempts.size() > num("fastbreak", "instant-per-second", 30)) {
                flag(p, d, "fastbreak", 2.0, d.instaAttempts.size() + " casses instantanées en 1 s (nuker)");
                d.instaAttempts.clear();
            }
            return;
        }
        // 3) Minage normal : nombre de blocs DIFFÉRENTS entamés en 1 s. Cliquer vite sur le même bloc ne compte
        //    qu'une fois. Un client vanilla qui balaie le viseur en maintenant le clic entame un nouveau bloc par
        //    tick, soit 20 par seconde au plus (vu en jeu : récolte d'herbes en marchant) : le seuil reste au-dessus.
        d.attempts.addLast(new long[]{key, now});
        while (!d.attempts.isEmpty() && now - d.attempts.peekFirst()[1] > 1000) d.attempts.pollFirst();
        long distinct = d.attempts.stream().mapToLong(a -> a[0]).distinct().count();
        if (distinct > num("fastbreak", "attempts-per-second", 24)) {
            flag(p, d, "fastbreak", 1.5, distinct + " blocs différents attaqués en 1 s (nuker)");
            d.attempts.clear();
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBreak(BlockBreakEvent e) {
        if (!on("fastbreak")) return;
        Player p = e.getPlayer();
        long now = System.currentTimeMillis();
        PlayerData d = data(p);
        if (bypass(p, d, now) || p.getGameMode() == GameMode.CREATIVE) return;
        Block b = e.getBlock();

        // portée
        double reach = p.getEyeLocation().distance(b.getLocation().add(0.5, 0.5, 0.5));
        double maxReach = num("fastbreak", "max-reach", 6.5);
        if (reach > maxReach) {
            flag(p, d, "fastbreak", 1.5, "bloc cassé à " + J.round(reach, 1) + " blocs");
            e.setCancelled(true);
            return;
        }

        float speed = b.getBreakSpeed(p);
        Long start = d.breakStart.remove(blockKey(b));
        if (speed >= 1.0f || speed <= 0f) return; // casse instantanée (ou impossible : géré par le serveur)

        // nuker : trop de blocs "lents" par seconde
        d.breaks.addLast(now);
        while (!d.breaks.isEmpty() && now - d.breaks.peekFirst() > 1000) d.breaks.pollFirst();
        if (d.breaks.size() > num("fastbreak", "nuker-per-second", 12)) {
            flag(p, d, "fastbreak", 2.0, d.breaks.size() + " blocs/s (nuker)");
            e.setCancelled(true);
            return;
        }

        // fast-break : plus rapide que ce que permettent outil / enchantements / effets
        double neededMs = Math.ceil(1.0 / speed) * 50.0;
        if (start == null) return;
        long elapsed = now - start;
        if (elapsed < neededMs * 0.55) {
            flag(p, d, "fastbreak", 1.0 + Math.min(2.0, neededMs / Math.max(1, elapsed) - 1), "cassé en " + elapsed + " ms (min " + (long) (neededMs * 0.55) + ")");
            e.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onPlace(BlockPlaceEvent e) {
        if (!on("scaffold")) return;
        Player p = e.getPlayer();
        long now = System.currentTimeMillis();
        PlayerData d = data(p);
        if (bypass(p, d, now) || p.getGameMode() == GameMode.CREATIVE || p.getGameMode() == GameMode.SPECTATOR) return;

        d.places.addLast(now);
        while (!d.places.isEmpty() && now - d.places.peekFirst() > 1000) d.places.pollFirst();
        double maxRate = num("scaffold", "max-per-second", 16);
        if (d.places.size() > maxRate) {
            flag(p, d, "scaffold", 1.5, d.places.size() + " blocs posés/s");
            e.setCancelled(true);
            return;
        }

        Location eye = p.getEyeLocation();
        Vector toBlock = e.getBlockAgainst().getLocation().add(0.5, 0.5, 0.5).toVector().subtract(eye.toVector());
        if (toBlock.lengthSquared() < 0.01) return;
        double ang = Math.toDegrees(eye.getDirection().angle(toBlock));
        if (ang > num("scaffold", "max-angle", 75)) {
            flag(p, d, "scaffold", 1.5, "bloc posé hors du champ de vision (" + J.round(ang, 0) + "°)");
            e.setCancelled(true);
        }
    }

    private static long blockKey(Block b) {
        return ((long) b.getX() & 0x3FFFFFFL) << 38 | ((long) b.getZ() & 0x3FFFFFFL) << 12 | ((long) b.getY() & 0xFFFL);
    }

    // ------------------------------------------------------------------ gel (outil de staff)

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onFrozenMove(PlayerMoveEvent e) {
        PlayerData d = data.get(e.getPlayer().getUniqueId());
        if (d == null || !d.frozen) return;
        Location f = e.getFrom(), t = e.getTo();
        if (t != null && (f.getX() != t.getX() || f.getY() != t.getY() || f.getZ() != t.getZ())) {
            Location back = f.clone();
            back.setYaw(t.getYaw());
            back.setPitch(t.getPitch());
            e.setTo(back);
        }
    }

    public List<PlayerData> topViolators(double minVl, int limit) {
        List<PlayerData> l = new ArrayList<>();
        for (PlayerData d : data.values()) if (totalCurrent(d) >= minVl) l.add(d);
        l.sort((a, b) -> Double.compare(totalCurrent(b), totalCurrent(a)));
        return l.size() > limit ? l.subList(0, limit) : l;
    }

}
