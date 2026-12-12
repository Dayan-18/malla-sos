@echo off
rem MALLA-SOS Central: arranca el servidor SIN ventana. Lo llama Abrir-Central-MALLA-SOS.vbs.
rem Todo lo que el servidor escribe queda en datos\servidor.log
cd /d "%~dp0"
if not exist datos mkdir datos
set "LOG=%~dp0datos\servidor.log"

rem Si ya hay un servidor escuchando en el puerto 8080, no iniciar otro.
netstat -ano | findstr /R /C:":8080 .*LISTENING" >nul
if not errorlevel 1 exit /b 0

echo ===== %date% %time% inicio ===== > "%LOG%"
node --version >> "%LOG%" 2>&1
if errorlevel 1 (
  echo No se encontro Node.js. Instala Node.js 20 o superior. >> "%LOG%"
  exit /b 1
)
node --input-type=module -e "await Promise.all(['aedes','mqtt','serialport','ws'].map(n => import(n)))" >nul 2>&1
if errorlevel 1 (
  echo Instalando dependencias ^(necesita internet^)... >> "%LOG%"
  call npm install --no-audit --no-fund >> "%LOG%" 2>&1
)
node server.js >> "%LOG%" 2>&1
echo ===== el servidor se detuvo ===== >> "%LOG%"
