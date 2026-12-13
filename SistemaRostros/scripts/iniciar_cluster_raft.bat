@echo off
rem Cluster Raft del registro: nodos 1-3 en Java (LP1) y 4-5 en Python (LP2), cada uno en su ventana
cd /d "%~dp0"
for %%i in (1 2 3) do start "Nodo %%i (Java)" cmd /k nodo.bat %%i raft
for %%i in (4 5) do start "Nodo %%i (Python)" cmd /k nodo_python.bat %%i
