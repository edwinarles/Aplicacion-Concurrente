@echo off
rem Consola para ingresar registros uno por uno. Uso: consola.bat [algoritmo] (por defecto raft)
cd /d "%~dp0.."
set ALG=%1
if "%ALG%"=="" set ALG=raft
set CL=config\cluster_%ALG%.txt
if "%ALG%"=="narwhal" set CL=config\cluster_pbft.txt
java -cp java\build rostros.consenso.Consola --cluster %CL% --algoritmo %ALG%
