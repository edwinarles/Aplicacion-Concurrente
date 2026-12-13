@echo off
rem Uso: entrenamiento.bat [secuencial^|paralelo^|distribuido] [opciones]   p.ej. entrenamiento.bat distribuido --trabajadores 2
cd /d "%~dp0.."
set MODO=%1
if "%MODO%"=="" set MODO=paralelo
java -Xmx3g -cp java\build rostros.entrenamiento.ServidorEntrenamiento --modo %MODO% %2 %3 %4 %5 %6 %7
