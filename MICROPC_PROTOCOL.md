# MicroPC Studio Protocol v1

Especificación del protocolo de audio entre la app Android **MicroPC Studio** (teléfono, servidor)
y un receptor de escritorio (PC Windows 11, cliente). Versión de protocolo: **1**.
Este documento es normativo: cualquier receptor (Python, C#, C++, Rust…) que lo cumpla es
compatible con el APK `MicroPC_Studio.apk` (versión 1.0.0).

Implementaciones de referencia incluidas en este repositorio:

- Emisor Android (Kotlin): `MicroPC-Studio/android/app/src/main/java/com/micropcstudio/app/`
  (`protocol/Protocol.kt`, `protocol/Messages.kt`, `protocol/Auth.kt`, `protocol/Codecs.kt`,
  `protocol/FrameIO.kt`, `core/SessionHandler.kt`).
- Receptor PC (Python 3, sin dependencias obligatorias): `MicroPC-Studio/receiver/MicroPC_Receiver.py`.
- Simulador JVM del teléfono (mismo código de sesión, audio sintético): `DeviceSimulator.kt`
  (`./gradlew simulator --args="PIN=123456 DURATION=20"`).

---

## 1. Resumen y transportes

| Transporte | Cómo se establece | Quién conecta | Códec por defecto |
|---|---|---|---|
| **USB (1)** | Cable USB + ADB. El PC ejecuta `adb reverse tcp:47110 tcp:47110` y conecta a `127.0.0.1:47110`. | El **receptor** (PC) | PCM 16 bits, 48 kHz, mono, 10 ms |
| **Bluetooth Classic (2)** | SPP/RFCOMM. El teléfono escucha con `listenUsingRfcommWithServiceRecord("MicroPC Studio", UUID SPP)`. | El **receptor** (PC) | IMA ADPCM 4 bits, 48 kHz, mono, 10 ms |

- La app **nunca** abre conexiones salientes ni habla con servidores externos. En USB solo escucha en
  `127.0.0.1:47110` (loopback, inalcanzable desde la red). En Bluetooth solo acepta conexiones de la
  MAC de la PC que el usuario eligió en la app.
- El canal es un **flujo de bytes fiable y ordenado** (TCP o RFCOMM). Sobre él se envían **tramas**.
- `INTERNET` se usa únicamente para el socket de loopback; `usesCleartextTraffic=false` no afecta a
  sockets locales. No hay HTTP, ni cuentas, ni anuncios, ni telemetría.
- UUID SPP: `00001101-0000-1000-8000-00805F9B34FB`. Nombre de servicio: `MicroPC Studio`.
- Puerto TCP por defecto: `47110`.

### 1.1 Descubrimiento

No hay descubrimiento de red. El "descubrimiento" es implícito:

1. El usuario pulsa **CONECTAR POR USB** o **CONECTAR POR BLUETOOTH** (elige la PC emparejada).
2. La app genera un **PIN nuevo de 6 dígitos** y muestra "Esperando conexión…".
3. El receptor del PC se conecta al canal y se identifica con `HELLO`.
4. La app responde `CHALLENGE` con su nombre, versión de Android y capacidades.

En Bluetooth, si un dispositivo distinto de la PC seleccionada intenta conectar, la app cierra su
socket sin hablar protocolo.

---

## 2. Capa de tramas

### 2.1 Cabecera común (14 bytes, little-endian)

| Offset | Tamaño | Campo | Valor / notas |
|---:|---:|---|---|
| 0 | 2 | `magic` | ASCII `"MP"` = `0x4D 0x50` |
| 2 | 1 | `version` | `0x01` |
| 3 | 1 | `type` | tipo de trama (tabla 2.3) |
| 4 | 2 | `flags` | `u16` LE; específico del tipo; `0` si no se usa |
| 6 | 4 | `seq` | `u32` LE; solo significativo en `AUDIO`; `0` en el resto |
| 10 | 4 | `len` | `u32` LE; longitud del payload en bytes; **máx. 8192** |
| 14 | `len` | `payload` | cuerpo específico del tipo |

- Todos los enteros son **little-endian** salvo que se indique lo contrario. Los enteros con signo son
  complemento a dos. `u8/u16/u32/u64/i16`.
- `str16`: `u16 len` + `len` bytes UTF-8 (sin terminador). Límites: nombre/versión 64 bytes,
  mensaje de error 200 bytes, mensaje `AUTH_FAIL` 128 bytes.
- Una trama nunca se parte entre dos escrituras lógicas: cabecera + payload se escriben juntos.
- Reglas del lector:
  - Magic incorrecto → `ERROR 0x0001` y cerrar.
  - `version != 1` → `ERROR 0x0002` y cerrar.
  - `len > 8192` → `ERROR 0x0001` y cerrar.
  - Tipos desconocidos → **ignorar** la trama (compatibilidad futura) y continuar.
  - Fin de stream limpio (EOF) → la sesión termina; el receptor puede reconectar.
- Reglas del escritor: `seq` empieza en 0 por dirección y sesión; solo `AUDIO` lo usa.

### 2.2 Ejemplo de trama

`START` con codec AUTO, frame 10 ms, 48000 Hz, mono, flag `allow fallback`:

```
4D 50 01 06 00 00 00 00 00 00 0B 00 00 00   <- cabecera: MP, v1, tipo 06, flags 0, seq 0, len 11
00 0A 00 80 BB 00 00 01 01 00 00            <- payload START (11 bytes)
```

### 2.3 Tipos de trama

| Tipo | Valor | Dirección | Estado |
|---|---:|---|---|
| `HELLO` | `0x01` | receptor → teléfono | primer mensaje tras conectar |
| `CHALLENGE` | `0x02` | teléfono → receptor | respuesta a `HELLO` |
| `AUTH` | `0x03` | receptor → teléfono | prueba HMAC del receptor |
| `AUTH_OK` | `0x04` | teléfono → receptor | autenticación correcta + prueba del teléfono |
| `AUTH_FAIL` | `0x05` | teléfono → receptor | PIN incorrecto; el teléfono cierra |
| `START` | `0x06` | receptor → teléfono | petición de inicio de stream |
| `CONFIG` | `0x07` | teléfono → receptor | formato real aceptado |
| `AUDIO` | `0x10` | teléfono → receptor | frame de audio |
| `STATS` | `0x11` | teléfono → receptor | telemetría (1 Hz) |
| `PING` | `0x12` | ambos | heartbeat con marca de tiempo |
| `PONG` | `0x13` | ambos | respuesta a `PING` |
| `STOP` | `0x14` | receptor → teléfono | detener stream sin cerrar la sesión |
| `STOPPED` | `0x15` | teléfono → receptor | contadores finales del stream |
| `BYE` | `0x16` | receptor → teléfono | cerrar sesión limpiamente |
| `ERROR` | `0x17` | teléfono → receptor | error recuperable (la sesión puede continuar) |

Cualquier trama del receptor distinta de `START`, `STOP`, `PING`, `PONG`, `BYE`, `ERROR` es un error
de secuencia: el teléfono responde `ERROR 0x0004` y **no** cierra.

---

## 3. Handshake y autenticación

### 3.1 Secuencia

```
receptor                                         teléfono (MicroPC Studio)
   | --------------- HELLO (nombre, versión, máscara de códecs) ------> |
   | <-------------- CHALLENGE (nonce, salt, iteraciones, caps) ------- |
   | --------------- AUTH (HMAC-SHA256, 32 bytes) --------------------> |
   | <-------------- AUTH_OK (HMAC servidor, sessionId) ---------------- |  (o AUTH_FAIL + cierre)
   | --------------- START (códec, rate, frame) ----------------------> |
   | <-------------- CONFIG (formato real) ---------------------------- |
   | <============== AUDIO / STATS / PING (teléfono) ================== |
   | --------------- PING / PONG / STOP ------------------------------> |
```

- El receptor **debe** enviar `HELLO` como primera trama en un plazo de **10 s** desde la conexión.
- El teléfono debe completar la autenticación en **10 s**; si no, cierra.
- `HELLO` con `authMethod != 1` → `ERROR 0x0004` y cierre.

### 3.2 Mensajes

**HELLO** (`0x01`, receptor → teléfono)

| Campo | Tipo | Notas |
|---|---|---|
| `clientName` | `str16` | p. ej. `"MicroPC Receiver"` (≤64 B UTF-8) |
| `clientVersion` | `str16` | p. ej. `"1.0.0"` |
| `authMethod` | `u8` | `1` = PBKDF2-HMAC-SHA256 + HMAC-SHA256 |
| `codecsMask` | `u32` | bits que el receptor acepta: `1` PCM16, `2` PCM24, `4` IMA ADPCM |
| `preferredFrameMs` | `u16` | sugerencia (0 = sin preferencia; la decisión es del teléfono) |
| `reserved` | `u16` | 0 |

**CHALLENGE** (`0x02`, teléfono → receptor)

| Campo | Tipo | Notas |
|---|---|---|
| `nonce` | `u8[16]` | aleatorio (SecureRandom) por conexión |
| `salt` | `u8[16]` | aleatorio por conexión |
| `iterations` | `u32` | 20000 |
| `transport` | `u8` | 1 = USB, 2 = Bluetooth |
| `deviceName` | `str16` | `Build.MANUFACTURER + " " + Build.MODEL` |
| `androidVersion` | `str16` | p. ej. `"Android 14 (API 34)"` |
| `nativeSampleRate` | `u32` | 48000 o 44100 (frecuencia nativa real probada) |
| `maxPcmBits` | `u8` | 16, o 24 solo si el hardware expone captura PCM de 24 bits real |
| `codecsMask` | `u32` | códecs que el teléfono puede ofrecer en esta sesión |
| `maxFrameMs` | `u16` | 40 |
| `reserved` | `u16` | 0 |

**AUTH** (`0x03`, receptor → teléfono): payload de **32 bytes**, sin campos:

```
key           = PBKDF2-HMAC-SHA256(password = PIN_ASCII, salt = challenge.salt, iteraciones = challenge.iterations, dkLen = 32)
receiverProof = HMAC-SHA256(key, "MPS1-AUTH-RECEIVER" || challenge.nonce)      // 32 bytes
```

El PIN (6 dígitos ASCII, sin relleno) **nunca se transmite**. Las etiquetas son ASCII exactas.

**AUTH_OK** (`0x04`, teléfono → receptor), 36 bytes:

| Campo | Tipo | Notas |
|---|---|---|
| `serverProof` | `u8[32]` | `HMAC-SHA256(key, "MPS1-AUTH-SERVER" || challenge.nonce)` |
| `sessionId` | `u32` | entero positivo aleatorio; aparece en `CONFIG` y `STATS` |

El receptor **debe** verificar `serverProof` en tiempo constante antes de aceptar audio.

**AUTH_FAIL** (`0x05`, teléfono → receptor): `u8 code` (1 = PIN incorrecto) + `str16 message`
(español, informativo). El teléfono cierra la conexión inmediatamente después. El receptor debe
mostrar el error y **no** reintentar automáticamente con el mismo PIN más de lo que permita el
contador (ver 3.3).

### 3.3 Intentos, bloqueo y PIN

- La app genera un PIN nuevo de 6 dígitos (`000000`–`999999`, `SecureRandom`) cada vez que se pulsa
  CONECTAR POR USB / BLUETOOTH y entra en escucha.
- Cada `AUTH` incorrecto consume un intento. El contador es **por sesión de escucha**, empieza en 3 y
  es compartido entre reconexiones (un PIN correcto no lo repone; sí lo hace volver a pulsar CONECTAR).
- Tras el 3.er fallo: la app **deja de escuchar**, invalida el PIN, pasa a "Conexión bloqueada" y el
  usuario debe pulsar de nuevo CONECTAR para obtener un PIN nuevo.
- Con intentos restantes, la app sigue escuchando y acepta una nueva conexión con el mismo PIN.

### 3.4 Vectores de referencia

PIN `"123456"`, `salt = 00 01 … 0F`, `nonce = A0 A1 … AF`, 20000 iteraciones:

```
key          = 437dbb1231a338815f7e94db9542b7c5eb954b190b236a5e185740e4f267329d
receiverProof= a0e55dd26dbe214c1668301630e14a0e54c335f5e41764fbfc7d99a0ccb4808b
serverProof  = c81c412fc2e54402b78da3a12c4f1a34b3c844c7f161552c32fe310d51290560
```

Generados y verificados por `MicroPC-Studio/herramientas/vectores.py` y por `AuthTest.kt`.

---

## 4. Inicio de sesión y negociación de formato

### 4.1 START (`0x06`, receptor → teléfono), 11 bytes

| Offset | Tipo | Campo | Notas |
|---:|---|---|---|
| 0 | `u8` | `codec` | 0 AUTO, 1 PCM16, 2 PCM24, 3 IMA ADPCM |
| 1 | `u16` | `frameMs` | 0 = preferencia del teléfono; si no 10, 20 o 40 |
| 3 | `u32` | `sampleRate` | 0 = nativa; si no 48000 o 44100 |
| 7 | `u8` | `channels` | debe ser 1 |
| 8 | `u8` | `flags` | bit0 (`0x01`) = permitir degradar a un formato por defecto si lo pedido no se puede |
| 9 | `u16` | `reserved` | 0 |

### 4.2 Reglas de resolución (algoritmo exacto del teléfono)

Entradas: petición, transporte, `StreamPolicy` (ajustes de la app), capacidades reales (`supportedRates`,
`maxPcmBits`, `codecsMask`).

1. `channels != 1` → `ERROR 0x0005`.
2. Códec base: `AUTO` → por defecto del transporte (USB: PCM16; Bluetooth: IMA ADPCM).
   - `PCM16`: permitido en USB siempre; en Bluetooth solo si el Modo Studio activó "PCM 16 bits por
     Bluetooth" (experimental).
   - `PCM24`: solo USB, solo Modo Studio con "Captura PCM de 24 bits" y solo si `maxPcmBits >= 24`.
   - `IMA_ADPCM`: siempre.
   - Códec desconocido o no permitido: si `flags.bit0` → se usa el códec por defecto; si no → `ERROR 0x0005`.
3. Si el bit del códec elegido no está en `codecsMask` → `ERROR 0x0005`.
4. Frecuencia: `0` → nativa; si está en `supportedRates` → esa; si no y `bit0` → nativa; si no → `ERROR 0x0005`.
5. Frame: `0` → frame por defecto de la política (10 ms; Modo Studio: 10/20/40). Un valor debe ser
   10, 20 o 40 **y** `sampleRate * frameMs` divisible entre 1000; si no y `bit0` → frame por defecto;
   si no → `ERROR 0x0005`.
6. `samplesPerFrame = sampleRate * frameMs / 1000`. Se rechaza (`ERROR 0x0005`) si `< 160` o si
   `payloadBytes > 8000`.
7. `bitsPerSample` = 24 para PCM24, 16 para PCM16 y ADPCM.

### 4.3 CONFIG (`0x07`, teléfono → receptor), 25 bytes

| Offset | Tipo | Campo | Notas |
|---:|---|---|---|
| 0 | `u32` | `sessionId` | el mismo de `AUTH_OK` |
| 4 | `u8` | `codec` | 1 PCM16, 2 PCM24, 3 IMA ADPCM (nunca 0) |
| 5 | `u32` | `sampleRate` | Hz reales |
| 9 | `u8` | `channels` | 1 |
| 10 | `u8` | `bitsPerSample` | 16 o 24 (en ADPCM, 16 = ancho de la señal decodificada) |
| 11 | `u16` | `frameMs` | 10, 20 o 40 |
| 13 | `u16` | `samplesPerFrame` | p. ej. 480, 960, 1920 (48 kHz) o 441, 882, 1764 (44.1 kHz) |
| 15 | `u16` | `payloadBytes` | tamaño del payload codificado **sin** los 8 B de timestamp |
| 17 | `u32` | `bitrateBps` | `payloadBytes * 8 * 1000 / frameMs` (solo el audio codificado) |
| 21 | `u8` | `transport` | 1 USB, 2 Bluetooth |
| 22 | `u8` | `flags` | bit0 (`0x01`) UNSOLICITED, bit1 (`0x02`) PCM24_EXPERIMENTAL |
| 23 | `u16` | `reserved` | 0 |

Ejemplo PCM16 48 kHz 10 ms, `sessionId=0x11223344`, USB:
`44 33 22 11 | 01 | 80 BB 00 00 | 01 | 10 | 0A 00 | E0 01 | C0 03 | 00 B8 0B 00 | 01 | 00 | 00 00`.

Tamaños de payload codificado (`payloadBytes`):

| samplesPerFrame | PCM16 | PCM24 | IMA ADPCM |
|---:|---:|---:|---:|
| 480 (10 ms @48k) | 960 | 1440 | 244 |
| 960 (20 ms @48k) | 1920 | 2880 | 484 |
| 1920 (40 ms @48k) | 3840 | 5760 | 964 |
| 441 (10 ms @44.1k) | 882 | 1323 | 224 |
| 882 (20 ms @44.1k) | 1764 | 2646 | 444 |
| 1764 (40 ms @44.1k) | 3528 | 5292 | 884 |

Fórmula ADPCM: `4 + samplesPerFrame / 2` (4 B de cabecera + un nibble por muestra menos la primera;
el último nibble de un número impar de nibbles se rellena con 0 en el nibble alto).

### 4.4 Inicio iniciado por el teléfono (UNSOLICITED)

- Si el usuario pulsó **ACTIVAR MICRÓFONO** antes de que el receptor se conectara, justo después de
  `AUTH_OK` el teléfono inicia el stream con una petición por defecto (`codec=AUTO`, `frameMs=0`,
  `sampleRate=0`) y envía `CONFIG` con `flags bit0 = 1`. El receptor **debe** aceptar `CONFIG` y
  `AUDIO` sin haber enviado `START`.
- Si el usuario pulsa ACTIVAR con una sesión ya autenticada, el teléfono hace lo mismo en ese momento.
- Si el receptor envía `START` mientras ya hay stream, el teléfono **no** reinicia nada: reenvía el
  mismo `CONFIG` (idempotente) y continúa con la misma numeración de `AUDIO`. Esto hace segura la
  carrera entre "receptor envía START" y "teléfono armado inicia".

---

## 5. Audio

### 5.1 Trama AUDIO (`0x10`, teléfono → receptor)

- Cabecera: `type=0x10`, `flags=0`, `seq` = número de frame, `len = 8 + payloadBytes`.
- Payload: `u64 timestampUs` (LE) + `payloadBytes` de audio codificado.

`timestampUs` es el instante de **captura** de la primera muestra del frame, en microsegundos, relativo
a la primera muestra capturada del stream (primer frame = 0). No es reloj de pared. La diferencia entre
frames consecutivos ronda `frameMs * 1000`, con la deriva propia del reloj de audio del teléfono.

`seq` empieza en 0 en cada stream (incluido tras `STOP` → nuevo `START`) y se incrementa **por cada
frame capturado**, incluso si se descarta por cola llena. Por tanto, un salto en `seq` indica frames
perdidos: el receptor debe contar el hueco y, si quiere, ocultarlo (por ejemplo, insertando silencio).
La app tiene una cola de 64 frames entre captura y envío; si se llena, descarta el frame nuevo y lo
cuenta en `framesDropped`.

### 5.2 PCM 16 bits (`codec=1`)

`payloadBytes = samplesPerFrame * 2`. Muestras `i16` little-endian, mono, sin comprimir, tal como las
entrega `AudioRecord` (con la ganancia software aplicada si el usuario la activó en Modo Studio).
Es el códec por defecto en USB: calidad máxima, sin pérdidas.

### 5.3 PCM 24 bits (`codec=2`, experimental)

`payloadBytes = samplesPerFrame * 3`. Muestras `i24` **empaquetadas** little-endian (3 bytes por
muestra, complemento a dos). Solo se ofrece si el teléfono expone de verdad
`ENCODING_PCM_24BIT_PACKED` y el usuario lo activa en Modo Studio; nunca se convierte PCM16 a 24 bits.
El receptor puede convertirlo a `i32` con extensión de signo y luego a PCM16 si lo necesita.

### 5.4 IMA ADPCM (`codec=3`)

Variante Microsoft IMA ADPCM, 4 bits por muestra, **con estado de índice de paso entre frames**.
Cada frame es un bloque independiente de `4 + samplesPerFrame/2` bytes:

| Offset | Tipo | Campo |
|---:|---|---|
| 0 | `i16` | `predictor` = primera muestra PCM16 del bloque, sin codificar |
| 2 | `u8` | `stepIndex` (0..88) con el que se codificó el bloque |
| 3 | `u8` | `reserved` = 0 |
| 4… | nibbles | un nibble por cada muestra restante (`samplesPerFrame - 1`) |

Empaquetado de nibbles: **nibble bajo primero**. El nibble `k` (0 = segunda muestra del bloque) va en
`byte[4 + k/2]`: si `k` es par, en los 4 bits bajos; si es impar, en los 4 bits altos. Si el número de
nibbles es impar, el nibble alto del último byte es 0.

Estado: el codificador mantiene `stepIndex` entre bloques (empieza en 0 al inicio del stream). El
`predictor` **no** se arrastra: cada bloque envía el suyo en la cabecera. El decodificador debe
inicializar `predictor = header.predictor` e `index = header.stepIndex` en cada bloque y conservar
`index` solo si va a re-codificar; para decodificar cada bloque basta la cabecera.

Tablas (idénticas a las de `protocol/Codecs.kt` y `MicroPC_Receiver.py`):

```
INDEX_TABLE = [-1,-1,-1,-1, 2, 4, 6, 8, -1,-1,-1,-1, 2, 4, 6, 8]   // indexado por (nibble & 7)

STEP_TABLE = [
    7, 8, 9, 10, 11, 12, 13, 14, 16, 17, 19, 21, 23, 25, 28, 31,
    34, 37, 41, 45, 50, 55, 60, 66, 73, 80, 88, 97, 107, 118, 130, 143,
    157, 173, 190, 209, 230, 253, 279, 307, 337, 371, 408, 449, 494, 544, 598, 658,
    724, 796, 876, 963, 1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066, 2272, 2499, 2749, 3024,
    3327, 3660, 4026, 4428, 4871, 5358, 5894, 6484, 7132, 7845, 8630, 9493, 10442, 11487, 12635, 13899,
    15289, 16818, 18500, 20350, 22385, 24623, 27086, 29794, 32767
]
```

Decodificador (por nibble `n` = `code & 0x0F`):

```
step  = STEP_TABLE[index]
diffq = step >> 3
if n & 4: diffq += step
if n & 2: diffq += step >> 1
if n & 1: diffq += step >> 2
predictor = (n & 8) ? predictor - diffq : predictor + diffq
predictor = clamp(predictor, -32768, 32767)
index     = clamp(index + INDEX_TABLE[n & 7], 0, 88)
```

Codificador canónico (idéntico al de la app; los empates usan `>=`):

```
step = STEP_TABLE[index]; diff = sample - predictor; n = 0
if diff < 0: n = 8; diff = -diff
d = diff
if d >= step:        n |= 4; d -= step
if d >= (step >> 1): n |= 2; d -= step >> 1
if d >= (step >> 2): n |= 1
// después: diffq y predictor exactamente como el decodificador; index = clamp(index + INDEX_TABLE[n & 7], 0, 88)
```

Vectores de referencia (`herramientas/vectores.py`): seno de 440 Hz, amplitud 0.5, 48 kHz, 480 muestras
por bloque, `stepIndex` inicial 0.

```
Bloque 1: cabecera (primeros 24 B): 00000000777777770311101111111001010898a9bbcddbbb
          stepIndex tras el bloque = 48
          primeras 8 muestras decodificadas = [0, 11, 41, 104, 240, 533, 1164, 2521]
          SNR = 29.11 dB (el primer bloque arranca con predictor 0)
Bloque 2 (continúa la fase, stepIndex inicial 48):
          cabecera (primeros 12 B): 9e253000bcbccbaccbbbcbbb
          SNR = 46.68 dB
```

Rendimiento medido de extremo a extremo con el receptor Python y el simulador: **45.43 dB** de SNR
frente al seno ideal (48 kHz, 10 ms, 6 s). Presupuesto: 244 B/frame = 195.2 kbps a 10 ms, frente a
768 kbps de PCM16. Es el códec por defecto en Bluetooth Classic.

---

## 6. Telemetría, heartbeat y control

### 6.1 STATS (`0x11`, teléfono → receptor), 36 bytes, cada 1 s

| Offset | Tipo | Campo |
|---:|---|---|
| 0 | `u32` | `sessionId` |
| 4 | `u32` | `framesCaptured` |
| 8 | `u32` | `framesSent` |
| 12 | `u32` | `framesDropped` |
| 16 | `u64` | `bytesSent` (bytes de tramas AUDIO completas, con cabecera) |
| 24 | `i16` | `levelDbfs * 100` (truncado; rango -12000..0; -12000 = silencio) |
| 26 | `i16` | `peakDbfs * 100` |
| 28 | `u16` | `flags` |
| 30 | `u16` | `queueMs` = frames en cola × `frameMs` |
| 32 | `u32` | `uptimeMs` desde el inicio del stream |

`flags`: `0x0001` CLIPPING (pico ≥ 0 dBFS), `0x0002` SILENCE (silencio digital o nivel < umbral),
`0x0004` GAIN_ACTIVE (ganancia software > 0 dB), `0x0008` STREAM_ACTIVE. `levelDbfs = 20*log10(rms/32768)`.
Sin stream activo, todos los contadores son 0 y `flags` no tiene STREAM_ACTIVE.

### 6.2 PING (`0x12`) y PONG (`0x13`)

- `PING`: `u32 id` + `u64 timeUs` = **12 bytes**. `timeUs` es el reloj monotónico del emisor
  (`System.nanoTime()/1000` en Android; cualquier reloj monótono en µs en el receptor).
- `PONG`: `u32 id` + `u64 echoTimeUs` (el `timeUs` recibido) + `u64 responderTimeUs` = **20 bytes**.
- El teléfono envía `PING` cada **2 s** (id incremental) y responde `PONG` a cada `PING` del receptor.
- El receptor **debe** enviar `PING` al menos cada **2 s** (y responder `PONG` a los del teléfono). La
  app usa el RTT (`ahora - echoTimeUs`) para estimar la latencia mostrada en la UI; la sesión no se
  cierra por RTT alto, solo por silencio total.

### 6.3 STOP (`0x14`) y STOPPED (`0x15`)

- `STOP` (receptor → teléfono): payload vacío. Detiene captura y envío, **no** cierra la sesión.
  Responde `STOPPED` (`u32 framesCaptured`, `u32 framesSent`, `u32 framesDropped`, 12 bytes). Si no
  había stream, responde `STOPPED` con ceros. Tras `STOPPED` se puede enviar otro `START`.
- El teléfono también puede detener la captura por su cuenta (el usuario pulsa DETENER): en ese caso
  cierra la sesión (el socket), no envía `STOPPED`.

### 6.4 BYE (`0x16`)

`BYE` (receptor → teléfono), payload vacío: fin ordenado. El teléfono detiene el stream, cierra el
socket y vuelve a "Esperando reconexión" conservando el mismo PIN. El receptor puede reconectar cuando
quiera (el emisor de referencia reintenta cada 1 s).

### 6.5 ERROR (`0x17`)

`u16 code` + `str16 message` (≤200 B UTF-8). El teléfono lo envía ante una trama inválida o una
petición imposible; la sesión **sigue abierta** salvo que el error sea de framing (magic/versión/len),
en cuyo caso cierra después de enviarlo. Códigos:

| Código | Nombre | Significado |
|---:|---|---|
| `0x0001` | BAD_FRAME | trama mal formada, magic o longitud inválidos, string truncado |
| `0x0002` | BAD_VERSION | versión de protocolo distinta de 1 |
| `0x0003` | NOT_AUTHENTICATED | (reservado) mensaje que requiere autenticación |
| `0x0004` | INVALID_STATE | mensaje fuera de secuencia (p. ej. HELLO tras autenticar) |
| `0x0005` | UNSUPPORTED_CODEC | códec/frecuencia/frame/canales no disponibles |
| `0x0006` | AUDIO_INIT_FAILED | AudioRecord no pudo iniciarse con ese formato |
| `0x0007` | AUTH_FAILED | (reservado; se usa AUTH_FAIL) |
| `0x0008` | TIMEOUT | (reservado) |
| `0x0009` | INTERNAL | error interno del teléfono |

---

## 7. Temporizadores y reconexión

| Parámetro | Valor | Quién |
|---|---:|---|
| Conexión → `HELLO` válido | 10 s | teléfono (watchdog propio, también en RFCOMM) |
| Handshake completo (hasta `AUTH_OK`) | 10 s | teléfono |
| Silencio máximo del receptor con sesión autenticada | 6 s | teléfono: cierra y vuelve a escuchar |
| `STATS` | cada 1 s | teléfono |
| `PING` | cada 2 s | ambos |
| Timeout de lectura TCP | 6000 ms | teléfono (además del watchdog) |
| Reintento del receptor | 1 s | receptor de referencia |
| Intentos de PIN | 3 por sesión de escucha | teléfono |

- Cualquier trama recibida del receptor reinicia el contador de silencio.
- Al perder una conexión ya autenticada, el teléfono vuelve a `LISTENING` ("Esperando reconexión") con
  el mismo PIN y sigue aceptando conexiones; el receptor puede reconectar y repetir el handshake.
- Tras `AUTH_FAIL` no se cierra la escucha salvo que se agoten los intentos (ver 3.3).
- En RFCOMM no existe timeout de lectura de socket: el watchdog del teléfono (hilo cada 250 ms) aplica
  los mismos 10 s / 6 s.

---

## 8. Requisitos del receptor (lista de verificación)

1. Conectar: USB → `adb reverse tcp:47110 tcp:47110` y `connect(127.0.0.1:47110)`; BT → socket RFCOMM
   a la MAC del teléfono (el canal lo asigna el SDP del servicio `MicroPC Studio`; ver limitaciones).
2. Enviar `HELLO`; leer `CHALLENGE`; derivar la clave PBKDF2 con el PIN indicado por el usuario.
3. Enviar `AUTH` (32 B); leer `AUTH_OK`, verificar `serverProof`; guardar `sessionId`. Si llega
   `AUTH_FAIL`: informar y salir (código 2 en la referencia), sin reconectar en bucle.
4. Enviar `START` (AUTO, frame 0, rate 0, mono, flags `0x01`) **o** aceptar `CONFIG` UNSOLICITED.
5. Al recibir `CONFIG`: validar `sessionId`, reservar el búfer del formato; aceptar solo
   `codec ∈ {1,2,3}`, `channels=1`, `payloadBytes` coherente con `samplesPerFrame` y el códec.
6. Leer tramas en bucle:
   - `AUDIO`: payload ≥ 8 + `payloadBytes`; decodificar y reproducir/guardar.
   - `STATS`: actualizar UI; `PING`: responder `PONG`; `ERROR`: registrar.
   - Ignorar tipos desconocidos.
7. Mientras la sesión esté viva, enviar `PING` cada ≤ 2 s. Si no se envía nada durante 6 s, el
   teléfono cortará (comportamiento esperado).
8. Al terminar: enviar `STOP` (opcional, para obtener `STOPPED`), luego `BYE` y cerrar. Si el socket se
   corta, reintentar la conexión tras ~1 s (mismo PIN si la app sigue escuchando).
9. Para audio "en vivo" hacia otras apps (Discord, OBS, Zoom) usar el bucle de reproducción hacia un
   dispositivo de salida virtual (p. ej. VB-Audio Virtual Cable); el protocolo no cambia.

---

## 9. Ejemplo completo de sesión (resumen de bytes)

```
R->T  HELLO      seq=0 len=34  "MicroPC Receiver" "1.0.0" auth=1 mask=0x7 framePref=0
T->R  CHALLENGE  seq=0 len=…   nonce salt iter=20000 transport=1 "Infinix Hot 40 Pro" "Android 14 (API 34)"
                               native=48000 maxBits=16 mask=0x5 maxFrame=40
R->T  AUTH       seq=0 len=32  HMAC(PBKDF2(pin, salt), "MPS1-AUTH-RECEIVER"||nonce)
T->R  AUTH_OK    seq=0 len=36  serverProof[32] sessionId
R->T  START      seq=0 len=11  00 0A 00 80 BB 00 00 01 01 00 00
T->R  CONFIG     seq=0 len=25  44 33 22 11 01 80 BB 00 00 01 10 0A 00 E0 01 C0 03 00 B8 0B 00 01 00 00 00
T->R  AUDIO      seq=0 len=968  timestampUs=0 + 480 muestras i16
T->R  AUDIO      seq=1 len=968  timestampUs=10000 + …
T->R  PING       seq=0 len=12  id=1 timeUs=…
T->R  STATS      seq=0 len=36  …
R->T  PONG       seq=0 len=20  id=1 echo=… responder=…
R->T  STOP       seq=0 len=0
T->R  STOPPED    seq=0 len=12  captured sent dropped
R->T  BYE        seq=0 len=0
```

---

## 10. Compatibilidad y cambios

- `version` solo cambia ante cambios incompatibles. Añadir tipos de trama nuevos o bits de `flags`
  nuevos es compatible: los receptores deben ignorar lo que no conozcan.
- `codec=0` (AUTO) solo es válido en `START`; `CONFIG` y `AUDIO` siempre usan 1, 2 o 3.
- No se debe asumir que PCM24 está disponible: comprobar `challenge.maxPcmBits` y el bit `2` de
  `codecsMask`, y el flag `0x02` de `CONFIG`.
- No se debe asumir PCM16 por Bluetooth: por defecto el teléfono ofrece ADPCM; PCM16 por BT solo con
  la opción experimental activada por el usuario.
- La app tolera reconexiones y `START` duplicados; un receptor puede reconectar tras `BYE` o tras un
  corte sin volver a pulsar nada en el teléfono mientras siga en "Esperando reconexión".
