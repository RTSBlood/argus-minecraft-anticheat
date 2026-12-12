package dev.argus.cheattest;

import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.minecraft.client.player.LocalPlayer;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Pilotage par fichier, pour rejouer les tests de l'anti-cheat sans personne au clavier.
 *
 * Actif seulement si le dossier {@code <dossier du jeu>/pilot} existe (un client normal ne l'a pas).
 * On y dépose {@code cmd.txt} (une commande par ligne, exécutées dans l'ordre) ; le mod le lit, le supprime,
 * écrit ce qu'il a fait dans {@code log.txt} et son état dans {@code status.txt} deux fois par seconde.
 *
 * Commandes : wait N (ticks) · menu · close · press MODULE (bouton marche/arrêt du menu) · mode MODULE (bouton de
 * mode) · alloff (bouton « Tout désactiver ») · key NOM N (forward, back, left, right, jump, sneak, sprint, tenue
 * N ticks) · look YAW PITCH · slot N · chat TEXTE · shot NOM · connect (toujours 127.0.0.1:25565) · quit.
 * Les modules restent soumis à la règle du mod : rien hors d'un serveur local.
 */
final class Pilot {
    private static final String LOCAL = "127.0.0.1:25565";
    private static boolean checked, active;
    private static File dir;
    private static int ticks, waitTicks;
    private static final ArrayDeque<String> queue = new ArrayDeque<>();
    private static final Map<KeyMapping, Integer> holds = new HashMap<>();

    private Pilot() {}

    static void tick(Minecraft mc) {
        if (!checked) {
            checked = true;
            dir = new File(mc.gameDirectory, "pilot");
            active = dir.isDirectory();
            if (active) log("pilote actif");
        }
        if (!active) return;
        ticks++;
        holds.entrySet().removeIf(e -> {
            int left = e.getValue() - 1;
            e.getKey().setDown(left > 0);
            e.setValue(left);
            return left <= 0;
        });
        if (ticks % 2 == 0) read();
        if (waitTicks > 0) waitTicks--;
        while (waitTicks == 0 && !queue.isEmpty()) {
            String line = queue.pollFirst();
            String result;
            try {
                result = run(mc, line);
            } catch (RuntimeException ex) {
                result = "ERREUR " + ex;
            }
            log(line + "  ->  " + result);
        }
        if (ticks % 10 == 0) status(mc);
    }

    private static void read() {
        File f = new File(dir, "cmd.txt");
        if (!f.isFile()) return;
        try {
            List<String> lines = Files.readAllLines(f.toPath(), StandardCharsets.UTF_8);
            Files.delete(f.toPath());
            for (String l : lines) if (!l.isBlank() && !l.startsWith("#")) queue.addLast(l.trim());
        } catch (Exception ex) {
            log("lecture de cmd.txt impossible : " + ex);
        }
    }

    private static String run(Minecraft mc, String line) {
        String[] a = line.split("\\s+", 2);
        String arg = a.length > 1 ? a[1].trim() : "";
        LocalPlayer p = mc.player;
        switch (a[0].toLowerCase(Locale.ROOT)) {
            case "wait" -> {
                waitTicks = Math.max(1, Integer.parseInt(arg));
                return "attente";
            }
            case "menu" -> {
                CheatTestClient.requestMenu();
                return "menu demandé";
            }
            case "close" -> {
                if (mc.gui.screen() != null) mc.gui.setScreen(null);
                return "écran fermé";
            }
            case "press" -> {
                return CheatTestClient.menuPress(arg) ? "bouton cliqué : " + CheatTestClient.state() : "REFUSÉ (menu fermé ou module inconnu)";
            }
            case "mode" -> {
                return CheatTestClient.menuMode(arg) ? "mode changé : " + CheatTestClient.state() : "REFUSÉ (menu fermé, module inconnu ou sans mode)";
            }
            case "alloff" -> {
                return CheatTestClient.menuAllOff() ? "tout désactivé" : "REFUSÉ (menu fermé)";
            }
            case "key" -> {
                String[] k = arg.split("\\s+");
                KeyMapping km = switch (k[0]) {
                    case "forward" -> mc.options.keyUp;
                    case "back" -> mc.options.keyDown;
                    case "left" -> mc.options.keyLeft;
                    case "right" -> mc.options.keyRight;
                    case "jump" -> mc.options.keyJump;
                    case "sneak" -> mc.options.keyShift;
                    case "sprint" -> mc.options.keySprint;
                    default -> null;
                };
                if (km == null) return "touche inconnue";
                int n = k.length > 1 ? Integer.parseInt(k[1]) : 1;
                km.setDown(true);
                holds.put(km, n);
                return "tenue " + n + " ticks";
            }
            case "look" -> {
                if (p == null) return "pas en jeu";
                String[] k = arg.split("\\s+");
                p.setYRot(Float.parseFloat(k[0]));
                p.setXRot(Float.parseFloat(k[1]));
                return "regard tourné";
            }
            case "slot" -> {
                if (p == null) return "pas en jeu";
                p.getInventory().setSelectedSlot(Math.max(0, Math.min(8, Integer.parseInt(arg))));
                return "case sélectionnée";
            }
            case "chat" -> {
                if (p == null) return "pas en jeu";
                if (arg.startsWith("/")) p.connection.sendCommand(arg.substring(1));
                else p.connection.sendChat(arg);
                return "envoyé";
            }
            case "shot" -> {
                String name = arg.replaceAll("[^A-Za-z0-9_-]", "_") + ".png";
                Screenshot.grab(mc.gameDirectory, name, mc.gameRenderer.mainRenderTarget(), 1, c -> log("capture : " + c.getString()));
                return "capture demandée (" + name + ")";
            }
            case "connect" -> {
                if (p != null) return "déjà en jeu";
                ConnectScreen.startConnecting(new TitleScreen(), mc, ServerAddress.parseString(LOCAL),
                        new ServerData("local", LOCAL, ServerData.Type.OTHER), false, null);
                return "connexion à " + LOCAL;
            }
            case "quit" -> {
                mc.stop();
                return "arrêt du jeu";
            }
            default -> {
                return "commande inconnue";
            }
        }
    }

    private static void status(Minecraft mc) {
        LocalPlayer p = mc.player;
        Screen s = mc.gui.screen();
        StringBuilder sb = new StringBuilder();
        sb.append("tick=").append(ticks).append('\n');
        sb.append("en_jeu=").append(p != null).append('\n');
        sb.append("serveur_local=").append(CheatTestClient.isAllowed(mc)).append('\n');
        sb.append("ecran=").append(s == null ? "aucun" : s.getClass().getSimpleName() + " « " + s.getTitle().getString() + " »").append('\n');
        if (p != null) {
            sb.append(String.format(Locale.ROOT, "pos=%.2f %.2f %.2f%n", p.getX(), p.getY(), p.getZ()));
            sb.append(String.format(Locale.ROOT, "regard=%.1f %.1f%n", p.getYRot(), p.getXRot()));
            sb.append("au_sol=").append(p.onGround()).append('\n');
            sb.append("vie=").append(p.getHealth()).append('\n');
            sb.append("objet=").append(p.getMainHandItem().getItem()).append('\n');
        }
        sb.append("modules=").append(CheatTestClient.state()).append('\n');
        sb.append("file=").append(queue.size()).append(" attente=").append(waitTicks).append('\n');
        try {
            Files.writeString(new File(dir, "status.txt").toPath(), sb.toString(), StandardCharsets.UTF_8);
        } catch (Exception ignored) {
        }
    }

    private static void log(String s) {
        try {
            Files.writeString(new File(dir, "log.txt").toPath(), "[" + ticks + "] " + s + "\n", StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (Exception ignored) {
        }
    }
}
