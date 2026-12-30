#define MyAppName "MicroPC Studio"
#define MyAppVersion "0.1.0"
#define MyAppPublisher "MicroPC Studio"
#define MyAppExeName "MicroPC_Studio.exe"

[Setup]
AppId={{C6D5F3A2-4B91-4E5C-9F6A-4A0B2E7D3108}
AppName={#MyAppName}
AppVersion={#MyAppVersion}
AppPublisher={#MyAppPublisher}
DefaultDirName={localappdata}\Programs\MicroPC Studio
DefaultGroupName=MicroPC Studio
DisableProgramGroupPage=yes
PrivilegesRequired=lowest
ArchitecturesAllowed=x64compatible
ArchitecturesInstallIn64BitMode=x64
OutputDir=..\..\artifacts
OutputBaseFilename=MicroPC_Studio_Setup
Compression=lzma2
SolidCompression=yes
WizardStyle=modern
UninstallDisplayIcon={app}\{#MyAppExeName}
SetupLogging=yes
CloseApplications=force
RestartApplications=no

[Languages]
Name: "spanish"; MessagesFile: "compiler:Languages\Spanish.isl"

[Tasks]
Name: "desktopicon"; Description: "Crear un acceso directo en el escritorio"; GroupDescription: "Accesos directos:"; Flags: unchecked

[Files]
Source: "..\..\artifacts\MicroPC_Studio\*"; DestDir: "{app}"; Flags: ignoreversion recursesubdirs createallsubdirs

[Icons]
Name: "{group}\MicroPC Studio"; Filename: "{app}\{#MyAppExeName}"
Name: "{autodesktop}\MicroPC Studio"; Filename: "{app}\{#MyAppExeName}"; Tasks: desktopicon

[Run]
Filename: "{app}\{#MyAppExeName}"; Description: "Abrir MicroPC Studio"; Flags: postinstall nowait skipifsilent

[UninstallDelete]
Type: filesandordirs; Name: "{localappdata}\MicroPC Studio"
