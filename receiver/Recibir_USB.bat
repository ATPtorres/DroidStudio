@echo off
setlocal
cd /d "%~dp0"
echo MicroPC Studio Receiver - USB (adb reverse + TCP 127.0.0.1:47110)
echo.
echo 1) Conecta el cable USB, activa Depuracion USB y autoriza este PC.
echo 2) En el telefono pulsa CONECTAR POR USB y mira el PIN de 6 digitos.
echo.
set /p PIN="PIN que muestra la app: "
if "%PIN%"=="" (
  echo No se indico el PIN.
  pause
  exit /b 2
)
set /p DUR="Duracion en segundos (0 = sin limite): "
if "%DUR%"=="" set DUR=0
echo.
py -3 MicroPC_Receiver.py --pin %PIN% --transport usb --duration %DUR% --out-file "%~dp0grabacion.wav"
set RC=%ERRORLEVEL%
echo.
echo Codigo de salida: %RC%
pause
