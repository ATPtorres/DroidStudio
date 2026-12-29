# MicroPC Studio Receiver (PC / Windows 11)

Receptor de referencia en **Python 3.9+**, sin dependencias obligatorias fuera de la biblioteca
estándar. Implementa el protocolo v1 completo descrito en `../MICROPC_PROTOCOL.md`:

- USB por ADB: ejecuta `adb reverse tcp:47110 tcp:47110` y conecta a `127.0.0.1:47110`.
- Bluetooth Classic RFCOMM/SPP (**experimental**, ver más abajo).
- Autenticación con PIN de 6 dígitos (PBKDF2-HMAC-SHA256 + HMAC challenge-response).
- Guarda el audio en WAV (48 kHz, mono, PCM 16 bits) y, opcionalmente, lo reproduce en tiempo real.
- Reconexión automática cada 1 s si el teléfono corta (hasta `--duration` o Ctrl+C).

## Requisitos en Windows 11

1. **Python 3.9 o superior** (probado con Python 3.12 en Linux; en Windows usa `py` o `python`).
   Marca "Add python.exe to PATH" al instalarlo.
2. **Android Platform Tools (adb)** en el `PATH`: descarga
   <https://developer.android.com/tools/releases/platform-tools>, descomprime y añade la carpeta al PATH.
   Comprueba con `adb version`.
3. Para usar el audio como micrófono en otras aplicaciones: **VB-Audio Virtual Cable**
   (<https://vb-audio.com/Cable/>) y `sounddevice` (`py -m pip install sounddevice`).
4. Opcional: `py -m pip install numpy` no es necesario; el receptor usa solo `array`/`struct`.

## Uso rápido (USB)

1. En el teléfono: instala `MicroPC_Studio.apk`, concede micrófono y notificaciones.
2. En el PC: conecta el cable USB de datos, activa la **Depuración USB** y autoriza el PC
   (ver README principal, sección USB).
3. Comprueba `adb devices` → tu teléfono debe aparecer como `device`.
4. En el teléfono: pulsa **CONECTAR POR USB**. Aparece un **PIN de 6 dígitos**.
5. En el PC, dentro de esta carpeta:

   ```bat
   py MicroPC_Receiver.py --pin 482913 --out-file mic.wav
   ```

   o doble clic en `Recibir_USB.bat` (pide el PIN).
6. El receptor hace `adb reverse`, conecta, autentica, pide `START` y empieza a recibir.
   En el teléfono pulsa **ACTIVAR MICRÓFONO** si no lo pulsaste antes.
7. Para terminar: `Ctrl+C` en el receptor (envía `BYE`) y **DETENER** en el teléfono.

El WAV se guarda en la ruta de `--out-file` (por defecto `micropc_YYYYMMDD_HHMMSS.wav`). Si hay
reconexiones, las sesiones siguientes se guardan como `nombre_s2.wav`, `nombre_s3.wav`, etc.

## Opciones

```
--pin PIN             obligatorio, 6 dígitos que muestra la app
--transport usb|bt    usb (por defecto) o bt
--host / --port       destino TCP (por defecto 127.0.0.1:47110)
--adb / --no-adb      ejecutar adb reverse (por defecto sí en Windows, no en Linux)
--codec auto|pcm16|pcm24|adpcm   petición START (por defecto auto)
--frame-ms N          petición de frame: 0 (auto), 10, 20 o 40
--rate HZ             0 (auto), 48000 o 44100
--duration S          segundos totales antes de terminar (0 = sin límite)
--once                no reconectar si se pierde la conexión
--out-file RUTA       WAV de salida
--play                reproducir en tiempo real (requiere sounddevice)
--device N            índice del dispositivo de salida de sounddevice (ver abajo)
--client-name NOMBRE  nombre que se envía en HELLO
--bt MAC --bt-channel N   Bluetooth (experimental)
```

Códigos de salida: `0` normal, `2` autenticación fallida / argumentos, `3` conexión imposible,
`4` error de protocolo.

## Usar el teléfono como micrófono en Windows (VB-Audio Virtual Cable)

1. Instala VB-Audio Virtual Cable y reinicia si lo pide. Tendrás una salida `CABLE Input` y una
   entrada `CABLE Output`.
2. Lista dispositivos de salida:

   ```bat
   py -c "import sounddevice as sd; print(sd.query_devices())"
   ```

3. Ejecuta el receptor hacia ese dispositivo:

   ```bat
   py MicroPC_Receiver.py --pin 482913 --play --device 12
   ```

   (sustituye `12` por el índice de `CABLE Input`; si hay varios hosts, elige el de MME/WASAPI).
4. En Discord/OBS/Zoom elige como micrófono `CABLE Output`.
5. Alternativa sin tiempo real: graba el WAV y arrástralo a la aplicación, o reprodúcelo con
   `--play` más tarde.

Nota: la reproducción continua con resampler no está implementada; el receptor escribe a 48 kHz, que
es lo que aceptan la mayoría de dispositivos. Si `sounddevice` no puede abrir 48 kHz, usa el WAV.

## Bluetooth (experimental)

- Empareja teléfono y PC desde Windows: **Configuración → Bluetooth y dispositivos → Agregar
  dispositivo**.
- En el teléfono: **CONECTAR POR BLUETOOTH**, elige tu PC en la lista. La app empieza a escuchar
  SPP (`MicroPC Studio`, UUID `00001101-0000-1000-8000-00805F9B34FB`) y solo acepta la MAC de esa PC.
- En el PC: `py MicroPC_Receiver.py --pin 482913 --transport bt --bt AA:BB:CC:DD:EE:FF --bt-channel N`.
  La MAC del teléfono aparece en el propio teléfono (Ajustes → Acerca del teléfono → Estado, o en la
  lista de Bluetooth de Windows).
- El receptor usa Winsock (`AF_BLUETOOTH`, `BTHPROTO_RFCOMM`, `SOCKADDR_BTH`) mediante `ctypes`, sin
  dependencias externas. **No se ha podido probar en hardware real** (el entorno de compilación no
  tiene adaptador Bluetooth). Windows no permite consultar el canal SDP desde Python estándar, por lo
  que `--bt-channel` se pasa a mano; Android asigna un canal dinámico al registrar el servicio, de
  modo que puede ser necesario probar canales 1..30 o crear un puente que haga la consulta SDP
  (por ejemplo, un pequeño programa en C# con `BluetoothDevice`/`RfcommDeviceService`).
- En Linux el receptor usa `socket.AF_BLUETOOTH` con el mismo `--bt-channel`.

## Solución de problemas

| Síntoma | Causa / solución |
|---|---|
| `adb reverse falló` / `no devices/emulators found` | Cable de datos (no solo carga), Depuración USB activa, aceptar el diálogo RSA en el teléfono, `adb kill-server && adb devices`. |
| `[auth] Código de emparejamiento incorrecto` | PIN caducado: cada vez que se pulsa CONECTAR se genera uno nuevo. Tras 3 fallos la app bloquea y hay que volver a pulsar CONECTAR. |
| `No se pudo conectar a 127.0.0.1:47110` | Pulsa primero **CONECTAR POR USB** en el teléfono (debe estar "Esperando conexión USB") o revisa `adb reverse --list`. |
| El teléfono muestra "Tiempo de espera agotado" | El receptor no envió `PING`/tráfico durante 6 s; no pauses el proceso (Ctrl+S en una consola Windows congela la salida). |
| Audio entrecortado por Bluetooth | Usa IMA ADPCM (por defecto) y frame de 20 ms; evita PCM16 por BT salvo en Modo Studio. |
| `sounddevice` no reproduce | Comprueba el índice con `sd.query_devices()` y que el dispositivo acepte 48 kHz mono; usa `--out-file` como alternativa. |

## Pruebas realizadas con este receptor

Ver `../PRUEBAS.md`: sesiones reales contra el simulador JVM del teléfono (mismo `SessionHandler`
Kotlin que la app) por TCP local: PCM16 con integridad exacta, ADPCM con 45.43 dB de SNR, PIN
incorrecto, reconexión automática tras corte. **No** se ha ejecutado contra un teléfono físico ni en
Windows real.
