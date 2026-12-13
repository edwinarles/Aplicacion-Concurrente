@echo off
rem Uso: nodo_python.bat ID [archivo-cluster]   (nodo Raft en Python, LP2)
cd /d "%~dp0.."
set CL=%2
if "%CL%"=="" set CL=config\cluster_raft.txt
python python\nodo_raft.py --id %1 --cluster %CL%
