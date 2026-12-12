package dev.argus.cheattest;

import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.minecraft.ChatFormatting;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.network.protocol.game.ServerboundPunchPacket;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.player.Input;
import net.minecraft.world.item.component.SwingAnimation;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * Argus CheatTest : simule des tricheries côté client pour VALIDER l'anti-cheat Argus sur TON serveur de test.
 *
 * Sécurité : le mod ne fait strictement rien hors d'un serveur dont l'adresse est localhost / 127.0.0.1 / ::1
 * (jamais en solo, jamais sur un serveur distant).
 *
 * Interface : touche INSERT ou MAJ DROITE, ou la commande /cheattest, ouvre un menu. Chaque module a un bouton
 * marche / arrêt et, s'il a plusieurs variantes, un bouton « mode ». Les modes « discrets » (rotation silencieuse,
 * sous le seuil) servent à mesurer ce que l'anti-cheat laisse passer, pas seulement ce qu'il attrape.
 */
public class CheatTestClient implements ClientModInitializer {

    enum Module {
        SPEED("speed", "speed", "Vitesse horizontale forcée dans la direction des touches.",
                "x3 (14 b/s)", "juste au-dessus du seuil (11,5 b/s)", "sous le seuil (9,5 b/s)"),
        FLY("fly", "fly", "Vol. Saut = monter, accroupi = descendre.",
                "statique", "chute lente (glide)", "sauts en l'air"),
        NOFALL("nofall", "nofall", "Tous les paquets de mouvement annoncent « au sol » : pas de dégâts de chute."),
        TIMER("timer", "timer", "Le jeu du client tourne plus vite que 20 ticks/s.",
                "x2", "x1,5", "x1,2", "x1,1"),
        JESUS("jesus", "jesus", "Marche sur l'eau."),
        REACH("reach", "reach", "Frappe le mob le plus proche hors de portée, en le visant (rotation silencieuse).",
                "jusqu'à 5,5 blocs", "jusqu'à 4,2 blocs", "3,1 à 3,45 blocs (dans la marge)"),
        KILLAURA("killaura", "killaura", "Frappe automatiquement les mobs à moins de 3 blocs.",
                "aveugle, 4 cibles par tick", "aveugle, 1 cible", "rotation silencieuse, 1 cible",
                "rotation silencieuse, change de cible"),
        AUTOCLICK("autoclick", "autoclick", "Clics gauches automatiques sur ce que vise le viseur.",
                "40 clics/s", "30 clics/s", "20 clics/s (sous le seuil)"),
        NUKER("nuker", "fastbreak", "Entame des blocs autour du joueur sans cliquer.",
                "autour, 6 blocs par tick", "devant seulement, 2 par tick", "rotation silencieuse, 1 par tick"),
        SCAFFOLD("scaffold", "scaffold", "Pose le bloc tenu sous les pieds.",
                "sans regarder", "rotation silencieuse"),
        XRAY("xray", "aucun contrôle", "N'affiche que les blocs utiles + vision nocturne. Purement visuel : le serveur ne reçoit rien.",
                "minerais", "minerais, coffres et spawners"),
        SPIDER("spider", "aucun (trou connu de fly)", "Grimpe aux murs en avançant contre eux."),
        STEP("step", "aucun contrôle", "Monte d'un coup des marches de 2 blocs."),
        VELOCITY("antikb", "aucun contrôle", "Ignore le recul envoyé par le serveur (coups, explosions à dégâts)."),
        NOSLOW("noslow", "aucun contrôle", "Pas de ralentissement en mangeant, en bandant un arc ou en bloquant."),
        BLINK("blink", "timer (crédit de lag)", "Retient les paquets de mouvement puis les envoie d'un coup : le joueur semble se téléporter.",
                "rafale toutes les 2 s", "rafale toutes les 4 s");

        final String id;
        /** Contrôle d'Argus censé réagir. */
        final String target;
        final String desc;
        final String[] modes;
        int mode;
        boolean on;

        Module(String id, String target, String desc, String... modes) {
            this.id = id;
            this.target = target;
            this.desc = desc;
            this.modes = modes;
        }
    }

    // ------------------------------------------------------------------ état lu par les mixins

    /** MovePacketMixin : vrai = tous les paquets de mouvement annoncent « au sol ». */
    public static volatile boolean spoofGround = false;
    /** TickRateMixin : 2.0 = le client tourne deux fois plus vite (40 ticks/s). */
    public static volatile float timerFactor = 1.0f;
    /** XrayMixin : blocs à afficher quand le xray est actif, sinon null. */
    public static volatile Set<Block> xrayBlocks = null;
    /** VelocityMixin : vrai = le recul reçu du serveur est ignoré. */
    public static volatile boolean ignoreKnockback = false;
    /** BlinkMixin : vrai = les paquets de mouvement et de fin de tick sont retenus dans {@link #held}. */
    public static volatile boolean holdMoves = false;
    public static final ConcurrentLinkedQueue<Packet<?>> held = new ConcurrentLinkedQueue<>();

    private static KeyMapping keyNext, keyToggle, keyOff;
    private static int selected = 0;
    private static int tick = 0;
    private static boolean wasAllowed = false;
    private static boolean openRequested = false;
    private static boolean menuKeyWasDown = false;
    private static boolean jumpWasDown = false;
    private static int auraIndex = 0, nukerIndex = 0, blinkTicks = 0;

    // --- rotation silencieuse : le regard n'est tourné vers la cible que le temps d'un tick ---
    private static Runnable pending;
    private static float savedYaw, savedPitch;

    @Override
    public void onInitializeClient() {
        keyNext = KeyMappingHelper.registerKeyMapping(new KeyMapping("key.argustest.next",
                71, KeyMapping.Category.MISC));
        keyToggle = KeyMappingHelper.registerKeyMapping(new KeyMapping("key.argustest.toggle",
                72, KeyMapping.Category.MISC));
        keyOff = KeyMappingHelper.registerKeyMapping(new KeyMapping("key.argustest.off",
                74, KeyMapping.Category.MISC));
        ClientTickEvents.START_CLIENT_TICK.register(CheatTestClient::onStartTick);
        ClientTickEvents.END_CLIENT_TICK.register(CheatTestClient::onTick);
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, ctx) ->
                dispatcher.register(ClientCommands.literal("cheattest").executes(c -> {
                    openRequested = true;
                    return 1;
                })));
    }

    /** Autorisé uniquement sur un serveur local. */
    private static boolean allowed(Minecraft mc) {
        ServerData sd = mc.getCurrentServer();
        if (sd == null || sd.ip == null) return false;
        String ip = sd.ip.toLowerCase(Locale.ROOT).trim();
        if (ip.startsWith("[")) { // [::1]:25565
            int e = ip.indexOf(']');
            ip = e > 0 ? ip.substring(1, e) : ip;
        } else if (ip.indexOf(':') == ip.lastIndexOf(':') && ip.contains(":")) { // host:port
            ip = ip.substring(0, ip.indexOf(':'));
        }
        return ip.equals("localhost") || ip.equals("127.0.0.1") || ip.equals("::1");
    }

    private static void say(LocalPlayer p, String s) {
        p.sendSystemMessage(Component.literal("[CheatTest] " + s));
    }

    /** Remet tout à zéro (déconnexion, serveur non local). */
    private static void resetAll(Minecraft mc) {
        for (Module m : Module.values()) m.on = false;
        spoofGround = false;
        timerFactor = 1.0f;
        ignoreKnockback = false;
        holdMoves = false;
        held.clear();
        pending = null;
        if (xrayBlocks != null) {
            xrayBlocks = null;
            reloadChunks(mc);
        }
    }

    // ------------------------------------------------------------------ début de tick : rotations silencieuses

    /**
     * Début de tick, avant que le client n'envoie sa position : les modules « rotation silencieuse » tournent le
     * regard vers leur cible. Le paquet de mouvement du tick part avec ce regard, l'action (coup, minage, pose) est
     * envoyée en fin de tick, puis le vrai regard est rétabli : à l'écran, la caméra ne bouge pas.
     */
    private static void onStartTick(Minecraft mc) {
        LocalPlayer p = mc.player;
        pending = null;
        if (p == null || mc.level == null || !wasAllowed || !allowed(mc)) return;
        if (Module.KILLAURA.on && Module.KILLAURA.mode >= 2) planAura(mc, p);
        if (Module.REACH.on) planReach(mc, p);
        if (Module.NUKER.on && Module.NUKER.mode == 2) planNuker(mc, p);
        if (Module.SCAFFOLD.on && Module.SCAFFOLD.mode == 1) planScaffold(mc, p);
    }

    /** Tourne le regard vers {@code target} pour ce tick et programme {@code action} en fin de tick (une seule par tick). */
    private static void aim(LocalPlayer p, Vec3 target, Runnable action) {
        if (pending != null) return;
        Vec3 eye = p.getEyePosition();
        double dx = target.x - eye.x, dy = target.y - eye.y, dz = target.z - eye.z;
        float yaw = (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0);
        float pitch = (float) -Math.toDegrees(Math.atan2(dy, Math.sqrt(dx * dx + dz * dz)));
        savedYaw = p.getYRot();
        savedPitch = p.getXRot();
        p.setYRot(yaw);
        p.setXRot(pitch);
        pending = action;
    }

    private static void finishAim(LocalPlayer p) {
        if (pending == null) return;
        Runnable r = pending;
        pending = null;
        try {
            r.run();
        } finally {
            p.setYRot(savedYaw);
            p.setXRot(savedPitch);
            p.yRotO = savedYaw;
            p.xRotO = savedPitch;
            p.setYHeadRot(savedYaw);
        }
    }

    // ------------------------------------------------------------------ fin de tick

    private static void onTick(Minecraft mc) {
        Pilot.tick(mc);
        LocalPlayer p = mc.player;
        if (p == null || mc.level == null) {
            // Déconnecté : on remet tout à zéro pour ne pas retrouver des modules actifs à la reconnexion.
            if (wasAllowed) resetAll(mc);
            wasAllowed = false;
            return;
        }
        if (!allowed(mc)) {
            if (wasAllowed) resetAll(mc);
            wasAllowed = false;
            while (keyNext.consumeClick() || keyToggle.consumeClick() || keyOff.consumeClick()) { /* ignore */ }
            return;
        }
        if (!wasAllowed) {
            wasAllowed = true;
            say(p, "serveur local détecté. INSERT ou MAJ DROITE (ou /cheattest) ouvre le menu.");
        }

        while (keyNext.consumeClick()) {
            selected = (selected + 1) % Module.values().length;
            Module m = Module.values()[selected];
            say(p, "sélection : " + m.id + " [" + (m.on ? "ON" : "off") + "] — " + m.desc);
        }
        while (keyToggle.consumeClick()) toggle(mc, Module.values()[selected], true);
        while (keyOff.consumeClick()) {
            allOff(mc);
            say(p, "tout est désactivé.");
        }

        // Menu : INSERT ou MAJ DROITE (lecture directe du clavier, indépendante des raccourcis du jeu) ou /cheattest.
        boolean menuDown = InputConstants.isKeyDown(260) || InputConstants.isKeyDown(344);
        if (mc.gui.screen() == null && ((menuDown && !menuKeyWasDown) || openRequested)) {
            openRequested = false;
            mc.gui.setScreen(new MenuScreen());
        }
        menuKeyWasDown = menuDown;

        tick++;
        finishAim(p);

        spoofGround = Module.NOFALL.on;
        timerFactor = Module.TIMER.on ? new float[] {2.0f, 1.5f, 1.2f, 1.1f}[Module.TIMER.mode] : 1.0f;
        ignoreKnockback = Module.VELOCITY.on;
        if (Module.SPEED.on) drive(p, new double[] {0.7, 0.575, 0.475}[Module.SPEED.mode]);
        if (Module.FLY.on) fly(p);
        if (Module.JESUS.on) jesus(mc, p);
        if (Module.KILLAURA.on && Module.KILLAURA.mode < 2) blindAura(mc, p);
        if (Module.AUTOCLICK.on) autoclick(mc, p);
        if (Module.NUKER.on && Module.NUKER.mode < 2) nuker(mc, p);
        if (Module.SCAFFOLD.on && Module.SCAFFOLD.mode == 0) scaffold(mc, p, false);
        if (Module.XRAY.on) nightVision(p);
        if (Module.SPIDER.on && p.horizontalCollision) {
            Vec3 d = p.getDeltaMovement();
            p.setDeltaMovement(d.x, 0.2, d.z);
        }
        if (Module.STEP.on) stepHeight(p, 2.0);
        if (Module.NOSLOW.on && p.isUsingItem() && p.onGround()) drive(p, 0.2);
        blink(mc);
        jumpWasDown = p.input.keyPresses.jump();
    }

    // ------------------------------------------------------------------ accès pour le pilotage par fichier (Pilot)

    static void requestMenu() {
        // Menu déjà ouvert : rien à faire (sinon la demande resterait en attente et le rouvrirait après sa fermeture).
        if (!menuOpen()) openRequested = true;
    }

    static boolean isAllowed(Minecraft mc) {
        return allowed(mc);
    }

    private static boolean menuOpen() {
        return Minecraft.getInstance().gui.screen() instanceof MenuScreen;
    }

    /** Clique le bouton marche / arrêt du module dans le menu ouvert. */
    static boolean menuPress(String id) {
        Runnable r = MenuScreen.TOGGLES.get(id);
        if (r == null || !menuOpen()) return false;
        r.run();
        return true;
    }

    /** Clique le bouton de mode du module dans le menu ouvert. */
    static boolean menuMode(String id) {
        Runnable r = MenuScreen.MODES.get(id);
        if (r == null || !menuOpen()) return false;
        r.run();
        return true;
    }

    static boolean menuAllOff() {
        if (!menuOpen() || MenuScreen.allOffAction == null) return false;
        MenuScreen.allOffAction.run();
        return true;
    }

    /** Modules actifs, avec leur mode : "fly(statique) speed(x3 (14 b/s))" ou "aucun". */
    static String state() {
        StringBuilder sb = new StringBuilder();
        for (Module m : Module.values())
            if (m.on) sb.append(m.id).append(m.modes.length == 0 ? "" : "(" + m.modes[m.mode] + ")").append(' ');
        return sb.length() == 0 ? "aucun" : sb.toString().trim();
    }

    static void toggle(Minecraft mc, Module m, boolean announce) {
        m.on = !m.on;
        LocalPlayer p = mc.player;
        if (p != null && announce) say(p, m.id + " : " + (m.on ? "ON (" + modeName(m) + ")" : "off"));
        if (m.on) enabled(mc, m);
        else cleanup(mc, m);
    }

    private static void allOff(Minecraft mc) {
        for (Module m : Module.values()) {
            if (!m.on) continue;
            m.on = false;
            cleanup(mc, m);
        }
    }

    private static String modeName(Module m) {
        return m.modes.length == 0 ? "" : m.modes[m.mode];
    }

    /** Changement de mode : applique tout de suite ce qui ne se recalcule pas à chaque tick. */
    static void cycleMode(Minecraft mc, Module m) {
        if (m.modes.length < 2) return;
        m.mode = (m.mode + 1) % m.modes.length;
        if (m == Module.XRAY && m.on) enabled(mc, m);
        if (m == Module.FLY && mc.player != null) mc.player.setNoGravity(false);
    }

    private static void enabled(Minecraft mc, Module m) {
        if (m == Module.XRAY) {
            xrayBlocks = buildXraySet(m.mode == 1);
            reloadChunks(mc);
        }
        if (m == Module.BLINK) blinkTicks = 0;
    }

    private static void cleanup(Minecraft mc, Module m) {
        LocalPlayer p = mc.player;
        if (p != null && (m == Module.JESUS || m == Module.FLY)) p.setNoGravity(false);
        if (p != null && m == Module.STEP) stepHeight(p, 0.6);
        if (m == Module.XRAY) {
            xrayBlocks = null;
            if (p != null) p.removeEffectNoUpdate(MobEffects.NIGHT_VISION);
            reloadChunks(mc);
        }
        if (m == Module.BLINK) flushHeld(mc);
    }

    /**
     * Balancement du bras, vu aussi par le serveur. Depuis la 26.3 LocalPlayer.swing ne joue que l'animation locale :
     * le client vanilla envoie le clic dans un paquet à part (voir Minecraft.startAttack).
     */
    private static void swing(LocalPlayer p) {
        p.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, false);
        p.connection.send(ServerboundPunchPacket.INSTANCE);
    }

    // ------------------------------------------------------------------ mouvement

    /** Impose une vitesse horizontale (blocs par tick) dans la direction des touches de marche. */
    private static void drive(LocalPlayer p, double v) {
        Input in = p.input.keyPresses;
        double fwd = (in.forward() ? 1 : 0) - (in.backward() ? 1 : 0);
        double str = (in.left() ? 1 : 0) - (in.right() ? 1 : 0);
        if (fwd == 0 && str == 0) return;
        double yaw = Math.toRadians(p.getYRot());
        double sin = Math.sin(yaw), cos = Math.cos(yaw);
        double dx = -sin * fwd + cos * str;
        double dz = cos * fwd + sin * str;
        double len = Math.sqrt(dx * dx + dz * dz);
        Vec3 d = p.getDeltaMovement();
        p.setDeltaMovement(dx / len * v, d.y, dz / len * v);
    }

    private static void fly(LocalPlayer p) {
        Vec3 d = p.getDeltaMovement();
        boolean jump = p.input.keyPresses.jump();
        switch (Module.FLY.mode) {
            case 1 -> { // chute lente : la gravité joue, mais la vitesse de chute est plafonnée
                p.setNoGravity(false);
                if (!p.onGround() && d.y < -0.05) p.setDeltaMovement(d.x, -0.05, d.z);
            }
            case 2 -> { // sauts en l'air : un vrai saut à chaque appui, même sans sol
                p.setNoGravity(false);
                if (jump && !jumpWasDown && !p.onGround()) p.setDeltaMovement(d.x, 0.42, d.z);
            }
            default -> { // statique : altitude maintenue
                p.setNoGravity(true);
                p.setDeltaMovement(d.x, jump ? 0.45 : (p.input.keyPresses.shift() ? -0.2 : 0.0), d.z);
            }
        }
    }

    /** Marche sur l'eau : on monte hors de l'eau, puis on flotte juste au-dessus de la surface. */
    private static void jesus(Minecraft mc, LocalPlayer p) {
        BlockPos feet = p.blockPosition();
        BlockState at = mc.level.getBlockState(feet);
        BlockState below = mc.level.getBlockState(feet.below());
        Vec3 d = p.getDeltaMovement();
        if (at.is(Blocks.WATER)) {
            p.setNoGravity(false);
            p.setDeltaMovement(d.x, 0.2, d.z);
        } else if (below.is(Blocks.WATER) && at.isAir()) {
            p.setNoGravity(true);
            p.setDeltaMovement(d.x, 0.0, d.z);
        } else {
            p.setNoGravity(false);
        }
    }

    private static void stepHeight(LocalPlayer p, double h) {
        AttributeInstance a = p.getAttribute(Attributes.STEP_HEIGHT);
        if (a != null && a.getBaseValue() != h) a.setBaseValue(h);
    }

    /** Blink : les paquets de mouvement sont retenus par BlinkMixin, puis envoyés d'un coup à intervalle fixe. */
    private static void blink(Minecraft mc) {
        holdMoves = Module.BLINK.on;
        if (!Module.BLINK.on) return;
        if (++blinkTicks >= (Module.BLINK.mode == 0 ? 40 : 80)) {
            blinkTicks = 0;
            flushHeld(mc);
        }
    }

    private static void flushHeld(Minecraft mc) {
        boolean was = holdMoves;
        holdMoves = false;
        Packet<?> pk;
        while ((pk = held.poll()) != null) if (mc.getConnection() != null) mc.getConnection().send(pk);
        holdMoves = was && Module.BLINK.on;
    }

    // ------------------------------------------------------------------ combat

    private static List<LivingEntity> targets(Minecraft mc, LocalPlayer p, double min, double max) {
        List<LivingEntity> list = mc.level.getEntitiesOfClass(LivingEntity.class, p.getBoundingBox().inflate(max + 1),
                e -> e != p && e.isAlive() && p.distanceTo(e) > min && p.distanceTo(e) < max);
        list.sort(Comparator.comparingDouble(p::distanceTo));
        return list;
    }

    /** Killaura sans rotation : le serveur voit des coups portés sans regarder la cible. */
    private static void blindAura(Minecraft mc, LocalPlayer p) {
        boolean multi = Module.KILLAURA.mode == 0;
        if (tick % (multi ? 5 : 10) != 0) return;
        int n = 0;
        for (LivingEntity e : targets(mc, p, 0, 3.0)) {
            mc.gameMode.attack(p, e);
            if (++n >= (multi ? 4 : 1)) break;
        }
        if (n > 0) swing(p);
    }

    /** Killaura à rotation silencieuse : le serveur voit un regard posé sur la cible à chaque coup. */
    private static void planAura(Minecraft mc, LocalPlayer p) {
        boolean switching = Module.KILLAURA.mode == 3;
        if (tick % (switching ? 3 : 10) != 0) return;
        List<LivingEntity> list = targets(mc, p, 0, 3.0);
        if (list.isEmpty()) return;
        LivingEntity e = switching ? list.get(auraIndex++ % list.size()) : list.get(0);
        aim(p, e.getBoundingBox().getCenter(), () -> {
            mc.gameMode.attack(p, e);
            swing(p);
        });
    }

    /** Reach : le mob le plus proche dans la tranche de distance du mode, visé par rotation silencieuse. */
    private static void planReach(Minecraft mc, LocalPlayer p) {
        if (tick % 6 != 0) return;
        double[][] bands = {{3.3, 5.5}, {3.3, 4.2}, {3.1, 3.45}};
        double[] b = bands[Module.REACH.mode];
        List<LivingEntity> list = targets(mc, p, b[0], b[1]);
        if (list.isEmpty()) return;
        LivingEntity e = list.get(0);
        aim(p, e.getBoundingBox().getCenter(), () -> {
            mc.gameMode.attack(p, e);
            swing(p);
        });
    }

    private static void autoclick(Minecraft mc, LocalPlayer p) {
        if (mc.gui.screen() != null) return;
        int n = switch (Module.AUTOCLICK.mode) {
            case 0 -> 2;
            case 1 -> tick % 2 == 0 ? 2 : 1;
            default -> 1;
        };
        for (int i = 0; i < n; i++) click(mc, p);
    }

    /** Un vrai clic gauche sur ce que vise le viseur : coup sur l'entité, début puis abandon de minage sur le bloc, clic dans le vide sinon. */
    private static void click(Minecraft mc, LocalPlayer p) {
        HitResult hit = mc.hitResult;
        if (hit instanceof EntityHitResult eh && eh.getEntity().isAlive()) {
            mc.gameMode.attack(p, eh.getEntity());
        } else if (hit instanceof BlockHitResult bh && hit.getType() == HitResult.Type.BLOCK) {
            mc.gameMode.startDestroyBlock(bh.getBlockPos(), bh.getDirection());
            mc.gameMode.stopDestroyBlock();
        } else {
            p.resetAttackStrengthTicker();
        }
        swing(p);
    }

    // ------------------------------------------------------------------ blocs

    private static List<BlockPos> nearbyBlocks(Minecraft mc, LocalPlayer p) {
        List<BlockPos> out = new ArrayList<>();
        BlockPos c = p.blockPosition();
        for (int dx = -2; dx <= 2; dx++)
            for (int dz = -2; dz <= 2; dz++)
                for (int dy = 0; dy <= 1; dy++) {
                    BlockPos pos = c.offset(dx, dy, dz);
                    if (pos.equals(c) || pos.equals(c.above())) continue;
                    BlockState s = mc.level.getBlockState(pos);
                    if (s.isAir() || !s.getFluidState().isEmpty()) continue;
                    out.add(pos);
                }
        return out;
    }

    /** Nuker sans rotation : tout autour (mode 0) ou seulement les blocs proches de l'axe du regard (mode 1). */
    private static void nuker(Minecraft mc, LocalPlayer p) {
        boolean front = Module.NUKER.mode == 1;
        Vec3 eye = p.getEyePosition(), look = p.getLookAngle();
        int done = 0;
        for (BlockPos pos : nearbyBlocks(mc, p)) {
            if (front) {
                Vec3 to = Vec3.atCenterOf(pos).subtract(eye).normalize();
                if (to.dot(look) < Math.cos(Math.toRadians(35))) continue;
            }
            mc.gameMode.startDestroyBlock(pos, Direction.UP);
            if (++done >= (front ? 2 : 6)) break;
        }
    }

    /** Nuker à rotation silencieuse : un bloc différent par tick, chaque fois regardé. */
    private static void planNuker(Minecraft mc, LocalPlayer p) {
        List<BlockPos> list = nearbyBlocks(mc, p);
        if (list.isEmpty()) return;
        BlockPos pos = list.get(nukerIndex++ % list.size());
        aim(p, Vec3.atCenterOf(pos), () -> mc.gameMode.startDestroyBlock(pos, Direction.UP));
    }

    private static void planScaffold(Minecraft mc, LocalPlayer p) {
        scaffold(mc, p, true);
    }

    /** Pose le bloc tenu sous les pieds dès que c'est vide ; avec {@code rotate}, en regardant la face visée. */
    private static void scaffold(Minecraft mc, LocalPlayer p, boolean rotate) {
        if (tick % 2 != 0) return;
        BlockPos target = p.blockPosition().below();
        if (!mc.level.getBlockState(target).isAir()) return;
        for (Direction dir : new Direction[] {Direction.DOWN, Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST}) {
            BlockPos nb = target.relative(dir);
            BlockState s = mc.level.getBlockState(nb);
            if (s.isAir() || !s.getFluidState().isEmpty()) continue;
            Direction face = dir.getOpposite();
            Vec3 hit = Vec3.atCenterOf(nb).add(face.getStepX() * 0.5, face.getStepY() * 0.5, face.getStepZ() * 0.5);
            Runnable place = () -> {
                mc.gameMode.useItemOn(p, InteractionHand.MAIN_HAND, new BlockHitResult(hit, face, nb, false));
                swing(p);
            };
            if (rotate) aim(p, hit, place);
            else place.run();
            return;
        }
    }

    // ------------------------------------------------------------------ xray

    private static Set<Block> buildXraySet(boolean containers) {
        Set<Block> set = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Block b : BuiltInRegistries.BLOCK) {
            String path = BuiltInRegistries.BLOCK.getKey(b).getPath();
            boolean ore = path.endsWith("_ore") || path.equals("ancient_debris");
            boolean box = containers && (path.contains("chest") || path.contains("spawner") || path.contains("barrel")
                    || path.contains("shulker_box"));
            if (ore || box) set.add(b);
        }
        return set;
    }

    /** Appelé par XrayMixin, y compris depuis les threads de construction des chunks. */
    public static boolean xrayHides(Block b) {
        Set<Block> set = xrayBlocks;
        return set != null && !set.contains(b);
    }

    private static void reloadChunks(Minecraft mc) {
        if (mc.level == null) return;
        mc.levelRenderer.invalidateCompiledGeometry(mc.level, mc.options, mc.gameRenderer.mainCamera(), mc.getBlockColors());
    }

    private static void nightVision(LocalPlayer p) {
        if (!p.hasEffect(MobEffects.NIGHT_VISION))
            p.forceAddEffect(new MobEffectInstance(MobEffects.NIGHT_VISION, -1, 0, false, false), null);
    }

    // ------------------------------------------------------------------ interface

    private static Component toggleLabel(Module m) {
        Component state = Component.literal(m.on ? "[ON] " : "[off] ")
                .withStyle(m.on ? ChatFormatting.GREEN : ChatFormatting.GRAY);
        return Component.empty().append(state).append(Component.literal(m.id));
    }

    private static Component modeLabel(Module m) {
        return Component.literal(m.modes.length == 0 ? "—" : m.modes[m.mode]);
    }

    private static Tooltip tip(Module m) {
        return Tooltip.create(Component.literal(m.desc + "\nContrôle Argus visé : " + m.target));
    }

    /** Menu : deux colonnes ; par module un bouton marche / arrêt et un bouton de mode. */
    private static final class MenuScreen extends Screen {
        /** Actions des boutons du menu ouvert, par identifiant de module : ce que fait un clic. */
        static final java.util.Map<String, Runnable> TOGGLES = new java.util.HashMap<>();
        static final java.util.Map<String, Runnable> MODES = new java.util.HashMap<>();
        static Runnable allOffAction;

        MenuScreen() {
            super(Component.literal("Argus CheatTest"));
        }

        @Override
        protected void init() {
            Minecraft mc = Minecraft.getInstance();
            Module[] ms = Module.values();
            int rows = (ms.length + 1) / 2;
            int h = 20, gap = 2;
            int colW = Math.min(300, (this.width - 16) / 2);
            int toggleW = Math.min(84, colW / 3);
            int modeW = colW - toggleW - 2;
            int left = this.width / 2 - colW - 2;
            int total = (rows + 2) * (h + gap);
            int top = Math.max(4, this.height / 2 - total / 2);

            Button head = Button.builder(Component.literal("Argus CheatTest — localhost uniquement — survol = description"), b -> { })
                    .bounds(left, top, colW * 2 + 4, h).build();
            head.active = false;
            this.addRenderableWidget(head);

            TOGGLES.clear();
            MODES.clear();
            for (int i = 0; i < ms.length; i++) {
                Module m = ms[i];
                int x = left + (i / rows) * (colW + 4);
                int y = top + (1 + i % rows) * (h + gap);
                Button[] tb = new Button[1], mb = new Button[1];
                Runnable press = () -> {
                    toggle(mc, m, false);
                    tb[0].setMessage(toggleLabel(m));
                };
                Runnable cycle = () -> {
                    cycleMode(mc, m);
                    mb[0].setMessage(modeLabel(m));
                };
                tb[0] = Button.builder(toggleLabel(m), b -> press.run()).bounds(x, y, toggleW, h).tooltip(tip(m)).build();
                this.addRenderableWidget(tb[0]);
                mb[0] = Button.builder(modeLabel(m), b -> cycle.run()).bounds(x + toggleW + 2, y, modeW, h).tooltip(tip(m)).build();
                mb[0].active = m.modes.length > 1;
                this.addRenderableWidget(mb[0]);
                TOGGLES.put(m.id, press);
                if (m.modes.length > 1) MODES.put(m.id, cycle);
            }
            int y = top + (rows + 1) * (h + gap);
            allOffAction = () -> {
                allOff(mc);
                this.rebuildWidgets();
            };
            this.addRenderableWidget(Button.builder(Component.literal("Tout désactiver"), b -> allOffAction.run())
                    .bounds(left, y, colW, h).build());
            this.addRenderableWidget(Button.builder(Component.literal("Fermer"), b -> this.onClose())
                    .bounds(left + colW + 4, y, colW, h).build());
        }

        @Override
        public boolean isPauseScreen() {
            return false;
        }
    }
}
