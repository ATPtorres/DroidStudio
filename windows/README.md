# MicroPC Studio para Windows

Proyecto de escritorio Windows x64 que complementa la aplicación Android del repositorio.

## Estado

Esta carpeta inicia la aplicación WPF en .NET 10. El shell visual es deliberadamente no funcional:
los botones de transporte están deshabilitados hasta que se integren y prueben los transportes y el
motor de audio. No presenta una conexión simulada como si fuera real.

## Arquitectura prevista

- Protocolo: implementación C# compatible con `MICROPC_PROTOCOL.md` v1.
- USB: ADB reverse + TCP loopback `127.0.0.1:47110`.
- Bluetooth: RFCOMM mediante API Bluetooth de Windows; descubrimiento SDP del servicio SPP
  registrado por Android. No se usará un número de canal fijo.
- Audio: NAudio/WASAPI, búfer de reproducción y estadísticas.
- Salida virtual inicial: VB-Audio Virtual Cable instalado explícitamente por el usuario.
  La aplicación enviará PCM a `CABLE Input`; las aplicaciones elegirán `CABLE Output`
  como micrófono. WASAPI por sí solo no crea un endpoint de captura virtual.
- Instalador: se añadirá después de validar el build Windows x64 y la detección de dependencias.

## Compilación

Requiere Windows 10/11 x64 y .NET 10 SDK:

```powershell
dotnet restore .\MicroPC.Studio\MicroPC.Studio.csproj
dotnet build .\MicroPC.Studio\MicroPC.Studio.csproj -c Release -r win-x64
```

Todavía no se declara compatibilidad de integración ni se distribuye un instalador.
