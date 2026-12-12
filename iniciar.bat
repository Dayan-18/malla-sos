@echo off
REM MALLA-SOS - Central: abre el dashboard con el ESP32 conectado por cable USB.
cd /d "%~dp0"
node --version >nul 2>&1
if errorlevel 1 (
  echo No se encontro Node.js. Instala Node.js 20 o superior.
  pause
  exit /b 1
)
call npm --version >nul 2>&1
if errorlevel 1 (
  echo No se encontro npm. Reinstala Node.js con npm incluido.
  pause
  exit /b 1
)
node --input-type=module -e "await Promise.all(['aedes','mqtt','serialport','ws'].map(n => import(n)))" >nul 2>&1
if errorlevel 1 (
  echo Faltan dependencias o estan incompletas. Instalando; se necesita internet...
  call npm install --no-audit --no-fund
  if errorlevel 1 (
    echo No se pudieron instalar las dependencias. Revisa la conexion y el error anterior.
    pause
    exit /b 1
  )
)
node --input-type=module -e "await Promise.all(['aedes','mqtt','serialport','ws'].map(n => import(n)))"
if errorlevel 1 (
  echo No se pudieron cargar las dependencias. Revisa el error anterior.
  pause
  exit /b 1
)
start "" cmd /c "timeout /t 3 >nul & start http://localhost:8080"
call npm start
if errorlevel 1 echo El servidor se detuvo con un error. Revisa el mensaje anterior.
pause
