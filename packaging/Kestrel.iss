; Kestrel Windows installer (Inno Setup)
; Per-user install (no admin/UAC prompt): {autopf} resolves to
; %LOCALAPPDATA%\Programs\Kestrel when PrivilegesRequired=lowest.
; Uninstall removes the program only - downloads (Downloads\Kestrel)
; and settings (~\.kestrel) in the user profile are left untouched.

#define MyAppName "Kestrel"
#define MyAppVersion "2.0.0"
#define MyAppExeName "Kestrel.exe"

[Setup]
AppId={{146F0896-41E2-4F20-A71D-4134015E0FC2}
AppName={#MyAppName}
AppVersion={#MyAppVersion}
AppPublisher=Kestrel
LicenseFile=..\LICENSE
MinVersion=10.0
PrivilegesRequired=lowest
DefaultDirName={autopf}\Kestrel
DisableProgramGroupPage=yes
DefaultGroupName=Kestrel
OutputDir=..\output
OutputBaseFilename=Kestrel-Setup
Compression=lzma2
SolidCompression=yes
WizardStyle=modern
ArchitecturesAllowed=x64compatible
ArchitecturesInstallIn64BitMode=x64compatible
UninstallDisplayIcon={app}\{#MyAppExeName}
CloseApplications=yes

[Languages]
Name: "english"; MessagesFile: "compiler:Default.isl"

[Tasks]
Name: "desktopicon"; Description: "{cm:CreateDesktopIcon}"; GroupDescription: "{cm:AdditionalIcons}"; Flags: unchecked

[Files]
Source: "..\dist\Kestrel\*"; DestDir: "{app}"; Flags: ignoreversion recursesubdirs createallsubdirs

[Icons]
Name: "{autoprograms}\Kestrel"; Filename: "{app}\{#MyAppExeName}"
Name: "{autodesktop}\Kestrel"; Filename: "{app}\{#MyAppExeName}"; Tasks: desktopicon

[Run]
Filename: "{app}\{#MyAppExeName}"; Description: "{cm:LaunchProgram,Kestrel}"; Flags: nowait postinstall skipifsilent
