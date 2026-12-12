# Banc d'essai de l'IA du chat

Ces scripts Python interrogent Ollama directement, sans serveur Minecraft. Ils servent à vérifier les consignes de l'IA après chaque modification. Ils n'ont besoin que de la bibliothèque standard de Python (3.10 ou plus), d'Ollama lancé sur `127.0.0.1:11434` et du modèle `gemma3:12b`.

Lance-les depuis ce dossier :

```bash
cd tools/chat
python bench.py            # tout le banc
python bench.py menace     # seulement les cas dont le texte contient « menace »
NEUTRE=1 python bench.py   # ajoute une conversation sans rapport aux messages courts : le score doit rester le même
python tone_test.py        # jugement du ton (amical / neutre / taquin / hostile) utilisé par le second regard
python name_test.py        # pseudos acceptables et pseudos à refuser
```

| Script | Ce qu'il fait |
|---|---|
| `bench.py` | lit la consigne `SYSTEM` directement dans `plugin/.../chat/AiClient.java`, puis rejoue le même enchaînement que le plugin (contexte, conversation, second regard) sur environ 155 cas attendus ; il affiche les ratés et le score |
| `tone_test.py` | mesure le petit prompt de ton |
| `name_test.py` | contient sa propre copie de `NAME_SYSTEM`, à garder identique à celle d'`AiClient.java` |

Référence avec `gemma3:12b` : **154/155** pour `bench.py`. Le raté connu : « j'en ai marre de tout » donne un signalement de détresse sans blocage.

Avant tout changement de consigne, lance `bench.py`. Essaie ensuite en vrai chat des formulations qui ne figurent **pas** dans la consigne : le modèle a tendance à n'apprendre que les exemples.

> Ces bancs contiennent volontairement des insultes, des menaces et des propos haineux : ce sont les cas que le filtre doit bloquer.
