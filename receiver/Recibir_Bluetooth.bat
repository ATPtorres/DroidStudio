@echo off
setlocal
cd /d "%~dp0"
echo MicroPC Studio Receiver - Bluetooth Classic RFCOMM (EXPERIMENTAL)
echo.
echo 1) Empareja telefono y PC desde Windows (Configuracion - Bluetooth).
echo 2) En el telefono: CONECTAR POR BLUETOOTH y elige tu PC.
echo 3) Pulsa ACTIVAR MICROFONO o conecta desde aqui con el PIN que muestra la app.
echo.
set /p PIN="PIN que muestra la app: "
if "%PIN%"=="" (
  echo No se indico el PIN.
  pause
  exit /b 2
)
set /p MAC="MAC del telefono (AA:BB:CC:DD:EE:FF): "
if "%MAC%"=="" (
  echo No se indico la MAC.
  pause
  exit /b 2
)
set /p CH="Canal RFCOMM (1 por defecto): "
if "%CH%"=="" set CH=1
set /p DUR="Duracion en segundos (0 = sin limite): "
if "%DUR%"=="" set DUR=0
echo.
py -3 MicroPC_Receiver.py --pin %PIN% --transport bt --bt %MAC% --bt-channel %CH% --duration %DUR% --out-file "%~dp0grabacion_bt.wav"
set RC=%ERRORLEVEL%
echo.
echo Codigo de salida: %RC%
pause
