# MicroPC Studio (Android) — convierta su teléfono en un micrófono para Windows 11

Aplicación Android real (Kotlin + Gradle, sin frameworks externos) que captura el micrófono del
teléfono con `AudioRecord` y lo transmite por **USB (ADB reverse + TCP loopback)** o por
**Bluetooth Classic SPP/RFCOMM** a un receptor en el PC. Diseñada y optimizada para el
**Infinix Hot 40 Pro** (Android 13/14), funciona en cualquier Android 8.0+ (API 26+).

- Sin anuncios, sin rastreadores, sin cuentas, sin servidores externos.
- Audio mono optimizado para voz: PCM 16 bits a 48 kHz por USB; IMA ADPCM por Bluetooth.
- Autenticación por PIN de 6 dígitos (PBKDF2 + HMAC-SHA256); el audio no se envía a ningún otro sitio.
- Servicio en primer plano con notificación visible y botón DETENER; mantiene la captura con la
  pantalla apagada (wake lock parcial solo mientras transmite).

## Estado de verificación (léalo antes de instalar)

| Comprobación | Resultado |
|---|---|
| Compilación `:app:assembleRelease` (AGP 8.5.2, Kotlin 2.0.21, SDK 34) | **Superada** |
| APK firmado y verificado (`apksigner`, `aapt2`) | **Superada** |
| 21 pruebas JVM (unitarias + integración de sesión) | **21/21 superadas** |
| Integración real receptor Python ↔ sesión Kotlin (simulador JVM del teléfono) por TCP: PCM16, ADPCM, PIN incorrecto, reconexión | **Superada** (ver `PRUEBAS.md`) |
| Instalación y captura con `AudioRecord` en un Infinix Hot 40 Pro físico | **NO ejecutada** (sin dispositivo en el entorno de compilación) |
| `adb reverse` desde Windows 11 real | **NO ejecutada** (sin Windows ni teléfono en el entorno) |
| Bluetooth RFCOMM con hardware real | **NO ejecutada** (sin adaptador Bluetooth) |

El APK es instalable y todo el código de captura, transporte y UI está implementado, pero las filas
"No ejecutada" solo puede confirmarlas usted con el teléfono y el PC. Detalles y limitaciones en
`PRUEBAS.md` y `LIMITACIONES.md`.

## Contenido del proyecto

```
MicroPC-Studio/
├── android/                      Proyecto Android completo (Gradle KTS)
│   ├── gradlew, gradlew.bat, gradle/wrapper/    Wrapper Gradle 8.9
│   ├── settings.gradle.kts, build.gradle.kts, gradle.properties
│   ├── keystore/                 Clave de firma de desarrollo (RSA 2048) + keystore.properties
│   └── app/
│       ├── build.gradle.kts
│       └── src/main/java/com/micropcstudio/app/
│           ├── protocol/         Protocolo v1 puro (Kotlin/JVM): tramas, mensajes, auth, códecs
│           ├── core/             Connection, SessionHandler, Capture (interfaces y política)
│           ├── audio/            AudioProbe (capacidades reales), AudioRecordCapture
│           ├── data/             Settings (Modo Normal / Studio) + SharedPreferences
│           ├── service/          StudioEngine (máquina de estados USB/BT) y StudioService
│           └── ui/               MainActivity, BluetoothActivity, LevelMeterView
│       └── src/test/...          AuthTest, CodecsTest, ProtocolTest, SessionIntegrationTest,
│                                 DeviceSimulator (simulador JVM del teléfono)
├── receiver/
│   ├── MicroPC_Receiver.py       Receptor de referencia (Windows/Linux, Python 3.9+)
│   ├── Recibir_USB.bat           Lanzador Windows para USB
│   ├── Recibir_Bluetooth.bat     Lanzador Windows para Bluetooth (experimental)
│   └── README_RECEPTOR.md        Manual del receptor
├── herramientas/vectores.py      Genera/verifica los vectores de referencia (auth + ADPCM)
├── pruebas/                      Evidencias: XML de JUnit y logs de las sesiones reales
├── PRUEBAS.md                    Qué se probó, cómo y con qué resultado
└── LIMITACIONES.md               Limitaciones conocidas y riesgos
```

Documentos principales: `MICROPC_PROTOCOL.md` (especificación del protocolo v1, también en la raíz
junto al APK) y `../MicroPC_Studio.apk` (APK release firmado, 4.77 MB, `versionName 1.0.0`,
`versionCode 1`).

## 1. Instalación del APK

Requisitos: Android 8.0 (API 26) o superior; ~6 MB libres; el APK está firmado con una clave RSA 2048
de desarrollo (esquema v2).

**Opción A — por ADB (recomendada, el mismo cable que usará después):**

```bat
adb install -r MicroPC_Studio.apk
```

**Opción B — sin PC:** copie `MicroPC_Studio.apk` al teléfono (cable como almacenamiento MTP,
Bluetooth, etc.), ábralo con el gestor de archivos y permita "Instalar aplicaciones desconocidas"
para ese gestor cuando lo pida.

Al abrir la app por primera vez pedirá:

1. **Micrófono** (`RECORD_AUDIO`): imprescindible para capturar.
2. **Notificaciones** (`POST_NOTIFICATIONS`, Android 13+): para mostrar la notificación del servicio
   en primer plano. Si la deniega, la app sigue funcionando pero Android no mostrará la notificación.
3. **Bluetooth** (`BLUETOOTH_CONNECT`, `BLUETOOTH_SCAN`, Android 12+): solo al pulsar
   **CONECTAR POR BLUETOOTH**. En Android 11 o inferior se pide **Ubicación** porque el sistema la
   exige para escanear dispositivos Bluetooth.

### Lista completa de permisos

| Permiso | Uso | Cuándo se pide |
|---|---|---|
| `RECORD_AUDIO` | captura con `AudioRecord` | al pulsar CONECTAR o ACTIVAR MICRÓFONO |
| `POST_NOTIFICATIONS` | notificación del servicio en primer plano | al abrir / iniciar |
| `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_MICROPHONE` | mantener la captura en segundo plano con notificación | automático (servicio) |
| `WAKE_LOCK` | evitar que la CPU duerma mientras transmite | automático |
| `INTERNET` | **solo** socket de loopback `127.0.0.1:47110` (USB/adb) | automático |
| `BLUETOOTH`, `BLUETOOTH_ADMIN` (máx. API 30) | Bluetooth Classic en Android ≤ 11 | al usar Bluetooth |
| `ACCESS_FINE_LOCATION` (máx. API 30) | requisito del sistema para descubrir dispositivos en Android ≤ 11 | al usar Bluetooth |
| `BLUETOOTH_CONNECT` (API 31+) | emparejar, listar y aceptar RFCOMM | al usar Bluetooth |
| `BLUETOOTH_SCAN` con `neverForLocation` (API 31+) | descubrir dispositivos para emparejar | al pulsar BUSCAR DISPOSITIVOS |

No se declara `RECORD_BACKGROUND_AUDIO` ni acceso a Internet más allá del socket local; el manifiesto
fija `usesCleartextTraffic=false`.

## 2. Uso básico (Modo Normal)

1. Abra **MicroPC Studio**. Verá el estado **Desconectado** y el botón **CONECTAR POR USB**.
2. Pulse **CONECTAR POR USB**. Si es la primera vez, la app muestra una ayuda con los pasos de
   depuración USB (botón **ABRIR OPCIONES DE DESARROLLADOR** o **CONTINUAR DE TODOS MODOS**).
3. La app pasa a **Esperando conexión USB** y muestra un **PIN de 6 dígitos** en grande.
4. En el PC ejecute el receptor con ese PIN (sección 3). Al conectar y autenticar, el estado pasa a
   **Conectado**.
5. Pulse **ACTIVAR MICRÓFONO** (o púlselo antes de conectar: se iniciará solo al autenticar).
   El estado pasa a **Transmitiendo**; el medidor de nivel, la calidad, frecuencia, tasa de bits,
   latencia estimada, pérdidas y los indicadores SIN SATURACIÓN / VOZ / SILENCIO / GANANCIA se
   actualizan en vivo.
6. **DETENER** detiene la transmisión, cierra la conexión, apaga el servicio y vuelve a
   **Desconectado**. Puede reiniciar tantas veces como quiera: cada CONECTAR genera un PIN nuevo.

**Modo Studio** (interruptor en la tarjeta "Modo de uso"): habilita fuente de audio
(AUTO / SIN PROCESAR / RECONOCIMIENTO DE VOZ / MICRÓFONO), duración de frame (10/20/40 ms), búfer de
captura (2–16 frames), ganancia software (0–24 dB, se aplica en vivo), "PCM 16 bits por Bluetooth"
(experimental) y "Captura PCM de 24 bits" (experimental, solo si el teléfono expone realmente
`ENCODING_PCM_24BIT_PACKED`; la app lo comprueba y muestra "Capacidades detectadas"). En Modo Normal
se usa siempre 48 kHz, frame de 10 ms, 4 frames de búfer, ganancia 0 dB, fuente AUTO y el códec
adecuado al transporte. Los cambios de formato se aplican al iniciar la siguiente transmisión.

## 3. Conexión USB (ADB reverse) — paso a paso

Android no puede convertirse por sí solo en un micrófono USB Audio Class, por lo que se usa el canal
de depuración ADB: el PC reenvía el puerto 47110 del teléfono a su propio `127.0.0.1` y se conecta.
**No se necesita root, ni red Wi‑Fi, ni Internet.** El teléfono solo escucha en `127.0.0.1:47110`.

1. **Active las opciones de desarrollador en el Infinix Hot 40 Pro:**
   Ajustes → **Acerca del teléfono** → toque 7 veces **Número de compilación** (en algunas versiones
   de XOS: Ajustes → Acerca del teléfono → **Versión de software** → toque 7 veces). Introduzca su
   bloqueo si lo pide.
2. Ajustes → **Sistema** → **Opciones de desarrollador** → active **Depuración USB**
   ("USB debugging"). En XOS puede llamarse "Depuración USB" dentro de "Opciones de desarrollador".
3. Conecte el teléfono al PC con un **cable USB de datos** (no todos los cables de carga permiten
   datos). En el teléfono, si aparece un aviso de modo USB, elija **Transferencia de archivos (MTP)**
   o "Sin transmisión de datos"; la depuración funciona con cualquiera, pero evite "Solo carga".
4. En el PC, instale **Android Platform Tools** (<https://developer.android.com/tools/releases/platform-tools>)
   y añádalo al PATH. Compruebe `adb version`.
5. En el teléfono aparece **"¿Permitir depuración USB?"** con la huella RSA del PC. Marque
   **"Confiar siempre en este equipo"** y pulse **Permitir**. Si no aparece: desconecte y reconecte el
   cable, o Ajustes → Opciones de desarrollador → **Revocar autorizaciones de depuración USB** y repita.
6. En el PC: `adb devices` debe mostrar `XXXXXXXX    device` (si dice `unauthorized`, acepte el
   diálogo; si dice `offline`, `adb kill-server && adb devices`).
7. En el teléfono: **MicroPC Studio → CONECTAR POR USB**. Verá "Esperando conexión USB" y el PIN.
8. En el PC, desde `MicroPC-Studio/receiver/`:

   ```bat
   py MicroPC_Receiver.py --pin 482913
   ```

   (o doble clic en `Recibir_USB.bat`). El receptor ejecuta
   `adb reverse tcp:47110 tcp:47110` y conecta a `127.0.0.1:47110`.
9. En el teléfono, pulse **ACTIVAR MICRÓFONO** si aún no lo hizo. El receptor imprime
   `[stream] Formato real: PCM 16 bits · 48000 Hz · mono · frame 10 ms` y guarda el audio.
10. Para terminar: `Ctrl+C` en el receptor (envía `BYE`; la app queda "Esperando reconexión") y
    **DETENER** en la app. El PC puede reconectarse sin tocar el teléfono mientras siga en ese estado.

Verificación manual del canal: `adb reverse --list` debe mostrar `tcp:47110 tcp:47110`.

Si `adb reverse` falla: cable de datos, depuración activa, PC autorizado, y que la app esté en
"Esperando conexión USB" (es quien abre el puerto 47110 en el teléfono).

## 4. Conexión Bluetooth Classic (SPP/RFCOMM)

1. Active Bluetooth en ambos dispositivos y **empareje** el teléfono con el PC:
   en Windows 11: Configuración → **Bluetooth y dispositivos** → **Agregar dispositivo** →
   Bluetooth → elija el teléfono. Confirme el código en ambos lados.
2. En la app pulse **CONECTAR POR BLUETOOTH**. La primera vez pedirá permisos de Bluetooth
   (y ubicación en Android ≤ 11). Se abre la pantalla "Conectar por Bluetooth" con la lista de
   dispositivos emparejados; **BUSCAR DISPOSITIVOS** inicia el descubrimiento. Si su PC no aparece,
   puede tocar el PC en la lista para iniciar el emparejamiento desde el teléfono.
3. Toque su PC. La app vuelve a la pantalla principal en **Esperando conexión Bluetooth**, muestra un
   PIN nuevo y registra el servicio SPP `MicroPC Studio` (UUID `00001101-0000-1000-8000-00805F9B34FB`).
   Solo acepta conexiones desde la MAC del PC seleccionado.
4. En el PC, con el teléfono emparejado, ejecute (experimental):

   ```bat
   py MicroPC_Receiver.py --pin 482913 --transport bt --bt AA:BB:CC:DD:EE:FF --bt-channel 1
   ```

   o `Recibir_Bluetooth.bat`. La MAC del teléfono se consulta en el teléfono
   (Ajustes → Acerca del teléfono → Estado) o en Windows (Bluetooth y dispositivos).
5. Pulse **ACTIVAR MICRÓFONO** en la app. El códec por defecto es **IMA ADPCM 4 bits a 48 kHz**
   (244 B por frame de 10 ms ≈ 195 kbps), porque Bluetooth Classic no garantiza 768 kbps estables.
   La pantalla muestra la calidad real negociada. En Modo Studio puede activar "PCM 16 bits por
   Bluetooth" (experimental, 768 kbps; puede entrecortarse).

**Importante y honesto:** la parte Android (registro SPP, aceptación filtrada por MAC, sesión,
ADPCM) está implementada y compartida con la ruta USB (probada en JVM). El receptor Python para
Bluetooth en Windows usa Winsock por `ctypes` y **no se ha podido probar en hardware**; además Windows
no expone el canal SDP al script, por lo que `--bt-channel` debe indicarse a mano (Android asigna un
canal dinámico). Si el canal 1 no funciona, pruebe otros o use el receptor por USB. Ver
`LIMITACIONES.md`.

## 5. Audio hacia otras aplicaciones de Windows

El receptor guarda un WAV por sesión (`--out-file`). Para usarlo como micrófono en vivo en
Discord/OBS/Zoom/Teams instale **VB-Audio Virtual Cable**, y ejecute
`py MicroPC_Receiver.py --pin 482913 --play --device <índice de CABLE Input>`
(`py -m pip install sounddevice`). Luego elija `CABLE Output` como micrófono en la otra aplicación.
Detalles en `receiver/README_RECEPTOR.md`.

## 6. Compilar desde el código fuente

Requisitos: JDK 17, Android SDK con Platform 34 y Build-Tools 34.0.0 (`ANDROID_HOME` definido).
El wrapper descarga Gradle 8.9.

```bash
cd android
./gradlew :app:assembleRelease        # Windows: gradlew.bat :app:assembleRelease
# APK: app/build/outputs/apk/release/app-release.apk
./gradlew :app:testDebugUnitTest      # 21 pruebas JVM
./gradlew simulator --args="PIN=123456 DURATION=20"   # teléfono simulado por TCP
```

Firma: `app/build.gradle.kts` lee `keystore.properties` (`storeFile=micropcstudio-release.jks`,
`storePassword=micropcstudio2026`, `keyAlias=micropcstudio`, `keyPassword=micropcstudio2026`). Es una
**clave de desarrollo incluida a propósito** para que el proyecto compile sin configuración; no la use
para publicar en tiendas. Para su propia clave: `keytool -genkeypair -keystore ...` y edite
`keystore.properties`.

Dependencias: solo AndroidX (core-ktx, appcompat, material, activity-ktx, lifecycle-runtime-ktx),
Kotlin coroutines y JUnit en tests. Sin librerías de terceros de audio, red o anuncios.

## 7. Arquitectura en una vista

- `StudioEngine` (singleton en proceso, dirigido por `StudioService` en primer plano): máquina de
  estados IDLE → LISTENING → CONNECTED → STREAMING; genera el PIN; abre `ServerSocket` en
  `127.0.0.1:47110` o `BluetoothServerSocket` RFCOMM; acepta conexiones y ejecuta un `SessionHandler`
  por conexión; cuenta intentos fallidos (3) y bloquea; mantiene wake lock durante el stream.
- `SessionHandler` (Kotlin/JVM puro, sin Android): handshake, PBKDF2/HMAC, negociación, cola de 64
  frames, codificación, envío, heartbeat (`STATS` 1 Hz, `PING` 2 s), watchdog de 10 s/6 s.
- `AudioRecordCapture`: `AudioRecord` con lectura bloqueante en hilo propio, fuente según ajustes
  (AUTO → UNPROCESSED → VOICE_RECOGNITION → MIC), ganancia software, RMS/pico/saturación/silencio.
  `AudioProbe` prueba 48 kHz y 44.1 kHz y, en API 31+, si 24 bits está realmente disponible.
- `protocol/`: tramas y mensajes v1, códecs PCM16/PCM24/IMA ADPCM; compartido por la app, los tests y
  el simulador.
- `ui/`: `MainActivity` (panel oscuro Material 3), `BluetoothActivity` (emparejados + descubrimiento),
  `LevelMeterView` (medidor de 48 segmentos).

## 8. Documentación

- `MICROPC_PROTOCOL.md` — protocolo v1 completo (tramas, auth, negociación, códecs, tiempos).
- `PRUEBAS.md` — pruebas ejecutadas, comandos y resultados reales; pruebas no ejecutadas.
- `LIMITACIONES.md` — limitaciones conocidas.
- `receiver/README_RECEPTOR.md` — manual del receptor para Windows.
