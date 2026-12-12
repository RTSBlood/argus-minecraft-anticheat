package dev.argus.anticheat;

import org.bukkit.Location;

import java.util.ArrayDeque;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** État anti-cheat d'un joueur. Les champs de contrôle sont touchés par le thread du joueur uniquement. */
public final class PlayerData {

    /** Niveau de violation d'un contrôle (lu aussi par le thread HTTP MCP). */
    public static final class Vl {
        public volatile double value;
        public volatile long updated;
        public volatile long lastAlert;
        public volatile int flags;
        public volatile String lastDetail = "";
        /** Décroissance propre au contrôle (VL/s) ; négatif = décroissance globale. */
        public volatile double decay = -1;
    }

    public final UUID uuid;
    public volatile String name;
    public final Map<String, Vl> vl = new ConcurrentHashMap<>();
    public volatile boolean kicked;
    public volatile boolean frozen;
    public volatile long lastSeen = System.currentTimeMillis();

    // --- exemptions (timestamps ms) ---
    public long lastTeleport, lastVelocity, lastDamage, lastBounce, lastBypassCheck;
    public boolean bypass;
    public Location lastSafe;
    public long lastSafeAt;
    /** Rappel au sol décidé par Argus : destination attendue (reconnue dans onTeleport) et instant du rappel. */
    public Location setbackTo;
    public long lastSetback;

    // --- speed ---
    public long spStart;
    public double spDist;
    /** Télémétrie : vitesse horizontale sur la dernière fenêtre de 1 s, pic depuis la connexion, et plafond appliqué à ce pic. */
    public volatile double lastBps, peakBps, peakLimit;

    // --- chute (nofall côté serveur : cohérence chute / dégâts) ---
    public boolean fallActive;
    public double fallPeakY;
    public long fallStartAt;
    public volatile long lastFallDamage;

    // --- fly / nofall / jesus ---
    public double lastGroundY;
    /** Surveillance « immobile en l'air » (échantillonnée toutes les 0,5 s, car sans mouvement il n'y a pas d'événement). */
    public double airSampleY = Double.NaN;
    public double airSampleX, airSampleZ;
    public int airStill;
    /** Échantillons immobiles pendant lesquels le client a prouvé qu'il était vivant (regard, clic, coup). */
    public int airStillActive;
    public long airSampleAt;
    /** Dernier signe de vie du client (événement de mouvement ou de regard, clic, coup). */
    public long lastInput;
    /** Déplacement vertical du dernier mouvement vu : sert à distinguer un client figé en pleine chute d'un vol. */
    public double lastMoveDy;
    public int hover, slowFall, airTicks, jesus;
    public long nofallCooldown;

    // --- timer ---
    public long lastMoveAt;
    public double timerBalance;
    /** Après un silence (lag), le crédit négatif est conservé jusqu'à cette date pour absorber la rafale de rattrapage. */
    public long timerCreditUntil;

    // --- clicks ---
    public final ArrayDeque<Long> clicks = new ArrayDeque<>();
    public int cpsHigh;
    public long cpsWindow;

    // --- combat ---
    public final ArrayDeque<double[]> hits = new ArrayDeque<>(); // {entityId, time, 1 si coup hors du viseur}
    public int badAngle;
    /**
     * Télémétrie des coups depuis la connexion (lue par le thread MCP) : total, coups portés de trop près pour que
     * l'angle soit jugé, coups hors du viseur, distance et angle du dernier coup, plus grand angle vu.
     */
    public volatile int hitsTotal, hitsTooClose, hitsOffAim;
    public volatile double hitLastDist, hitLastAngle, hitMaxAngle;

    // --- blocs ---
    public final Map<Long, Long> breakStart = new ConcurrentHashMap<>();
    public final ArrayDeque<Long> breaks = new ArrayDeque<>();
    /** Débuts de minage non instantané sur 1 s, {clé du bloc, heure} : on compte les blocs différents. */
    public final ArrayDeque<long[]> attempts = new ArrayDeque<>();
    /** Débuts de minage sur un bloc que le joueur ne regarde pas (1 s) : signature d'un nuker. */
    public final ArrayDeque<Long> offAim = new ArrayDeque<>();
    /** Casses instantanées sur 1 s (le client vanilla en fait au plus une par tick). */
    public final ArrayDeque<Long> instaAttempts = new ArrayDeque<>();
    public final ArrayDeque<Long> places = new ArrayDeque<>();
    public long lastBreak;

    public PlayerData(UUID uuid, String name) {
        this.uuid = uuid;
        this.name = name;
    }

    public double totalVl() {
        double t = 0;
        for (Vl v : vl.values()) t += v.value;
        return t;
    }
}
