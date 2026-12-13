@echo off
rem Comparacion de algoritmos de consenso -> resultados\benchmark.html
cd /d "%~dp0.."
java -Xmx6g -cp java\build rostros.benchmark.Benchmark %*
