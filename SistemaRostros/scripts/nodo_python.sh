#!/bin/sh
# Uso: nodo_python.sh ID [archivo-cluster]   (nodo Raft en Python, LP2)
cd "$(dirname "$0")/.." || exit 1
exec python3 python/nodo_raft.py --id "$1" --cluster "${2:-config/cluster_raft.txt}"
