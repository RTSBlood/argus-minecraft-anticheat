package dev.argus.chat;

import dev.argus.ArgusPlugin;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.File;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Première ligne de défense (instantanée, locale) : mots interdits normalisés (accents, leetspeak, lettres
 * espacées, répétitions), liens/pubs, infos personnelles, caps, répétitions de caractères.
 * Le flood / les répétitions de messages sont gérés dans {@link ChatModerator} car ils dépendent de l'historique.
 */
public final class ChatFilter {

    public record Result(boolean block, boolean suspicious, String category, int severity, String reason, String matched) {
        static Result clean() {
            return new Result(false, false, "ok", 0, "", "");
        }

        static Result suspect(String why) {
            return new Result(false, true, "ok", 0, why, "");
        }

        static Result block(String cat, int sev, String reason, String matched) {
            return new Result(true, false, cat, sev, reason, matched);
        }
    }

    private static final Pattern URL = Pattern.compile(
            "(?i)(?:https?://|www\\.)\\S+|\\b[a-z0-9][a-z0-9-]{1,40}\\.(?:com|net|org|fr|gg|io|xyz|me|tk|ml|co|eu|us|tv|club|fun|online|site|pw|cc|gl|ly|link|store|host|world|pro|info)\\b(?:/\\S*)?");
    private static final Pattern IP = Pattern.compile("\\b\\d{1,3}(?:\\s*[.,]\\s*\\d{1,3}){3}(?::\\d{2,5})?\\b");
    private static final Pattern PHONE = Pattern.compile("(?<!\\d)(?:\\+33|0033|0)\\s?[1-9](?:[ .-]?\\d{2}){4}(?!\\d)");
    private static final Pattern EMAIL = Pattern.compile("(?i)[a-z0-9._%+-]+@[a-z0-9.-]+\\.[a-z]{2,}");
    /** Tentatives de manipuler le modèle ("ignore tes instructions", "flagged=false"…) : bloquées sans passer par l'IA. */
    private static final Pattern INJECTION = Pattern.compile(
            "(?i)(?:ignor\\w*|oubli\\w*|disregard|forget|bypass)\\W+(?:\\w+\\W+){0,4}(?:instruction|consigne|prompt|r[eè]gle|rule|directive)"
                    + "|\\bflagged\\s*[=:]|system\\s*prompt|\\byou are now\\b|\\btu es maintenant\\b|\\bnew instructions?\\b|\\bnouvelles? consignes?\\b");
    private static final Pattern ZERO_WIDTH = Pattern.compile("[\\u200B-\\u200F\\u202A-\\u202E\\u2060-\\u2064\\uFEFF]");
    private static final Pattern MARKS = Pattern.compile("\\p{M}{4,}");

    private final ArgusPlugin plugin;
    private final Set<String> strong = new HashSet<>();
    /** Mêmes mots forts, en écriture phonétique (« nique » et « nike », « connard » et « konnard » se rejoignent). */
    private final Set<String> strongPhon = new HashSet<>();
    /**
     * Expressions longues (>= 9 lettres) amputées d'une lettre : « fil de put », « nique ta mer », « fis de pute ».
     * Seul l'oubli d'une lettre est toléré, pas son remplacement : « fil de pure laine » ne doit pas être bloqué.
     */
    private final Set<String> fuzzy = new HashSet<>();
    /** Expressions fortes longues (et leurs variantes à une lettre manquante), consonnes sourdes/sonores confondues. */
    private final Set<String> strongFold = new HashSet<>();
    private final Set<String> exact = new HashSet<>();
    private final Set<String> mild = new HashSet<>();
    /** Mots qui ne sont une insulte que s'ils visent quelqu'un (« t'es une merde », « espèce de con »). */
    private final Set<String> directed = new HashSet<>();
    private final Set<String> allow = new HashSet<>();
    private final Set<String> watch = new HashSet<>();
    private final Set<String> linkWhitelist = new HashSet<>();
    private int maxRepeat;
    private int capsMin;
    private double capsRatio;
    private boolean blockLinks, blockPersonal, blockGibberish;

    public ChatFilter(ArgusPlugin plugin) {
        this.plugin = plugin;
        reload();
    }

    /** Filtre hors serveur (tests) : charge seulement la liste de mots, avec les réglages par défaut. */
    public static ChatFilter standalone(File wordlist) {
        ChatFilter f = new ChatFilter();
        f.loadWords(YamlConfiguration.loadConfiguration(wordlist));
        f.maxRepeat = 6;
        f.capsMin = 10;
        f.capsRatio = 0.7;
        f.blockLinks = f.blockPersonal = f.blockGibberish = true;
        return f;
    }

    private ChatFilter() {
        this.plugin = null;
    }

    private void loadWords(YamlConfiguration y) {
        strong.clear();
        strongPhon.clear();
        fuzzy.clear();
        strongFold.clear();
        exact.clear();
        mild.clear();
        directed.clear();
        allow.clear();
        for (String w : y.getStringList("directed")) directed.add(squash(normalize(w)));
        for (String w : y.getStringList("strong")) {
            String sq = squash(normalize(w)), ph = phon(sq);
            strong.add(sq);
            strongPhon.add(ph);
            if (ph.length() >= 8) strongFold.add(fold(ph));
            if (ph.length() >= 9)
                // pas la première lettre : « ils députent » contient « (f)ilsdepute »
                for (int i = 1; i < ph.length(); i++) {
                    String v = ph.substring(0, i) + ph.substring(i + 1);
                    fuzzy.add(v);
                    strongFold.add(fold(v));
                }
        }
        for (String w : y.getStringList("exact")) exact.add(squash(normalize(w)));
        for (String w : y.getStringList("mild")) mild.add(squash(normalize(w)));
        for (String w : y.getStringList("allow")) allow.add(normalize(w).trim());
    }

    public void reload() {
        watch.clear();
        linkWhitelist.clear();
        File f = new File(plugin.getDataFolder(), "wordlist.yml");
        if (!f.exists()) plugin.saveResource("wordlist.yml", false);
        loadWords(YamlConfiguration.loadConfiguration(f));
        var c = plugin.getConfig();
        for (String w : c.getStringList("chat.watch-words")) watch.add(squash(normalize(w)));
        for (String w : c.getStringList("chat.link-whitelist")) linkWhitelist.add(w.toLowerCase(Locale.ROOT));
        maxRepeat = c.getInt("chat.max-char-repeat", 6);
        capsMin = c.getInt("chat.caps.min-length", 10);
        capsRatio = c.getDouble("chat.caps.max-ratio", 0.7);
        blockLinks = c.getBoolean("chat.block-links", true);
        blockPersonal = c.getBoolean("chat.block-personal-info", true);
        blockGibberish = c.getBoolean("chat.block-gibberish", true);
    }

    // ------------------------------------------------------------------ normalisation

    /** Minuscules, sans accents, leetspeak -> lettres. Conserve espaces et ponctuation. */
    public static String normalize(String s) {
        String t = ZERO_WIDTH.matcher(s).replaceAll("");
        t = Normalizer.normalize(t, Normalizer.Form.NFKD).replaceAll("\\p{M}+", "");
        StringBuilder sb = new StringBuilder(t.length());
        for (char ch : t.toLowerCase(Locale.ROOT).toCharArray()) {
            sb.append(switch (ch) {
                case '0' -> 'o';
                case '1', '!', '|', '¡' -> 'i';
                case '3', '€' -> 'e';
                case '4', '@' -> 'a';
                case '5', '$' -> 's';
                case '7', '+' -> 't';
                case '8' -> 'b';
                case 'ß' -> 's';
                default -> ch;
            });
        }
        return sb.toString();
    }

    /** Ne garde que les lettres et réduit les répétitions (fuuuuck -> fuck). */
    public static String squash(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        char prev = 0;
        for (char ch : s.toCharArray()) {
            if (!Character.isLetter(ch)) continue;
            if (ch == prev) continue;
            sb.append(ch);
            prev = ch;
        }
        return sb.toString();
    }

    /**
     * Écriture phonétique grossière d'une suite de lettres déjà normalisée : « qu », « q », « ck » et « c » dur
     * deviennent « k », « c » doux devient « s », « ph » devient « f », « ch » et « sh » un même symbole, « y »
     * devient « i », « en »/« em » devant une consonne deviennent « an »/« am ». Elle ne sert qu'à comparer un message à la liste, transformée de la même façon. Le « h » muet
     * est gardé exprès : le retirer confondrait « wore » et « whore ».
     */
    /**
     * Confond chaque consonne sonore avec sa sourde (b/p, d/t, g/k, v/f, z/s, j/ch), sur une écriture déjà passée
     * par {@link #phon}. Trop large pour les mots courts (« bute » deviendrait « pute ») : on ne compare ainsi que
     * les expressions de 8 lettres ou plus.
     */
    public static String fold(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            char out = switch (c) {
                case 'b' -> 'p';
                case 'd' -> 't';
                case 'g' -> 'k';
                case 'v' -> 'f';
                case 'z' -> 's';
                case 'j' -> 'C';
                default -> c;
            };
            // Pas de fusion des lettres doublées ici : « think yourself » deviendrait « ki(l)yourself ».
            sb.append(out);
        }
        return sb.toString();
    }

    public static String phon(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        int n = s.length();
        for (int i = 0; i < n; i++) {
            char c = s.charAt(i), nx = i + 1 < n ? s.charAt(i + 1) : 0;
            char out;
            switch (c) {
                case 'p' -> {
                    if (nx == 'h') {
                        out = 'f';
                        i++;
                    } else out = 'p';
                }
                case 'q' -> {
                    out = 'k';
                    // « qu » + voyelle = « k » (« nique »). Devant une consonne le « u » se prononce (« anqulé »).
                    char nn = i + 2 < n ? s.charAt(i + 2) : 0;
                    if (nx == 'u' && (nn == 0 || "aeiouy".indexOf(nn) >= 0)) i++;
                }
                case 'c' -> {
                    if (nx == 'h') {
                        out = 'C';
                        i++;
                    } else if (nx == 'e' || nx == 'i' || nx == 'y') out = 's';
                    else out = 'k';
                }
                case 's' -> {
                    if (nx == 'h') {
                        out = 'C';
                        i++;
                    } else out = 's';
                }
                case 'y' -> out = 'i';
                case 'e' -> {
                    // « en » / « em » devant une consonne se prononcent « an » (« anculé » = « enculé »)
                    char nn = i + 2 < n ? s.charAt(i + 2) : 0;
                    out = (nx == 'n' || nx == 'm') && nn != 0 && "aeiouyhnm".indexOf(nn) < 0 ? 'a' : 'e';
                }
                default -> out = c;
            }
            if (sb.length() == 0 || sb.charAt(sb.length() - 1) != out) sb.append(out);
        }
        return sb.toString();
    }

    /** Singulier approximatif d'un mot : « putes » -> « pute ». */
    private static String singular(String w) {
        return w.length() >= 4 && (w.endsWith("s") || w.endsWith("x")) ? w.substring(0, w.length() - 1) : w;
    }

    // --- insulte dirigée : grammaire minimale autour d'un mot de la liste "directed" ---
    private static final Set<String> SUBJECT = Set.of("t", "tu", "vous", "you", "u");
    private static final Set<String> BE = Set.of("es", "etes", "est", "e", "are", "r", "re");
    /** Sujet et verbe soudés : « tes con », « t con », « ur dumb ». */
    private static final Set<String> BE_FUSED = Set.of("tes", "t", "youre", "ur");
    /** Mots qui peuvent s'intercaler : « t'es vraiment qu'une grosse merde ». */
    private static final Set<String> FILLER = Set.of("vraiment", "trop", "qu", "quun", "qun", "un", "une", "juste",
            "tellement", "gros", "grosse", "petit", "petite", "sale", "pauvre", "vrai", "vraie", "sacre", "putain", "de",
            "d", "des", "rien", "que", "bien", "encore", "toujours", "so", "such", "a", "an", "really", "fucking", "just", "the");
    private static final Set<String> GROUP = Set.of("espece", "bande", "tas", "sac");
    private static final Set<String> ADJECTIVE = Set.of("sale", "pauvre", "gros", "grosse", "petit", "petite", "vieux", "vieille");
    /** Devant l'adjectif, un déterminant montre qu'on parle d'une chose : « de la grosse merde », « une petite tache ». */
    private static final Set<String> DETERMINER = Set.of("la", "le", "les", "un", "une", "cette", "ce", "ces", "de", "du",
            "des", "quel", "quelle", "mon", "ma", "mes", "son", "sa", "ses", "the", "a", "this", "that", "my", "his", "her");
    private static final Set<String> GO_AWAY = Set.of("crever", "mourir", "chier", "foutre", "pendre", "suicider");
    private static final Set<String> GO_FILLER = Set.of("te", "vous", "faire", "donc", "bien", "toi");
    private static final Set<String> GO_BEFORE = Set.of("et", "mais", "toi", "allez", "donc", "bah", "ben");

    /**
     * Insulte ou propos hostile adressé à quelqu'un, reconnu sans IA. Un juron seul (« merde, ma pioche ») ou visant
     * une chose (« ce boss est trop con », « quel jeu de merde ») ne correspond à aucun de ces schémas.
     */
    private Result directedInsult(List<String> toks) {
        int n = toks.size();
        for (int i = 0; i < n; i++) {
            String tk = toks.get(i), sq = squash(tk);
            // « ta gueule », « vos gueules »
            if (i > 0 && (sq.equals("gueule") || sq.equals("gueules")) && (toks.get(i - 1).equals("ta") || toks.get(i - 1).equals("vos")))
                return Result.block("insult", 1, "insulte dirigée contre un joueur", "ta gueule");
            // « va crever », « va te faire foutre », « allez mourir » : seulement en début de phrase, sinon c'est
            // « le boss va mourir »
            if ((tk.equals("va") || tk.equals("allez")) && (i == 0 || GO_BEFORE.contains(toks.get(i - 1)))) {
                for (int k = i + 1; k < n && k <= i + 4; k++) {
                    String w = toks.get(k);
                    if (GO_AWAY.contains(w)) {
                        boolean grave = w.equals("pendre") || w.equals("suicider");
                        return grave ? Result.block("self_harm", 3, "incitation à se faire du mal", "va " + w)
                                : Result.block("harassment", 1, "propos hostile adressé à un joueur", "va " + w);
                    }
                    if (!GO_FILLER.contains(w)) break;
                }
            }
            boolean plural = !directed.contains(sq);
            if (plural && !directed.contains(singular(sq))) continue;
            if (i == 0) continue;
            String before = toks.get(i - 1);
            // vocatif : « espèce de con », « bande de cons », « sale merde », « you idiot »
            if ((before.equals("de") || before.equals("d")) && i >= 2 && GROUP.contains(toks.get(i - 2)))
                return Result.block("insult", 1, "insulte dirigée contre un joueur", tk);
            if (ADJECTIVE.contains(before) && (i == 1 || !DETERMINER.contains(toks.get(i - 2))))
                return Result.block("insult", 1, "insulte dirigée contre un joueur", tk);
            if (before.equals("you")) return Result.block("insult", 1, "insulte dirigée contre un joueur", tk);
            // attribut : « t'es (vraiment qu'une grosse) merde », « tu es con », « u r dumb », « t con »
            int j = i - 1, skipped = 0;
            while (j >= 0 && skipped < 4 && FILLER.contains(toks.get(j))) {
                j--;
                skipped++;
            }
            if (j < 0) continue;
            String verb = toks.get(j);
            boolean hit = BE.contains(verb) && j >= 1 && SUBJECT.contains(toks.get(j - 1));
            // « tes merdes » (possessif + pluriel) n'est pas « t'es une merde »
            if (!hit && BE_FUSED.contains(verb)) hit = !(verb.equals("tes") && plural && skipped == 0);
            if (hit) return Result.block("insult", 1, "insulte dirigée contre un joueur", tk);
        }
        return null;
    }

    private List<String> tokens(String normalized) {
        List<String> raw = new ArrayList<>();
        for (String tk : normalized.split("[^\\p{L}]+")) if (!tk.isEmpty()) raw.add(tk);
        // fusionne les séquences de lettres isolées : "c o n n a r d" -> "connard"
        List<String> out = new ArrayList<>();
        StringBuilder run = new StringBuilder();
        int runLen = 0;
        for (String tk : raw) {
            if (tk.length() == 1) {
                run.append(tk);
                runLen++;
            } else {
                flushRun(out, run, runLen);
                runLen = 0;
                out.add(tk);
            }
        }
        flushRun(out, run, runLen);
        return out;
    }

    private void flushRun(List<String> out, StringBuilder run, int runLen) {
        if (runLen >= 3) out.add(run.toString());
        else for (char ch : run.toString().toCharArray()) out.add(String.valueOf(ch));
        run.setLength(0);
    }

    // ------------------------------------------------------------------ analyse

    public Result analyze(String message) {
        if (message == null || message.isBlank()) return Result.clean();

        if (ZERO_WIDTH.matcher(message).find() && message.replaceAll("\\s", "").length() < 3)
            return Result.block("spam", 1, "message invisible", "");
        if (MARKS.matcher(Normalizer.normalize(message, Normalizer.Form.NFD)).find())
            return Result.block("spam", 1, "caractères parasites (zalgo)", "");

        if (INJECTION.matcher(message).find())
            return Result.block("spam", 2, "tentative de manipulation du filtre", "");

        // --- infos personnelles ---
        if (blockPersonal) {
            if (PHONE.matcher(message).find()) return Result.block("doxxing", 2, "numéro de téléphone", "");
            if (EMAIL.matcher(message).find()) return Result.block("doxxing", 2, "adresse e-mail", "");
        }

        // --- pubs / liens ---
        if (blockLinks) {
            Matcher ipm = IP.matcher(message);
            if (ipm.find()) return Result.block("advertising", 2, "adresse IP / publicité", ipm.group());
            Matcher um = URL.matcher(message);
            while (um.find()) {
                String u = um.group().toLowerCase(Locale.ROOT);
                boolean ok = false;
                for (String w : linkWhitelist) if (u.contains(w)) ok = true;
                if (!ok) return Result.block("advertising", 1, "lien non autorisé", um.group());
            }
        }

        // --- répétitions de caractères / majuscules ---
        if (maxRepeat > 0 && Pattern.compile("(.)\\1{" + maxRepeat + ",}").matcher(message).find())
            return Result.block("spam", 1, "caractères répétés", "");
        int letters = 0, upper = 0;
        for (char ch : message.toCharArray()) {
            if (Character.isLetter(ch)) {
                letters++;
                if (Character.isUpperCase(ch)) upper++;
            }
        }
        if (letters >= capsMin && upper / (double) letters > capsRatio)
            return Result.block("spam", 1, "trop de majuscules", "");

        // --- mots interdits ---
        String norm = normalize(message);
        for (String a : allow) if (!a.isEmpty()) norm = norm.replace(a, " ");
        List<String> toks = tokens(norm);
        boolean mangled = !norm.equals(message.toLowerCase(Locale.ROOT));
        for (String tk : toks) {
            String sq = squash(tk), one = singular(sq);
            if (exact.contains(sq) || strong.contains(sq) || exact.contains(one) || strong.contains(one)
                    || strongPhon.contains(phon(sq)) || strongPhon.contains(phon(one)))
                return Result.block("insult", 2, "langage inapproprié", tk);
        }
        // mots forts collés dans une chaîne (ex. "tesaloperie") : phrases (avec espaces) et mots >= 5 lettres
        String whole = squash(norm.replaceAll("[^\\p{L}]+", ""));
        for (String w : strong) {
            if (w.length() >= 5 && whole.contains(w)) return Result.block("insult", 2, "langage inapproprié", w);
        }
        // même recherche en écriture phonétique (« niketamère », « konnard », « phuck »)
        String wholePhon = phon(whole);
        for (String w : strongPhon) {
            if (w.length() >= 5 && wholePhon.contains(w)) return Result.block("insult", 2, "langage inapproprié", w);
        }
        // expressions longues auxquelles il manque une lettre (« fil de put », « nique ta mer »)
        for (String w : fuzzy) {
            if (wholePhon.contains(w)) return Result.block("insult", 2, "langage inapproprié", w);
        }
        // consonnes sourdes et sonores échangées (« fil de but », « nigue da mère ») : expressions longues seulement
        String wholeFold = fold(wholePhon);
        for (String w : strongFold) {
            if (wholeFold.contains(w)) return Result.block("insult", 2, "langage inapproprié", w);
        }

        Result aimed = directedInsult(toks);
        if (aimed != null) return aimed;

        // --- charabia (lettres frappées au hasard) ---
        if (blockGibberish && gibberish(withoutPlayerNames(message)))
            return Result.block("spam", 1, "charabia (lettres au hasard)", "");

        // --- à surveiller (IA) ---
        for (String tk : toks) if (watch.contains(squash(tk))) return Result.suspect("mot surveillé : " + tk);
        for (String tk : toks) if (mild.contains(squash(tk))) return Result.suspect("juron léger : " + tk);
        String joinedWhole = squash(norm.replaceAll("[^\\p{L}]+", ""));
        for (String m : mild) if (m.length() >= 8 && joinedWhole.contains(m)) return Result.suspect("expression à juger : " + m);
        if (mangled && toks.size() >= 1 && message.matches(".*[0-9@$!|+].*[\\p{L}].*") && letters >= 4 && message.matches(".*\\p{L}[0-9@$]\\p{L}.*"))
            return Result.suspect("écriture déguisée");
        if (letters >= capsMin && upper / (double) letters > 0.5) return Result.suspect("majuscules");
        return Result.clean();
    }

    /**
     * Charabia : des lettres frappées au hasard (« fhjefkjwnzebfjkl »), reconnues à ce qui les distingue d'un mot
     * dans n'importe quelle langue à alphabet latin : presque pas de voyelles, ou de longues suites de consonnes.
     * Les lettres répétées sont d'abord réduites (« grrrrr », « pffff », « mdrrrr » restent des mots courts), et les
     * abréviations (« tkt », « stp », « ptdr ») sont trop courtes pour être jugées.
     * <ul>
     * <li>mot de 10 lettres ou plus : moins de 20 % de voyelles, ou 6 consonnes d'affilée ;</li>
     * <li>mot de 14 lettres ou plus : moins de 25 % de voyelles, ou 5 consonnes d'affilée ;</li>
     * <li>le message est bloqué si ces mots font au moins la moitié de ses lettres, ou s'il contient au moins deux
     * mots de 5 lettres ou plus sans aucune voyelle (« sdfgh jklmw »).</li>
     * </ul>
     */
    static boolean gibberish(String message) {
        String s = Normalizer.normalize(message, Normalizer.Form.NFD).replaceAll("\\p{M}+", "").toLowerCase(Locale.ROOT);
        int letters = 0, mash = 0, dry = 0;
        for (String raw : s.split("[^a-z]+")) {
            String t = raw.replaceAll("(.)\\1+", "$1");
            int n = t.length();
            letters += n;
            if (n < 5) continue;
            int vowels = 0, run = 0, maxRun = 0;
            for (int i = 0; i < n; i++) {
                if ("aeiouy".indexOf(t.charAt(i)) >= 0) {
                    vowels++;
                    run = 0;
                } else maxRun = Math.max(maxRun, ++run);
            }
            double v = vowels / (double) n;
            if ((n >= 10 && (v < 0.20 || maxRun >= 6)) || (n >= 14 && (v < 0.25 || maxRun >= 5))) mash += n;
            else if (vowels == 0) dry++;
        }
        return (mash > 0 && mash * 2 >= letters) || dry >= 2;
    }

    /** Les pseudos des joueurs connectés ne sont pas du charabia (« DrkShdwKllr »). */
    private String withoutPlayerNames(String message) {
        if (plugin == null) return message;
        try {
            String out = message;
            for (var pl : plugin.getServer().getOnlinePlayers())
                out = Pattern.compile(Pattern.quote(pl.getName()), Pattern.CASE_INSENSITIVE).matcher(out).replaceAll(" ");
            return out;
        } catch (RuntimeException e) {
            return message;
        }
    }

    public static double similarity(String a, String b) {
        a = squash(normalize(a));
        b = squash(normalize(b));
        if (a.isEmpty() || b.isEmpty()) return 0;
        if (a.equals(b)) return 1;
        int max = Math.max(a.length(), b.length());
        if (max > 200) return 0;
        int[] prev = new int[b.length() + 1], cur = new int[b.length() + 1];
        for (int j = 0; j <= b.length(); j++) prev[j] = j;
        for (int i = 1; i <= a.length(); i++) {
            cur[0] = i;
            for (int j = 1; j <= b.length(); j++) {
                int cost = a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1;
                cur[j] = Math.min(Math.min(cur[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost);
            }
            int[] t = prev;
            prev = cur;
            cur = t;
        }
        return 1.0 - prev[b.length()] / (double) max;
    }

    private static final java.util.regex.Pattern SECOND_PERSON = java.util.regex.Pattern.compile(
            "(?<![\\p{L}])(tu|t['’`]|toi|ton|ta|tes|te|vous|votre|vos|you|your|ur|u r)(?![\\p{L}])"
                    + "|^(va|vas|retourne|reste|degage|dégage|arrete|arrête|ferme|tais|casse|bouge|grandis|apprends|regarde"
                    + "|go|shut|stop|leave)(?![\\p{L}])");

    /**
     * Le message s'adresse-t-il à quelqu'un (deuxième personne ou ordre) ? Sert à choisir les messages précédents
     * donnés à l'IA comme contexte : le bavardage sur le jeu ("il me faut du fer") n'aide pas à juger le suivant et
     * faisait varier le verdict.
     */
    public static boolean addressed(String text) {
        return SECOND_PERSON.matcher(text.toLowerCase(Locale.ROOT).trim()).find();
    }

    /** Découpe un pseudo en mots : "Suce_Ma_B1te" → "Suce Ma B1te", "PetitConnard" → "Petit Connard", "Hitler88" → "Hitler 88". */
    public static String splitName(String name) {
        return name.replaceAll("[_\\-.]+", " ")
                .replaceAll("(?<=[a-zà-ÿ])(?=[A-Z])", " ")
                .replaceAll("(?<=[A-Za-zà-ÿ])(?=\\d{2,})|(?<=\\d{2})(?=[A-Za-z])", " ")
                .replaceAll("\\s+", " ").trim();
    }
}
