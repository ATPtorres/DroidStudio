# Resultados reales de las pruebas — MicroPC Studio 1.0.0

Todo lo que aparece como **SUPERADA** en este documento se ejecutó realmente en el entorno de
compilación y sus salidas están archivadas en `pruebas/`. Todo lo que requiere el teléfono físico, un
adaptador Bluetooth o Windows 11 real aparece como **NO EJECUTADA**: no se ha simulado ni declarado
como superado.

## 1. Entorno de ejecución

| Elemento | Valor |
|---|---|
| Máquina | VM Linux (Ubuntu 22.04, 2 vCPU, 4 GB RAM, sin `/dev/kvm`) |
| Dispositivo Android | **Ninguno** (no hay teléfono ni emulador posible: sin KVM) |
| Adaptador Bluetooth | **Ninguno** |
| Windows 11 | **No disponible** (el receptor Python se ejecutó en Linux contra TCP local) |
| JDK | Eclipse Temurin 17.0.21.1+2 |
| Gradle | 8.9 (wrapper generado en el proyecto) |
| Android SDK | Platform 34, Build-Tools 34.0.0, Platform-Tools |
| AGP / Kotlin | 8.5.2 / 2.0.21 |
| Python | 3.12 (receptor y vectores) |

## 2. Compilación y APK

| Prueba | Comando | Resultado |
|---|---|---|
| Compilación Kotlin debug + tests | `gradle :app:testDebugUnitTest` | **SUPERADA** — `BUILD SUCCESSFUL` (log `pruebas/test3.log`) |
| Ensamblado release firmado | `gradle :app:assembleRelease wrapper` | **SUPERADA** — `BUILD SUCCESSFUL in 2m 35s` |
| Firma APK | `apksigner verify --verbose --print-certs app-release.apk` | **SUPERADA** — `Verifies`, esquema v2: `true`, 1 firmante |
| Manifiesto / badging | `aapt2 dump badging`, `aapt2 dump xmltree` | **SUPERADA** — ver abajo |

Datos reales del APK entregado (`MicroPC_Studio.apk`):

- Tamaño: **4 774 593 bytes**; SHA-256: `0e6a6524eee0ed586873db847e83e63fb2dba5b096b89f3e828bf36c76bf34c5`.
- `package: com.micropcstudio.app`, `versionCode=1`, `versionName=1.0.0`, `minSdk=26`, `targetSdk=34`,
  `compileSdk=34`, etiqueta `MicroPC Studio`, actividad lanzable `com.micropcstudio.app.ui.MainActivity`.
- Firma: `CN=MicroPC Studio, OU=Development, O=MicroPC Studio, L=Cercado, ST=La Paz, C=BO`,
  RSA 2048; huella SHA-256 del certificado `b0b207a4b0c4a390fd9c9386f4c96513480af2c0050669b96ae04c862814c032`.
- Permisos en el APK: `RECORD_AUDIO`, `INTERNET`, `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_MICROPHONE`,
  `POST_NOTIFICATIONS`, `WAKE_LOCK`, `BLUETOOTH`/`BLUETOOTH_ADMIN`/`ACCESS_FINE_LOCATION` (máx. SDK 30),
  `BLUETOOTH_SCAN` (`neverForLocation`), `BLUETOOTH_CONNECT` (más el permiso interno de AndroidX
  `DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION`).
- Servicio `StudioService` con `foregroundServiceType=0x00000080` (microphone); `usesCleartextTraffic=false`.
- Contenido: `classes.dex` (8,8 MB), `resources.arsc` (1,0 MB), `AndroidManifest.xml`.

## 3. Pruebas JVM automatizadas — 21/21 SUPERADAS

Resultado JUnit archivado en `pruebas/TEST-*.xml` (0 fallos, 0 errores):

| Clase | Nº | Qué comprueba |
|---|---:|---|
| `AuthTest` | 3 | PIN de 6 dígitos con formato `123 456`; PIN incorrecto da prueba distinta; PBKDF2 y pruebas HMAC coinciden con vectores de Python (`herramientas/vectores.py`) |
| `CodecsTest` | 5 | tamaños de payload por códec/frame; ida y vuelta PCM16/PCM24; vector ADPCM del primer bloque; ADPCM con estado entre bloques y SNR (bloque 1 > 25 dB, bloque 2 > 35 dB, primeras 8 muestras `[0,11,41,104,240,533,1164,2521]`); silencio y escala completa estables |
| `ProtocolTest` | 5 | ida y vuelta de todos los mensajes; rechazo de payloads truncados; rechazo de magic/versión/longitud inválidos; secuencia y detección de EOF; cabecera de 14 bytes little-endian |
| `SessionIntegrationTest` | 8 | integración real sobre sockets TCP locales con `SessionHandler` y captura sintética (seno 440 Hz, amp. 0.5) — ver abajo |

Pruebas de `SessionIntegrationTest` (todas SUPERADAS):

1. `pcm16EndToEndExactAudioIntegrity` — cada muestra PCM16 recibida es **exactamente** la generada.
2. `adpcmEndToEndDecodesWithGoodSnr` — ADPCM extremo a extremo con SNR > 30 dB.
3. `wrongPinIsRejectedAndCountsAttempts` — PIN incorrecto → `AUTH_FAIL`, 2 intentos restantes.
4. `wrongPinWithRemainingAttemptsDoesNotExhaust` — un fallo con intentos restantes no agota el contador.
5. `phoneInitiatedStartSendsUnsolicitedConfigAndDuplicateIsIdempotent` — inicio desde el teléfono con `CONFIG` no solicitado; `START` duplicado no reinicia el stream y la secuencia de `AUDIO` es continua.
6. `stopWithoutStreamReturnsZeroCounters` — `STOP` sin stream → `STOPPED` con ceros.
7. `receiverCanReconnectAfterByeAndStreamAgain` — `BYE` + reconexión + nuevo stream.
8. `wrongPinDoesNotBreakReconnectButExhaustedAttemptsReported` — dos PIN incorrectos seguidos con contador compartido → `attemptsExhausted=true`.

Tiempo total de la suite en la última ejecución: ~1,3 s de tests (1 min 12 s con el arranque de Gradle).

## 4. Integración real receptor Python ↔ sesión Kotlin (simulador JVM)

Como no hay teléfono, se ejecutó el **simulador JVM** (`DeviceSimulator.kt`), que usa el **mismo**
`SessionHandler`, protocolo, autenticación, negociación y códecs que la app, con captura sintética
(seno 440 Hz, amplitud 0.5, 48 kHz) y TCP en `127.0.0.1:47110`. El otro extremo fue el receptor real
`MicroPC_Receiver.py` (el mismo que se entrega para Windows), en Linux con `--no-adb`.

Comandos:

```
gradle simulator --args="PIN=123456 PORT=47110 DURATION=110 DROP_AFTER=0"
python3 MicroPC_Receiver.py --no-adb --pin 123456 --codec pcm16 --duration 6 --once --out-file /tmp/rec_pcm16.wav
python3 MicroPC_Receiver.py --no-adb --pin 123456 --codec adpcm --duration 6 --once --out-file /tmp/rec_adpcm.wav
python3 MicroPC_Receiver.py --no-adb --pin 000000 --codec pcm16 --duration 2 --once --out-file /tmp/rec_badpin.wav

gradle simulator --args="PIN=123456 PORT=47110 DURATION=55 DROP_AFTER=120"
python3 MicroPC_Receiver.py --no-adb --pin 123456 --codec pcm16 --duration 7 --out-file /tmp/rec_reconn.wav
```

| Prueba | Resultado real | Evidencia |
|---|---|---|
| Handshake + auth + `START`/`CONFIG` + stream PCM16 | **SUPERADA** — `Formato real: PCM 16 bits · 48000 Hz · mono · frame 10 ms · 960 B/frame · 768 kbps`; 564 frames recibidos, 0 perdidos, 5,64 s de audio; WAV 48 kHz/mono/16 bits de 541 484 bytes; frecuencia medida 439,98 Hz; RMS −9,03 dBFS; pico 16384 (0,5 de escala); SNR frente al seno ideal 92,21 dB (el PCM16 es copia exacta; el límite es la rejilla de fase de la comparación) | `rec_pcm16.log`, `simA.log` |
| Stream IMA ADPCM | **SUPERADA** — `Formato real: IMA ADPCM 4 bits · 48000 Hz · mono · frame 10 ms · 244 B/frame · 195 kbps`; 598 frames, 0 perdidos, 5,98 s; primeras 8 muestras decodificadas `[0, 11, 41, 104, 240, 533, 1164, 2521]` (idénticas al vector de referencia); **SNR 45,43 dB** frente al seno ideal | `rec_adpcm.log`, `simA.log` |
| PIN incorrecto | **SUPERADA** — `[auth] Código de emparejamiento incorrecto`, código de salida **2**, no se crea WAV; en el simulador `intentos restantes=2`, sesión `auth=false` | `rec_badpin.log`, `simA.log` |
| `STOP` + `BYE` ordenados | **SUPERADA** — el simulador registra `Stream detenido: capturados=564 enviados=564 perdidos=0` y `El receptor finalizó la sesión` | `simA.log` |
| Corte y reconexión automática | **SUPERADA** — el simulador cortó la sesión tras 121 frames (`Corte simulado de prueba`); el receptor reintentó a 1 s y completó 4 sesiones (`rec_reconn.wav`, `_s2`, `_s3`; la 4.ª la cerró `--duration 7`), 120/121/121 frames recibidos por sesión, 0 perdidos | `rec_reconn.log`, `simB.log` |
| Vectores de referencia | **SUPERADO** — `python3 herramientas/vectores.py` reproduce clave, pruebas HMAC, cabeceras ADPCM y SNR (29,11 dB bloque 1; 46,68 dB bloque 2) y coincide con `AuthTest`/`CodecsTest` | ejecución local |

Nota: el simulador puede entregar algo menos de 100 frames/s (564 frames en la sesión PCM16,
598 en la ADPCM) porque la captura sintética usa `Thread.sleep(10 ms)` y el arranque en frío de la
JVM; es una propiedad del simulador, no del transporte. El `AudioRecord` real va marcado por el reloj
de hardware. La numeración `seq`, los timestamps y los contadores fueron coherentes en todas las
sesiones.

## 5. Pruebas obligatorias del pliego: estado real

| Comprobación pedida | Estado | Detalle |
|---|---|---|
| Compilación del proyecto | **SUPERADA** | Gradle release y debug, ver §2 |
| Instalación del APK cuando exista dispositivo | **NO EJECUTADA** | No hay dispositivo. `adb install -r MicroPC_Studio.apk` documentado |
| Permisos del micrófono | **NO EJECUTADA en dispositivo** | Declarados y solicitados en código; verificados en el manifiesto del APK con `aapt2` |
| Captura de audio (`AudioRecord`) | **NO EJECUTADA en dispositivo** | Implementada en `AudioRecordCapture.kt`; no ejecutable sin micrófono real |
| Transmisión USB (adb reverse) | **NO EJECUTADA con adb** | Ruta TCP loopback idéntica probada con simulador; `adb reverse` real no |
| Transmisión Bluetooth | **NO EJECUTADA** | Sin adaptador Bluetooth; código Android y receptor Windows BT sin verificar en hardware |
| Reconexión | **PARCIAL** | **SUPERADA** en JVM y con receptor Python sobre TCP; no en hardware |
| Bloqueo y desbloqueo de pantalla | **NO EJECUTADA** | Wake lock parcial implementado; requiere dispositivo |
| Inicio y detención repetidos | **PARCIAL** | Inicio/detención/reconexión repetidos entre sesiones: **SUPERADO** en JVM/Python (4 sesiones consecutivas); pulsaciones reales en pantalla: no ejecutadas |
| Consumo de recursos | **NO EJECUTADA** | Requiere dispositivo (batería, CPU, memoria) |
| Integridad del audio | **SUPERADA en JVM** | PCM16 bit a bit exacto; ADPCM 45,43 dB; no medida con el micrófono real |
| Compatibilidad con el receptor Windows | **PARCIAL** | Protocolo y receptor Python ejecutados en Linux; el mismo script en Windows 11 no se ejecutó |

## 6. Defectos encontrados y corregidos durante las pruebas

- El primer vector ADPCM "de referencia" se había generado con un desempate distinto al del
  codificador canónico; el decodificador producía las mismas muestras y SNR, pero los nibbles diferían.
  Se fijó el algoritmo canónico en `herramientas/vectores.py`, en `CodecsTest.kt` y en
  `MICROPC_PROTOCOL.md` §5.4.
- El test de agotamiento de intentos abría una sola conexión en el arnés; se corrigió a dos.
- La tarea Gradle `simulator` usaba `sourceSets["test"]` en tiempo de configuración (fallaba en
  Android); ahora toma el classpath de `testDebugUnitTest` tras evaluar el proyecto.
- El receptor validaba la MAC Bluetooth solo dentro del bucle de reconexión; ahora sale con código 2.

## 7. Cómo reproducir

```bash
cd MicroPC-Studio/android
./gradlew :app:testDebugUnitTest
./gradlew simulator --args="PIN=123456 DURATION=30" &
cd ../receiver && python3 MicroPC_Receiver.py --no-adb --pin 123456 --duration 5 --once --out-file /tmp/prueba.wav
```

En Windows, sin `--no-adb`, el receptor ejecuta `adb reverse` automáticamente.
