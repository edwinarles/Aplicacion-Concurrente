#!/bin/sh
cd "$(dirname "$0")/.." || exit 1
exec java -Xmx2g -cp java/build rostros.testeo.ServidorTesteo "$@"
