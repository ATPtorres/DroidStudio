# MicroPC Studio para Windows

Aplicación de escritorio Windows x64 que recibe audio de la app Android MicroPC Studio mediante el protocolo compartido MICROPC_PROTOCOL.md v1.

## Estado de implementación

### Implementado en main

- Aplicación WPF .NET 10 x64 con interfaz oscura en español.
- Framing binario v1: magic MP, versión, tipo, flags, secuencia y longitud little-endian.
- Handshake HELLO → CHALLENGE → AUTH → AUTH_OK con PBKDF2-HMAC-SHA256 y verificación HMAC en tiempo constante.
- Transporte USB TCP por 127.0.0.1:47110 y configuración automática de adb reverse.
- Transporte Bluetooth Classic RFCOMM/SPP mediante 32feet.NET (`InTheHand.Net.Bluetooth`), conexión por UUID estándar SPP y resolución del canal mediante SDP (sin canal fijo).
- Selector de transporte en la interfaz y campo para la MAC Bluetooth del teléfono; el mismo handshake, autenticación, control, decodificación y motor de salida se reutiliza para USB y Bluetooth.
- Negociación START / CONFIG, incluyendo CONFIG no solicitado y duplicado idempotente.
- Recepción de AUDIO PCM16, conversión PCM24 a PCM16 y decodificación IMA ADPCM.
- Respuesta a PING y lectura de STATS.
- Reproducción en tiempo real mediante NAudio hacia un dispositivo WaveOut elegido por el usuario. Puede seleccionarse CABLE Input de VB-Audio Virtual Cable.

### Refuerzo incorporado en esta etapa

- Reconexión USB automática cada 1 s tras cortes de cable o socket, conservando el PIN de la sesión de escucha.
- Detección de dispositivos ADB autorizados y rechazo explícito de configuraciones ambiguas con varios dispositivos conectados.
- Cierre ordenado mediante STOP / STOPPED / BYE.
- Detección de saltos en `AUDIO.seq`, contador de frames perdidos y relleno limitado de silencio.
- Latencia estimada como RTT/2 + duración de frame + cola reportada por Android.
- Validación estricta de longitudes, campos reservados, sesión, transporte, bitrate y cabecera IMA ADPCM.
- Proyecto de pruebas de protocolo sin dependencias externas, integrado en GitHub Actions.

### Todavía pendiente de validar

- Compilación y ejecución en Windows 11 real mediante CI.
- Prueba física USB con teléfono Android y PIN real.
- Latencia acústica, estabilidad prolongada y selección de dispositivos en distintas configuraciones de Windows.
- Prueba física Bluetooth RFCOMM entre Windows 11 y el teléfono Android (el código de conexión SDP está incorporado, pero aún no se ha validado con hardware real).
- Instalador Windows x64 por usuario, empaquetado con Inno Setup; no instala controladores ni requiere elevación. La firma de código todavía no está configurada.

No se afirma que el micrófono virtual esté instalado automáticamente. Para que otras aplicaciones reciban el audio, instala VB-Audio Virtual Cable por separado, selecciona CABLE Input como salida en MicroPC Studio y CABLE Output como micrófono en FL Studio, OBS, Discord o CapCut.

## Requisitos para la conexión Bluetooth Classic\n\n1. Windows 11 x64 con adaptador Bluetooth Classic compatible y encendido.\n2. Empareja el Infinix con Windows desde Configuración → Bluetooth y dispositivos.\n3. En MicroPC Studio Android, pulsa CONECTAR POR BLUETOOTH y selecciona este PC; deja la app en espera mostrando el PIN.\n4. En la interfaz Windows, selecciona Bluetooth e introduce la MAC del teléfono (separadores `:` o `-` permitidos).\n5. Introduce el PIN mostrado por Android y pulsa CONECTAR BT. El cliente solicita el servicio SPP estándar por UUID; la biblioteca realiza la resolución SDP y usa el canal RFCOMM anunciado por el teléfono. No introduzcas ni adivines un canal.\n6. Selecciona `CABLE Input` de VB-Audio Virtual Cable para exponer el audio a otras aplicaciones.\n\nSi falla, verifica primero que el emparejamiento de Windows siga activo, que Android esté esperando conexiones Bluetooth y que la MAC corresponda al teléfono. Bluetooth puede ofrecer más latencia y menor estabilidad que USB.\n\n**Estado:** implementación de software incorporada; la conexión real, el audio sostenido y la reconexión todavía requieren prueba en Windows 11 con el teléfono físico.\n\n## Requisitos para la conexión USB

1. Windows 10/11 x64.
2. .NET 10 Runtime si ejecutas una compilación dependiente del framework; el artefacto CI se publica self-contained.
3. Android Platform Tools (adb.exe) instalado y disponible en PATH o en %LOCALAPPDATA%\Android\Sdk\platform-tools.
4. Cable USB de datos, Depuración USB habilitada y autorización RSA concedida al PC.
5. MicroPC Studio abierta en Android y en modo de espera de conexión, mostrando su PIN actual.

La aplicación no necesita privilegios de administrador para arrancar. ADB puede solicitar autorización en el teléfono.

## Compilación

En Windows con .NET 10 SDK:

```powershell
dotnet restore .\windows\MicroPC.Studio\MicroPC.Studio.csproj
dotnet build .\windows\MicroPC.Studio\MicroPC.Studio.csproj -c Release -r win-x64
dotnet publish .\windows\MicroPC.Studio\MicroPC.Studio.csproj -c Release -r win-x64 --self-contained true -p:PublishSingleFile=true -p:IncludeNativeLibrariesForSelfExtract=true
```

GitHub Actions compila en windows-latest, ejecuta las pruebas de protocolo y publica durante 14 días dos artefactos: `MicroPC_Studio-Windows-x64-Portable` y `MicroPC_Studio-Windows-x64-Installer`. El instalador se instala por usuario en `%LOCALAPPDATA%\\Programs\\MicroPC Studio`, crea accesos directos y permite desinstalar desde Configuración de Windows. No incluye VB-Audio Virtual Cable ni instala drivers. La existencia de un instalador compilado no equivale a una prueba en hardware ni a una firma digital.