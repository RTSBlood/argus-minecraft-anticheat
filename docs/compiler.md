# Compiler depuis les sources

## Plugin Argus (`plugin/`)

Le plugin se compile avec `javac`, directement contre les jars d'un serveur Folia : il ne faut ni Maven ni Gradle.

Prérequis : un JDK 25 et un serveur Folia 26.3 lancé au moins une fois (Folia extrait alors `versions/` et `libraries/`).

```bash
cd plugin
SERVER=/chemin/vers/ton/serveur ./build.sh
```

- Sous Windows, lance-le depuis **Git Bash**.
- Sans `SERVER`, le script cherche le serveur dans `../server`.
- Résultat : `plugin/build/Argus-<version>.jar`. Le script le copie aussi dans `<serveur>/plugins/Argus.jar` si ce dossier existe.
- La version vient de `plugin/src/main/resources/plugin.yml`.

## Mod CheatTest (`cheattest-mod/`)

C'est un projet Fabric Loom classique.

```bash
cd cheattest-mod
./gradlew build          # gradlew.bat build sous Windows
```

Résultat : `cheattest-mod/build/libs/argus-cheattest-<version>.jar`. La version vient de `gradle.properties`.

Le premier build télécharge Gradle, Minecraft et les mappings, ce qui prend quelques minutes. Le workflow GitHub Actions (`.github/workflows/build.yml`) compile le mod à chaque push.
