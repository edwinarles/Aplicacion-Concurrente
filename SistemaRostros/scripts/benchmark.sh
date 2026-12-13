#!/bin/sh
cd "$(dirname "$0")/.." || exit 1
exec java -Xmx6g -cp java/build rostros.benchmark.Benchmark "$@"
