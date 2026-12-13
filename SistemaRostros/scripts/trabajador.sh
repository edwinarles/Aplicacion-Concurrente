#!/bin/sh
# Uso: trabajador.sh IP_COORDINADOR:5000 [nombre]
cd "$(dirname "$0")/.." || exit 1
exec java -Xmx2g -cp java/build rostros.entrenamiento.TrabajadorEntrenamiento --servidor "${1:-127.0.0.1:5000}" --nombre "${2:-$(hostname)}"
