@echo off
rem Uso: iniciar_cluster.bat paxos^|pbft^|narwhal   (todos los nodos Java, cada uno en su ventana)
cd /d "%~dp0"
if "%1"=="" (echo Uso: iniciar_cluster.bat paxos^|pbft^|narwhal & exit /b 1)
if "%1"=="paxos" (for %%i in (1 2 3) do start "Nodo %%i (%1)" cmd /k nodo.bat %%i %1) else (for %%i in (1 2 3 4) do start "Nodo %%i (%1)" cmd /k nodo.bat %%i %1)
