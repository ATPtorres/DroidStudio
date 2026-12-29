# Limitaciones conocidas — MicroPC Studio 1.0.0

Este documento enumera lo que la app **no** hace, lo que no se pudo verificar y los riesgos que debe
conocer antes de confiar en ella para uso real. Nada de esto invalida el APK, pero cambia lo que puede
esperar de él sin probarlo antes en su Infinix Hot 40 Pro y su PC Windows 11.

## 1. Verificación en hardware real: pendiente

El entorno de compilación es una VM Linux sin teléfono Android, sin `/dev/kvm` (no se pudo ni iniciar
un emulador), sin adaptador Bluetooth y sin Windows. Por tanto **no se ha comprobado en hardware**:

- La instalación y el arranque del APK en un Infinix Hot 40 Pro (Android 13/14).
- La captura real con `AudioRecord`: qué frecuencias acepta el dispositivo (48 kHz / 44,1 kHz), qué
  fuentes de audio existen realmente (`UNPROCESSED`, `VOICE_RECOGNITION`, `MIC`), si expone o no PCM de
  24 bits y con qué latencia y tamaño de búfer se comporta.
- El comportamiento con la pantalla apagada o bloqueada, el consumo de batería/CPU/memoria y la
  política de ahorro de energía de XOS/Infinix sobre el servicio en primer plano.
- El ciclo real de pulsaciones en pantalla (inicio, detención y reinicio repetidos, cambios de modo).
- `adb reverse` desde Windows 11, la autorización RSA en el Infinix y el receptor Python en Windows.
- Bluetooth Classic en hardware: emparejamiento, SPP, ancho de banda y estabilidad reales.

Las pruebas JVM y la integración Python↔simulador JVM (ver `PRUEBAS.md`) ejercitan el protocolo, la
autenticación, la negociación, los códecs, la sesión y la reconexión con el **mismo código Kotlin** que
usa la app, pero **no** sustituyen a esas comprobaciones.

## 2. USB: no es un micrófono USB Audio Class

- La transmisión USB depende de **ADB** (Opciones de desarrollador + Depuración USB + autorización del
  PC + `adb` instalado en Windows). Sin ADB no hay ruta USB. No se requiere root.
- Android no se presenta al PC como dispositivo de audio USB estándar; si quiere eso, necesita otra
  solución (no incluida).
- El receptor ejecuta `adb reverse tcp:47110 tcp:47110` en **cada** conexión. Si se reinicia `adb`
  (`adb kill-server`), se desenchufa el cable o se revoca la depuración, la reconexión fallará hasta
  que el receptor vuelva a ejecutar `adb reverse` (lo intenta en cada reintento).
- Dejar la Depuración USB activada aumenta la superficie de ataque del teléfono: úsela solo con su PC
  de confianza y desactívela cuando no la necesite.
- El tráfico USB va por loopback del PC tras `adb`; no pasa por Wi‑Fi ni por Internet.

## 3. Receptor para Windows: alcance real

- `MicroPC_Receiver.py` **no se ejecutó en Windows 11** en este entorno (solo en Linux con `--no-adb`).
  Usa únicamente biblioteca estándar en la ruta USB y ejecuta `adb` mediante `subprocess`; el código de
  Bluetooth en Windows usa `ctypes`/Winsock y es el fragmento menos probado de todo el proyecto.
- **No incluye un driver de micrófono virtual.** El receptor guarda WAV y, opcionalmente, reproduce en
  tiempo real con `sounddevice` hacia un dispositivo de salida. Para que Discord/OBS/Zoom lo vean como
  micrófono hay que instalar **VB-Audio Virtual Cable** (u otro cable virtual) y seleccionar
  `CABLE Input` como salida del receptor y `CABLE Output` como micrófono en la otra app.
- `--play` no se probó con `sounddevice` real (no hay dispositivos de audio en la VM). No hay
  resampler: si el dispositivo de salida no acepta 48 kHz mono, la reproducción puede fallar; use el
  WAV como alternativa.
- Los WAV crecen sin límite (768 kbps ≈ 5,8 MB/min en PCM16). El receptor no rota archivos por tamaño;
  use `--duration` o `Ctrl+C`.
- La reconexión del receptor es un bucle de 1 s mientras el teléfono siga escuchando; si la app se
  bloqueó por 3 PIN incorrectos o se pulsó DETENER, el receptor seguirá reintentando hasta que lo
  detenga.
- El código de salida 2 distingue PIN incorrecto/argumentos; no hay más granularidad.

## 4. Bluetooth Classic: experimental de punta a punta

- **App Android:** la parte de servidor RFCOMM está implementada (registro SPP con UUID estándar,
  `listenUsingRfcomm…` con alternativa insegura, filtro por MAC de la PC seleccionada, permisos
  Android 12+ y ubicación en ≤11, descubrimiento y emparejamiento en `BluetoothActivity`). Comparte
  `SessionHandler` con la ruta USB, probada en JVM. **No se ejecutó en hardware.**
- **Receptor Windows:** crea un socket RFCOMM con Winsock por `ctypes`. Windows no expone el canal SDP
  del servicio `MicroPC Studio` al script, y Android asigna un **canal dinámico** al registrar el
  servicio; por eso `--bt-channel` se pasa a mano (por defecto 1) y puede no coincidir. Si no conecta,
  pruebe otros canales o use USB. Una solución completa requeriría consultar SDP (p. ej. un pequeño
  componente C#/.NET con `RfcommDeviceService.FromIdAsync`), que no se incluye.
- **Ancho de banda:** Bluetooth Classic SPP en la práctica da del orden de 100–250 kbps. Por eso el
  códec por defecto es **IMA ADPCM** (195 kbps a 10 ms), que es **con pérdida** (SNR medido 45,4 dB en
  el seno de prueba; el primer bloque arranca con ~29 dB). PCM16 por Bluetooth (768 kbps) existe solo
  como opción experimental en Modo Studio y es probable que se entrecorte. PCM24 no se ofrece por
  Bluetooth.
- La latencia Bluetooth será mayor que la USB; no se ha medido.
- Algunos PC no tienen Bluetooth Classic (solo BLE) o tienen adaptadores con drivers que no exponen
  SPP; en ese caso la ruta Bluetooth no funcionará.

## 5. Audio: qué es real y qué no

- **PCM16 por USB** es la ruta de máxima calidad: muestras `AudioRecord` sin compresión, sin
  procesamiento añadido salvo la ganancia software opcional (0–24 dB, solo Modo Studio).
- **PCM24** es experimental y solo se activa si el teléfono expone de verdad captura PCM de 24 bits
  (se consulta en API 31+). Si el hardware no lo expone, la opción no se ofrece; **nunca se convierte
  PCM16 a 24 bits**. No se ha comprobado si el Infinix Hot 40 Pro lo expone.
- No se aplica cancelación de eco, reducción de ruido ni AGC propios. La fuente AUTO elige primero
  `UNPROCESSED` si existe y cae a `VOICE_RECOGNITION`/`MIC`; algunas ROMs aplican sus propios efectos
  según la fuente, y eso solo se puede comprobar en el dispositivo.
- El indicador de saturación, nivel, pico y silencio se calculan sobre PCM16 (para PCM24 se usa la
  muestra convertida). Los umbrales de "silencio" y "voz" son orientativos.
- La latencia que muestra la app es una **estimación** (`RTT/2 + frame + cola`), no una medición
  acústica; no se validó con hardware.
- La cola de captura es de 64 frames; si el enlace se atasca se descartan frames nuevos y se reflejan
  en `framesDropped` y en los saltos de `seq`. No hay ocultación de pérdidas en el receptor (los
  huecos se ven como discontinuidades en el WAV).
- La reconexión no rellena el audio perdido: cada sesión del receptor es un WAV distinto.

## 6. Seguridad

- La autenticación es PIN de 6 dígitos con PBKDF2-HMAC-SHA256 (20000 iteraciones) y challenge-response
  HMAC; el PIN no viaja. Con 3 intentos por sesión de escucha y bloqueo, un atacante local solo puede
  intentar 3 PIN antes de que el usuario tenga que regenerar; el espacio de 10⁶ PIN no es resistente a
  un ataque offline sobre capturas del handshake (salt/nonce visibles), pero el objetivo es evitar
  conexiones no autorizadas, no proteger el audio con cifrado fuerte.
- **El audio no va cifrado** por el protocolo: en USB viaja por loopback del PC y `adb`; en Bluetooth
  depende del cifrado del enlace del emparejamiento. No lo use en redes/entornos hostiles.
- La app no envía nada a Internet; el permiso `INTERNET` es solo para el socket de loopback. Cualquier
  proceso local del PC puede intentar conectarse a `127.0.0.1:47110` mientras la app escucha, pero
  necesita el PIN.
- La clave de firma del APK es una **clave de desarrollo incluida en el proyecto**
  (`android/keystore/`, contraseña en `keystore.properties`). No la use para distribuir en tiendas;
  genere su propia clave.
- El APK está firmado solo con esquema v2 (suficiente para Android 8+).

## 7. Aplicación y sistema

- Un solo cliente y un solo stream a la vez. Mientras una conexión está activa, el servidor no acepta
  otra hasta que termina.
- El servicio en primer plano es de tipo `microphone`; en Android 14 debe iniciarse desde la UI en
  primer plano (la app lo hace). Si el fabricante aplica una política agresiva de ahorro de energía,
  podría cortar la captura con la pantalla apagada; no se pudo comprobar en XOS. Si ocurre, excluya
  MicroPC Studio de la optimización de batería en Ajustes.
- La interfaz está en español, en tema oscuro y pensada para vertical. No hay soporte multi-idioma ni
  tablet.
- El Bluetooth requiere ubicación en Android 11 o inferior por exigencia del sistema para escanear;
  la app no usa la ubicación para otra cosa.
- Los cambios de formato en Modo Studio se aplican en el siguiente inicio de transmisión; la ganancia
  sí se aplica en vivo. La fuente de audio se elige al crear `AudioRecord` para cada stream.

## 8. Compilación

- El wrapper de Gradle descarga Gradle 8.9 y las dependencias AndroidX desde Internet la primera vez.
  El APK entregado ya está compilado; esto solo afecta a quien recompile.
- Se compiló con JDK 17, AGP 8.5.2, Kotlin 2.0.21, compileSdk/targetSdk 34 y Build-Tools 34.0.0. No se
  probaron otras combinaciones (JDK 21, SDK 35, AGP 8.7+).
- `DeviceSimulator` y los tests viven en `src/test` y no forman parte del APK.

## 9. Lo que sigue sin estar demostrado

En una frase: **el APK compila, está firmado, instala como cualquier APK Android 8+ y su protocolo y
sesión funcionan de extremo a extremo contra un receptor Python real usando el mismo código Kotlin; pero
la captura con micrófono real en el Infinix Hot 40 Pro, `adb reverse` en Windows 11 y Bluetooth en
hardware no se han ejecutado y deben probarse antes de considerarlo "terminado" según el criterio del
pliego.** Las secciones 2–5 de `PRUEBAS.md` listan exactamente qué está superado y qué no.
