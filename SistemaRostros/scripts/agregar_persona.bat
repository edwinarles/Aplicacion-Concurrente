@echo off
rem Uso: agregar_persona.bat NOMBRE --carpeta fotos\nombre    o    agregar_persona.bat NOMBRE --camara http://IP:8080/video [--rotar auto]
cd /d "%~dp0.."
java -cp java\build rostros.entrenamiento.AgregarPersona --nombre %1 %2 %3 %4 %5 %6 %7 %8 %9
