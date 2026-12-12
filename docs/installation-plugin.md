# Installer le plugin Argus

## 1. Prérequis

- **Java 25** ([Adoptium](https://adoptium.net), Microsoft Build of OpenJDK ou autre). Vérifie avec `java -version`.
- Un serveur **Folia 26.3** : télécharge le jar sur [papermc.io/downloads/folia](https://papermc.io/downloads/folia). Argus a été testé avec le build 30.
- Facultatif, pour le filtre de chat par IA : **Ollama** et le modèle `gemma3:12b`. Voir [ia-locale.md](ia-locale.md).

## 2. Préparer le serveur Folia

Dans un dossier vide :

```bash
java -Xms1G -Xmx3G -XX:+UseG1GC -jar folia-26.3-30.jar --nogui
```

Au premier lancement, le serveur s'arrête et demande d'accepter le contrat d'utilisation de Minecraft. Lis-le, mets `eula=true` dans `eula.txt`, puis relance.

## 3. Installer Argus

1. Télécharge `Argus-x.y.z.jar` dans les [Releases](../../../releases).
2. Copie-le dans le dossier `plugins/` du serveur.
3. Redémarre le serveur. Au démarrage, Argus crée `plugins/Argus/` :

| Fichier | Rôle |
|---|---|
| `config.yml` | tous les réglages ; le jeton MCP y est généré au premier démarrage |
| `wordlist.yml` | mots interdits des règles rapides (modifiable) |
| `journal/AAAA-MM-JJ.jsonl` | journal des événements, un fichier par jour |
| `chat-blocked.jsonl` | historique des messages bloqués, avec la raison, l'origine (`[panneau]`, `[/msg]`, `[livre]`, `[enclume]`, `[pseudo]`…) et la cause |
| `chat-review.jsonl` | file de relecture : ce que l'IA a bloqué, ou laissé passer avec un doute |
| `chat-reviewed.yml` | verdicts rendus à la relecture ; ils priment ensuite sur l'IA |
| `mutes.json` | mutes en cours (gardés au redémarrage) |

> Ces fichiers contiennent des pseudos, des UUID et des messages de joueurs : ne les publie pas.

## 4. Commandes et permissions

Commande : `/argus` (alias `/ag`), en jeu ou dans la console.

| Commande | Effet |
|---|---|
| `/argus status` | état du serveur et d'Argus |
| `/argus alerts` | active ou coupe tes alertes |
| `/argus player <joueur>` (ou `vl`) | dossier du joueur et ses VL anti-cheat |
| `/argus mute <joueur> [durée ex. 10m] [raison]` | rend un joueur muet |
| `/argus unmute <joueur>` | lève le mute |
| `/argus chattest <message>` | montre le verdict du filtre sur un message, sans l'envoyer |
| `/argus mcp` | état du serveur MCP (le jeton n'est jamais affiché en jeu) |
| `/argus reload` | relit `config.yml` |

| Permission | Par défaut | Rôle |
|---|---|---|
| `argus.admin` | op | toutes les commandes |
| `argus.alerts` | op | reçoit les alertes anti-cheat et de modération |
| `argus.bypass` | personne | ignoré par l'anti-cheat et le filtre (à ne pas donner aux comptes de test) |

**Qui voit quoi.** Le joueur dont le message est bloqué est le seul à recevoir « Message bloqué » ou « Attention ». Les joueurs qui ont `argus.alerts` reçoivent l'alerte avec le texte. Les autres ne voient rien.

## 5. Réglages essentiels (`config.yml`)

Après chaque modification : `/argus reload`.

### Anti-cheat

```yaml
anticheat:
  enabled: true
  setback: true            # ramène le joueur à sa dernière position sûre
  checks:
    speed:
      alert-vl: 4          # VL à partir duquel le staff est prévenu
      kick-vl: 18          # VL d'expulsion (0 = jamais)
      max-bps: 10.5
```

Conseil : sur un nouveau serveur, mets d'abord `kick-vl: 0` partout, observe les alertes quelques jours, puis active le kick.

### Chat

```yaml
chat:
  filter-commands: [msg, tell, w, whisper, t, me, r, reply, say]
  filter-signs: true
  filter-books: true
  filter-anvils: true
  filter-names: true
  name-action: refuse      # refuse = pseudo refusé à la connexion ; alert = le joueur entre, le staff est prévenu
  name-allow: []           # pseudos acceptés quoi qu'il arrive (faux positifs)
  strikes:
    decay-minutes: 30
    ladder:                # numéro d'infraction -> sanction
      1: "warn"
      2: "warn"
      3: "mute:5m"
      4: "mute:30m"
      5: "kick"            # expulsion : le joueur peut se reconnecter tout de suite
      6: "mute:24h"
  ai:
    scope: all             # off | suspect (seulement les messages douteux) | all
    backend: ollama        # ollama | anthropic
    hold-ms: 3000          # attente maximale de l'IA avant de laisser passer le message
```

Le fonctionnement de l'IA et le choix du modèle sont détaillés dans [ia-locale.md](ia-locale.md).

### Mode hors ligne (`online-mode=false`)

```yaml
offline-mode:
  keep-online-uuid: true   # garde l'UUID du compte Mojang du pseudo (inventaire, whitelist, op)
  local-only: true         # refuse toute connexion qui ne vient pas de la machine elle-même
```

> **Attention.** Hors ligne, personne n'est authentifié : n'importe qui peut entrer sous n'importe quel pseudo, y compris celui d'un op. Ce mode ne sert qu'aux tests en local. Laisse `local-only: true`, ou repasse en `online-mode=true` avant d'ouvrir le serveur.

## 6. Mettre à jour

Arrête le serveur, remplace le jar dans `plugins/`, relance. Ta `config.yml` est conservée. Les nouvelles options n'y sont pas ajoutées automatiquement : compare-la avec [celle du dépôt](../plugin/src/main/resources/config.yml).
