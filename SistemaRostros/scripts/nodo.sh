#!/bin/sh
# Uso: nodo.sh ID [raft|paxos|pbft|narwhal] [archivo-cluster] [opciones extra, p.ej. --bizantino]
cd "$(dirname "$0")/.." || exit 1
ID=$1
ALG=${2:-raft}
if [ "$ALG" = "narwhal" ]; then DEF=config/cluster_pbft.txt; else DEF=config/cluster_$ALG.txt; fi
CL=${3:-$DEF}
[ $# -ge 3 ] && shift 3 || shift $#
exec java -cp java/build rostros.consenso.Nodo --id "$ID" --algoritmo "$ALG" --cluster "$CL" "$@"
