#!/bin/sh
# Compila el proyecto Java (compatible con Java 8+) en java/build
cd "$(dirname "$0")/.." || exit 1
rm -rf java/build && mkdir -p java/build
find java/src -name "*.java" > java/fuentes.txt
javac --release 8 -encoding UTF-8 -Xlint:-options -d java/build @java/fuentes.txt 2>/dev/null \
  || javac -source 8 -target 8 -encoding UTF-8 -d java/build @java/fuentes.txt || exit 1
rm -f java/fuentes.txt
cp java/src/rostros/vigilante/vigilante.html java/build/rostros/vigilante/
echo "Compilado en java/build"
