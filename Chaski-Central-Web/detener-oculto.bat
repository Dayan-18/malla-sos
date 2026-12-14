@echo off
rem Detiene SOLO el proceso que escucha en el puerto 8080 (el servidor de la central).
for /f "tokens=5" %%p in ('netstat -ano ^| findstr /R /C:":8080 .*LISTENING"') do taskkill /PID %%p /F >nul 2>&1
