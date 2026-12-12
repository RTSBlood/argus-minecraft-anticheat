#!/usr/bin/env bash
# Compile Argus avec javac contre les jars d'un serveur Folia 26.3 (aucun Maven/Gradle requis).
#
# Usage :
#   ./build.sh                          serveur attendu dans ../server
#   SERVER=/chemin/vers/serveur ./build.sh
#
# Le serveur doit avoir été lancé au moins une fois (Folia extrait alors versions/ et libraries/).
# Produit build/Argus-<version>.jar, et le copie dans <serveur>/plugins/Argus.jar si ce dossier existe.
set -euo pipefail
cd "$(dirname "$0")"
SERVER="${SERVER:-../server}"
API="$SERVER/versions/26.3/folia-26.3.jar"
[ -f "$API" ] || { echo "Serveur introuvable : lance d'abord le serveur Folia une fois ($API manquant)"; exit 1; }

# Séparateur de classpath : ';' sous Windows (Git Bash), ':' ailleurs
case "$(uname -s)" in MINGW*|MSYS*|CYGWIN*) SEP=';' ;; *) SEP=':' ;; esac

# classpath : API Folia + toutes les bibliothèques du serveur
CP="$API"
while IFS= read -r -d '' j; do CP="$CP$SEP$j"; done < <(find "$SERVER/libraries" -name '*.jar' -print0)

rm -rf build/classes && mkdir -p build/classes
find src/main/java -name '*.java' > build/sources.txt
javac --release 25 -encoding UTF-8 -Xlint:none -cp "$CP" -d build/classes @build/sources.txt
cp -r src/main/resources/* build/classes/

VERSION=$(grep -m1 '^version:' src/main/resources/plugin.yml | awk '{print $2}')
JAR="build/Argus-$VERSION.jar"
jar --create --file "$JAR" -C build/classes .
echo "OK -> $JAR"
if [ -d "$SERVER/plugins" ]; then
  cp "$JAR" "$SERVER/plugins/Argus.jar"
  echo "Copié dans $SERVER/plugins/Argus.jar"
fi
