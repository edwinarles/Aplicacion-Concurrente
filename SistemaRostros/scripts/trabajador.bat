@echo off
rem Uso: trabajador.bat IP_COORDINADOR:5000 [nombre]
cd /d "%~dp0.."
set SRV=%1
if "%SRV%"=="" set SRV=127.0.0.1:5000
set NOM=%2
if "%NOM%"=="" set NOM=%COMPUTERNAME%
java -Xmx2g -cp java\build rostros.entrenamiento.TrabajadorEntrenamiento --servidor %SRV% --nombre %NOM%
