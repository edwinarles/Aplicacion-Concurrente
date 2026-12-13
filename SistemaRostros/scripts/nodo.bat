@echo off
rem Uso: nodo.bat ID [algoritmo raft^|paxos^|pbft^|narwhal] [archivo-cluster] [opciones extra, p.ej. --bizantino]
cd /d "%~dp0.."
set ALG=%2
if "%ALG%"=="" set ALG=raft
set CL=%3
if "%CL%"=="" set CL=config\cluster_%ALG%.txt
if "%ALG%"=="narwhal" if "%3"=="" set CL=config\cluster_pbft.txt
java -cp java\build rostros.consenso.Nodo --id %1 --algoritmo %ALG% --cluster %CL% %4 %5
