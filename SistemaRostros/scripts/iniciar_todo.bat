@echo off
rem Demo completa en un solo equipo: cluster Raft (Java+Python), entrenamiento, camaras, testeo y vigilante
cd /d "%~dp0"
call iniciar_cluster_raft.bat
timeout /t 3 >nul
start "Servidor de entrenamiento" cmd /k entrenamiento.bat paralelo
start "Servidor de video (camaras IP)" cmd /k video.bat
timeout /t 5 >nul
start "Servidor de testeo" cmd /k testeo.bat
start "Cliente vigilante" cmd /k vigilante.bat
timeout /t 3 >nul
start http://localhost:8080
start http://localhost:8090
