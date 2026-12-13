@echo off
rem Servidor de testeo. Sin argumentos usa las 3 camaras simuladas de este equipo y el cluster Raft.
rem Ejemplo: testeo.bat --nombre testeo1 --entrenamiento 192.168.1.10:5000 --camara cam1=http://192.168.1.21:8080/video ...
cd /d "%~dp0.."
java -Xmx2g -cp java\build rostros.testeo.ServidorTesteo %*
