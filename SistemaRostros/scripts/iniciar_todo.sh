#!/bin/sh
# Demo completa en un solo equipo (Linux/macOS). Cada componente escribe su monitor en logs/<componente>.log
# (para verlos en vivo: tail -f logs/nodo1.log). Detener todo: kill $(cat logs/pids)
cd "$(dirname "$0")/.." || exit 1
mkdir -p logs; : > logs/pids
for i in 1 2 3; do sh scripts/nodo.sh $i raft > logs/nodo$i.log 2>&1 & echo $! >> logs/pids; done
for i in 4 5; do sh scripts/nodo_python.sh $i > logs/nodo$i.log 2>&1 & echo $! >> logs/pids; done
sleep 3
sh scripts/entrenamiento.sh paralelo > logs/entrenamiento.log 2>&1 & echo $! >> logs/pids
sh scripts/video.sh > logs/video.log 2>&1 & echo $! >> logs/pids
sleep 5
sh scripts/testeo.sh > logs/testeo.log 2>&1 & echo $! >> logs/pids
sh scripts/vigilante.sh > logs/vigilante.log 2>&1 & echo $! >> logs/pids
echo "Sistema iniciado. Vigilante: http://localhost:8080  Testeo: http://localhost:8090"
echo "Monitores: tail -f logs/nodo1.log   Detener: kill \$(cat logs/pids)"
