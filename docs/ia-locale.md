# IA locale du filtre de chat

Argus fait juger les messages par un modèle de langage qui tourne **sur la machine du serveur**, via [Ollama](https://ollama.com). Les messages des joueurs ne quittent pas la machine.

## Modèle utilisé

| | |
|---|---|
| Logiciel | **Ollama** 0.40 |
| Modèle | **`gemma3:12b`** (Google Gemma 3, 12 milliards de paramètres, quantifié par Ollama) |
| Taille | 8,2 Go sur disque ; 8,1 Go en mémoire vidéo, contexte 4096 |
| Carte graphique de test | NVIDIA RTX 5070 Ti 16 Go (le modèle tient entièrement dans le GPU) |
| Temps de réponse mesuré | ~0,85 s par message ; ~0,2 s pour le jugement de ton (second regard) |

Toutes les consignes données à l'IA ont été écrites et réglées pour ce modèle. Il juge correctement 154 phrases sur 155 du [banc d'essai](../tools/chat/README.md).

## Installation

1. Installe Ollama depuis [ollama.com/download](https://ollama.com/download) (Windows, macOS, Linux).
2. Télécharge le modèle :
   ```bash
   ollama pull gemma3:12b
   ```
3. Vérifie qu'Ollama répond : `ollama list` doit afficher `gemma3:12b`.
4. Dans `plugins/Argus/config.yml` :
   ```yaml
   chat:
     ai:
       scope: all
       backend: ollama
       ollama:
         url: http://127.0.0.1:11434
         model: "gemma3:12b"
   ```
5. `/argus reload`, puis essaie `/argus chattest t'es vraiment nul, personne t'aime`.

Ollama charge le modèle au premier message et le libère après quelques minutes sans activité. Le premier message après une pause attend donc le chargement (quelques secondes), puis tout redevient rapide.

## Matériel conseillé

- **Carte graphique avec 12 Go de mémoire vidéo ou plus** pour `gemma3:12b` (environ 8 Go pour le modèle, plus une marge). Si le serveur, le jeu et le modèle partagent la même carte de 16 Go, celle-ci est presque pleine.
- Sans carte graphique suffisante, Ollama tourne sur le processeur : les réponses prennent alors plusieurs secondes et dépassent `hold-ms`. Les messages passent d'abord, et ceux que l'IA refuse ensuite sont retirés après coup.
- Autres modèles (`gemma3:4b`, `qwen3`, `llama3`…) : **non testés**. Ils se règlent avec `chat.ai.ollama.model`, mais les consignes ont été affinées pour `gemma3:12b`. Lance le banc d'essai avant d'en changer.

## Ce que fait l'IA

Chaque message passe **d'abord par le filtre de règles, puis, seulement s'il n'a pas été bloqué, par l'IA** :

```
message ──► 1. filtre de règles ──bloqué──► refusé (l'IA n'est pas appelée)
                     │
                  pas bloqué
                     ▼
            2. verdict de relecture déjà rendu ? ──oui──► ce verdict s'applique
                     │
                    non
                     ▼
            3. IA locale ──signalé──► refusé + sanction
                     │
                 acceptable
                     ▼
                  message publié
```

1. **Filtre de règles** (instantané) : mots interdits même déguisés (leetspeak, lettres répétées, espaces), liens, téléphones, e-mails, flood, répétitions, majuscules, charabia. S'il bloque, le message est refusé tout de suite, sans appel à l'IA.
2. **Verdicts de relecture** : si un modérateur a déjà tranché ce message (`chat-reviewed.yml`), son verdict s'applique.
3. **IA** (seulement pour les messages que le filtre a laissés passer ; avec `scope: suspect`, seulement pour ceux qu'il juge douteux) : elle répond par un verdict JSON (signalé ou non, catégorie, gravité de 1 à 3, raison en français). Les catégories couvrent les insultes, la haine, le harcèlement, les menaces, le contenu sexuel, l'approche de mineurs, les arnaques, les fuites d'informations personnelles et la détresse (une alerte est envoyée au staff).
4. **Contexte** : l'IA voit aussi les 3 derniers messages du joueur (10 min au plus), mais seulement ceux qui ont été bloqués ou qui s'adressent à quelqu'un. Elle repère ainsi l'acharnement.
5. **Conversation** : pour une réponse courte (5 mots au plus, comme « bien fait » ou « toi aussi »), l'IA voit les derniers messages des autres joueurs (moins de 45 s), pour comprendre à quoi le joueur répond.
6. **Second regard** : un blocage dû au contexte est rejugé sur le message seul. S'il est acceptable seul et que son ton est amical ou neutre, il passe.

**Ligne suivie.** Les jurons non dirigés et le chambrage sur le niveau de jeu passent. Le mépris de la personne, l'exclusion, la haine, les menaces, l'incitation (« va jouer sur l'autoroute ») et l'approche d'un mineur sont bloqués.

**Panne.** Si l'IA est trop lente ou ne répond pas, le message **passe**. Une panne d'Ollama ne bloque jamais le chat.

**Pseudos.** À la connexion, les règles puis l'IA (consigne `NAME_SYSTEM`) jugent le pseudo. Un refus certain empêche l'entrée. En cas de doute, le joueur entre et le staff est prévenu.

## Alternative : API Claude (Anthropic)

```yaml
chat:
  ai:
    backend: anthropic
    anthropic:
      api-key: ""          # ou variable d'environnement ANTHROPIC_API_KEY
      model: claude-haiku-5-5
```

Avec ce choix, les messages du chat **quittent ta machine** et sont envoyés à Anthropic, et l'usage est facturé. Ce backend juge les messages, mais pas le ton (second regard) ni les pseudos, qui restent réservés à Ollama.

## Relire les erreurs de l'IA

Un modèle de 12 milliards de paramètres se trompe parfois. Argus garde ce qu'il a bloqué, ou laissé passer avec un doute, dans `chat-review.jsonl`. Pour rendre un verdict, utilise les outils MCP `chat_review_list` et `chat_review_decide` (voir [mcp.md](mcp.md)) :

- `allow` : le message est autorisé ;
- `block` : il est toujours bloqué ;
- `context` : le verdict dépend de ce qui précède, et l'IA rejuge à chaque fois.

Les verdicts rendus sont enregistrés dans `chat-reviewed.yml` et priment ensuite sur l'IA.
