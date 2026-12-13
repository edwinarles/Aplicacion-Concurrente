@echo off
rem Cliente vigilante web: abrir http://localhost:8080 (o http://IP:8080 desde el celular)
cd /d "%~dp0.."
java -cp java\build rostros.vigilante.ServidorVigilante %*
