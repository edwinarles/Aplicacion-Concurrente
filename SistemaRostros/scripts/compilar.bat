@echo off
setlocal enabledelayedexpansion
rem Compila el proyecto Java (compatible con Java 8+) en java\build
cd /d "%~dp0.."
if exist java\build rmdir /s /q java\build
mkdir java\build
if exist java\fuentes.txt del java\fuentes.txt
for /r java\src %%f in (*.java) do (
  set "p=%%f"
  echo "!p:\=/!">> java\fuentes.txt
)
javac --release 8 -encoding UTF-8 -Xlint:-options -d java\build @java\fuentes.txt
if errorlevel 1 exit /b 1
del java\fuentes.txt
copy /y java\src\rostros\vigilante\vigilante.html java\build\rostros\vigilante\ >nul
echo Compilado en java\build
