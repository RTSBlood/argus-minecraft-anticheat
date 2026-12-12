# Argus — anti-cheat et modération pour serveur Minecraft (Folia)

**Argus** est un plugin pour serveur **Minecraft Java Edition** sous **Folia 26.3**. Il regroupe :

- **Anti-cheat** : speed, fly, nofall, jesus, timer, reach, killaura, autoclick, fastbreak/nuker, scaffold. Chaque contrôle a des niveaux de violation (VL) qui baissent avec le temps. Selon les seuils, il prévient le staff, ramène le joueur à sa dernière position sûre (setback), puis l'expulse ou le bannit.
- **Modération du chat en deux étapes** :
  1. **Filtre de règles** (instantané) : mots interdits même déguisés, liens, téléphones, flood, répétitions, majuscules… Un message qu'il bloque s'arrête là.
  2. **IA locale** : un message qui passe le filtre est ensuite jugé par une IA qui tourne **sur ta machine** via [Ollama](https://ollama.com). Elle repère ce que les règles ne voient pas : insultes sans gros mots, menaces, harcèlement, arnaques…

  Cette modération s'applique au chat public, aux chuchotements (`/msg`, `/tell`, `/w`, `/r`…), à `/me` et `/say`, aux panneaux, aux livres, aux noms donnés à l'enclume et aux pseudos. Les sanctions montent par paliers : avertissement, mute, kick.
- **Journal des événements** : connexions, commandes (mots de passe masqués), morts, PvP, blocs sensibles, coffres, téléportations…
- **Serveur MCP** (Model Context Protocol) : un assistant IA (Claude Code, Claude Desktop…) peut consulter l'état du serveur, les joueurs, les alertes et la file de relecture du chat, et modérer si on le lui permet.

Le dépôt contient aussi **CheatTest**, un mod client Fabric qui **simule des tricheries pour tester l'anti-cheat**. Il ne fonctionne que sur un serveur en `localhost` (voir plus bas).

> Les textes du plugin (messages en jeu, consignes de l'IA) sont en **français**. L'IA comprend aussi l'anglais.

## Téléchargement

Les jars compilés sont dans les [Releases](../../releases) :

| Fichier | Où l'installer |
|---|---|
| `Argus-x.y.z.jar` | dossier `plugins/` du serveur Folia |
| `argus-cheattest-x.y.z.jar` | dossier `mods/` d'un client Fabric **de test** (facultatif) |

## Documentation

| Guide | Contenu |
|---|---|
| [Installer le plugin](docs/installation-plugin.md) | serveur Folia, installation, commandes, permissions, réglages essentiels |
| [IA locale du chat](docs/ia-locale.md) | Ollama, modèle utilisé (`gemma3:12b`), matériel, temps de réponse, alternatives |
| [Serveur MCP](docs/mcp.md) | brancher Claude Code ou un autre client MCP, outils disponibles, sécurité |
| [Mod de test CheatTest](docs/mod-cheattest.md) | installation, menu, modules, pilotage par fichier |
| [Compiler depuis les sources](docs/compiler.md) | plugin (javac) et mod (Gradle) |
| [Outils de banc d'essai](tools/chat/README.md) | tester les consignes de l'IA hors du jeu |

## Configuration testée

Tout a été développé et testé sur une seule machine. Les autres configurations n'ont **pas** été essayées.

| Élément | Version / matériel |
|---|---|
| Serveur | Folia **26.3**, build 30 (`folia-26.3-30.jar`) |
| Java | OpenJDK **25** (25.0.5) |
| IA du chat | Ollama 0.40, modèle **`gemma3:12b`** (8,1 Go en mémoire vidéo, 100 % GPU) |
| Client de test | Minecraft 26.3, Fabric Loader 0.20.1, Fabric API 0.169.0+26.3 |
| Processeur | AMD Ryzen 9 9950X (16 cœurs) |
| Mémoire | 32 Go |
| Carte graphique | NVIDIA GeForce RTX 5070 Ti, 16 Go |
| Système | Windows 11 |

Mémoire du serveur : `-Xms1G -Xmx3G` suffit pour quelques joueurs.

## Démarrage rapide

1. Installe Java 25 et lance une fois un serveur [Folia 26.3](https://papermc.io/downloads/folia).
2. Copie `Argus-x.y.z.jar` dans `plugins/` et redémarre le serveur.
3. Pour le filtre IA : installe [Ollama](https://ollama.com), puis lance `ollama pull gemma3:12b`. Sans Ollama, les règles fonctionnent seules : quand l'IA ne répond pas, le message **passe**.
4. Règle `plugins/Argus/config.yml`, puis tape `/argus reload`.

Détails dans [docs/installation-plugin.md](docs/installation-plugin.md).

## Limites connues

- L'anti-cheat a été réglé avec le mod CheatTest et quelques joueurs, pas sur un grand serveur. Commence avec des alertes seules, puis active le kick une fois les seuils validés sur ton serveur.
- Pas de contrôle phase/noclip ni de détection de x-ray. Argus voit le comportement, pas le client.
- Folia n'a pas de TPS global : Argus mesure celui de la région globale.
- Compatibilité Paper/Spigot : **non testée**.
- Une IA locale de taille moyenne se trompe parfois : garde un œil sur la file de relecture (`chat-review.jsonl`, ou les outils MCP `chat_review_list` / `chat_review_decide`).

## Développement

Le code du plugin, du mod de test et de cette documentation a été écrit avec l'assistant **Claude** (Anthropic), dans **Claude Code**, avec le modèle **Fable 5.2** en préréglage d'effort **élevé**.

À ne pas confondre avec l'IA qui modère le chat en jeu : celle-ci est `gemma3:12b`, qui tourne en local via Ollama (voir [docs/ia-locale.md](docs/ia-locale.md)).

## Licence

[MIT](LICENSE).
