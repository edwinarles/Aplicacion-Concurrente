@echo off
rem Camaras IP simuladas (puertos 8101, 8102, ...). Sin argumentos: 3 camaras sinteticas.
rem Ejemplo con videos: video.bat --camara cam1=mjpeg:videos\v1.mjpeg --camara cam2=mjpeg:videos\v2.mjpeg --camara cam3=mjpeg:videos\v3.mjpeg
cd /d "%~dp0.."
java -cp java\build rostros.camara.ServidorVideo %*
