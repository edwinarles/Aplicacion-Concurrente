#!/bin/sh
# Uso: entrenamiento.sh [secuencial|paralelo|distribuido] [opciones]
cd "$(dirname "$0")/.." || exit 1
MODO=${1:-paralelo}; [ $# -ge 1 ] && shift
exec java -Xmx3g -cp java/build rostros.entrenamiento.ServidorEntrenamiento --modo "$MODO" "$@"
