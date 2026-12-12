# Mod de test CheatTest

**CheatTest** est un mod client Fabric qui simule des tricheries pour vérifier que l'anti-cheat Argus les détecte. C'est un **outil de test** : il ne sert pas à jouer.

> **Il ne fonctionne que sur un serveur dont l'adresse est `localhost`, `127.0.0.1` ou `::1`.** Sur tout autre serveur, il ne fait strictement rien : menu fermé, modules coupés. Il sert à tester **ton propre** serveur, lancé sur ta machine.

## Prérequis

| | Version |
|---|---|
| Minecraft Java Edition | 26.3 |
| Fabric Loader | 0.20.1 ou plus |
| Fabric API | 0.169.0+26.3 |
| Java | 25 |

## Installation

Utilise un **profil séparé** pour ne pas toucher à tes mods habituels.

1. Installe Fabric Loader pour Minecraft 26.3 avec l'[installateur Fabric](https://fabricmc.net/use/installer/).
2. Dans le lanceur Minecraft, modifie le profil Fabric 26.3 : mets « Répertoire de jeu » sur un **dossier vide** dédié aux tests.
3. Copie dans `<ce dossier>/mods/` :
   - `argus-cheattest-x.y.z.jar` (depuis les [Releases](../../../releases)) ;
   - Fabric API 0.169.0+26.3 (depuis [Modrinth](https://modrinth.com/mod/fabric-api) ou [CurseForge](https://www.curseforge.com/minecraft/mc-mods/fabric-api)).
4. Lance le jeu et rejoins `localhost`.

**Mise à jour.** Ferme le jeu, **supprime** l'ancien `argus-cheattest-*.jar`, copie le nouveau et relance. Avec deux versions du même mod, le jeu ne démarre pas.

> Le compte qui teste ne doit **pas** avoir la permission `argus.bypass`, sinon Argus l'ignore. Être op ne pose pas de problème.

## Menu

Ouvre-le avec **Inser** ou **Maj droite**, ou avec la commande `/cheattest`.

- bouton de gauche : marche / arrêt du module ;
- bouton de droite : variante du module, quand il y en a plusieurs ;
- survol : description du module et contrôle d'Argus visé.

Raccourcis facultatifs : **G** module suivant, **H** activer, **J** tout couper.

**Coupe tout entre deux tests**, sinon les niveaux de violation se mélangent.

## Modules

Modules visés par un contrôle d'Argus :

| Module | Variantes |
|---|---|
| speed | ×3 / juste au-dessus du seuil / sous le seuil |
| fly | statique / chute lente / sauts en l'air |
| nofall | tous les paquets annoncent « au sol » |
| timer | ×2 / ×1,5 / ×1,2 / ×1,1 |
| jesus | marche sur l'eau |
| reach | jusqu'à 5,5 blocs / 4,2 blocs / dans la marge |
| killaura | 4 cibles par tick / 1 cible / rotation silencieuse / rotation silencieuse en changeant de cible |
| autoclick | 40 / 30 / 20 clics par seconde |
| nuker | autour / devant seulement / rotation silencieuse |
| scaffold | sans regarder / rotation silencieuse |
| blink | retient les paquets de mouvement puis les envoie d'un coup (toutes les 2 s / 4 s) |

Modules **sans** contrôle Argus pour l'instant (pour mesurer ce qui passe) : xray (purement visuel), spider, step, antikb, noslow.

« Rotation silencieuse » : le mod tourne le regard vers la cible pendant un tick, sans que ta caméra bouge. Ta marche part aussi dans cette direction pendant ce tick : une légère déviation est normale.

## Résultats observés avec Argus 1.0.0

| Module | Détection |
|---|---|
| fly (statique) | alertes « montée » puis « immobile en l'air depuis 3,0 s » |
| autoclick 40 | alertes « 41 CPS (max 24) » |
| nuker (autour) | expulsion fastbreak en moins d'une seconde |
| speed ×3 | alertes « 15,3 b/s (max 10,5) » |

Pas encore rejoués avec cette version : timer, blink, reach, killaura, jesus, scaffold, nofall.

## Pilotage par fichier (tests automatiques)

Ce mode permet de rejouer des tests sans personne au clavier. Il n'est actif que si le dossier `<dossier du jeu>/pilot/` existe.

- Écris les commandes dans `pilot/cmd.txt`, une par ligne. Le mod les exécute, puis écrit ce qu'il a fait dans `log.txt` et son état (position, écran, modules actifs) dans `status.txt`.
- Commandes :

| Commande | Effet |
|---|---|
| `wait N` | attend N ticks |
| `menu` / `close` | ouvre / ferme le menu |
| `press MODULE` / `mode MODULE` / `alloff` | cliquent les boutons du menu ouvert |
| `key forward\|back\|left\|right\|jump\|sneak\|sprint N` | maintient une touche N ticks |
| `look YAW PITCH` | oriente le regard |
| `slot N` | choisit un emplacement de la barre d'outils |
| `chat TEXTE` | envoie un message |
| `shot NOM` | capture d'écran |
| `connect` | se connecte à 127.0.0.1:25565 |
| `quit` | quitte le jeu |

Ferme le menu (`close`) avant de bouger ou de cliquer : autoclick ne fait rien tant qu'un écran est ouvert.

Exemple :

```
menu
wait 6
press fly
close
key jump 25
wait 100
menu
wait 6
alloff
close
```
