#!/bin/sh
# Uso: agregar_persona.sh NOMBRE --carpeta fotos/nombre   |   agregar_persona.sh NOMBRE --camara http://IP:8080/video
cd "$(dirname "$0")/.." || exit 1
N=$1; shift
exec java -cp java/build rostros.entrenamiento.AgregarPersona --nombre "$N" "$@"
