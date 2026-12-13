#!/bin/sh
# Consola para ingresar registros uno por uno. Uso: consola.sh [raft|paxos|pbft|narwhal]
cd "$(dirname "$0")/.." || exit 1
ALG=${1:-raft}
if [ "$ALG" = "narwhal" ]; then CL=config/cluster_pbft.txt; else CL=config/cluster_$ALG.txt; fi
exec java -cp java/build rostros.consenso.Consola --cluster "$CL" --algoritmo "$ALG"
