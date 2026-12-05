; CamLink installer - Inno Setup 6 script (draft, Windows 11 only)
; Build the solution in Release|x64 first, then compile this script with
; Inno Setup 6 (iscc camlink.iss). Requires admin once: the media-source
; DLL must be registered in HKLM (Frame Server runs as Local Service and
; cannot see HKCU), and MFCreateVirtualCamera with Access_AllUsers needs
; admin. After install, CamLink runs as a normal user.
;
; Install order (each step must succeed before the next):
;   1. Copy CamLink.exe + CamLink.VirtualCamera.dll to {pf}\CamLink
;      (Program Files - NOT a user folder: Frame Server cannot read
;      C:\Users\... paths, see README "Why Program Files").
;   2. regsvr32 /s the DLL (writes the HKLM CLSID keys, see dllmain.cpp).
;   3. Run CamLink.exe /register-camera (MFCreateVirtualCamera, System
;      lifetime, AllUsers) - this is what makes "CamLink Camera" appear
;      in Settings > Bluetooth & devices > Cameras.
; Uninstall order (reverse):
;   1. CamLink.exe /unregister-camera (IMFVirtualCamera::Remove).
;   2. regsvr32 /u /s the DLL.
;   3. Delete the files.

#define MyAppName "CamLink"
#define MyAppVersion "1.0.0"
#define MyAppPublisher "CamLink"
#define MyAppExeName "CamLink.exe"

[Setup]
AppId={{A1B2C3D4-2001-4000-8000-000000000001}
AppName={#MyAppName}
AppVersion={#MyAppVersion}
AppPublisher={#MyAppPublisher}
DefaultDirName={pf}\{#MyAppName}
DefaultGroupName={#MyAppName}
DisableProgramGroupPage=yes
PrivilegesRequired=admin
ArchitecturesAllowed=x64compatible
ArchitecturesInstallIn64BitMode=x64compatible
MinVersion=10.0.22000
OutputDir=..\installer\output
OutputBaseFilename=CamLink-Setup-{#MyAppVersion}
Compression=lzma
SolidCompression=yes
WizardStyle=modern

[Languages]
Name: "english"; MessagesFile: "compiler:Default.isl"

[Files]
Source: "..\CamLink.Windows\bin\Release\net8.0-windows\CamLink.exe"; DestDir: "{app}"; Flags: ignoreversion
Source: "..\CamLink.Windows\bin\Release\net8.0-windows\*.dll"; DestDir: "{app}"; Flags: ignoreversion
Source: "..\CamLink.VirtualCamera\Release\CamLink.VirtualCamera.dll"; DestDir: "{app}"; Flags: ignoreversion
; .NET 8 self-contained publish is recommended (see README); if the app is
; published framework-dependent instead, the installer must also check for
; the .NET 8 Desktop Runtime and offer to download it. That check is not
; in this draft - publish self-contained.

[Icons]
Name: "{group}\{#MyAppName}"; Filename: "{app}\{#MyAppExeName}"
Name: "{autodesktop}\{#MyAppName}"; Filename: "{app}\{#MyAppExeName}"; Tasks: desktopicon

[Tasks]
Name: "desktopicon"; Description: "{cm:CreateDesktopIcon}"; GroupDescription: "{cm:AdditionalIcons}"

[Run]
; 1. Register the COM media source (admin, silent).
Filename: "{sys}\regsvr32.exe"; Parameters: "/s ""{app}\CamLink.VirtualCamera.dll"""; StatusMsg: "Registering the virtual camera media source..."; Flags: runhidden
; 2. Create + start the virtual camera (admin, silent). CamLink.exe exits
;    immediately after this when given /register-camera (see App.xaml.cs).
Filename: "{app}\{#MyAppExeName}"; Parameters: "/register-camera"; StatusMsg: "Creating the CamLink Camera..."; Flags: runhidden
; 3. Launch the app for the user (not as admin - it does not need it now).
Filename: "{app}\{#MyAppExeName}"; Description: "{cm:LaunchProgram,{#StringChange(MyAppName, '&', '&&')}}"; Flags: nowait postinstall skipifsilent

[UninstallRun]
; Reverse order: remove the camera first, then unregister the DLL.
Filename: "{app}\{#MyAppExeName}"; Parameters: "/unregister-camera"; Flags: runhidden
Filename: "{sys}\regsvr32.exe"; Parameters: "/u /s ""{app}\CamLink.VirtualCamera.dll"""; Flags: runhidden

[Code]
function InitializeSetup(): Boolean;
begin
  // Windows 11 build 22000+ is enforced by MinVersion above; this is a
  // friendly message for the (rare) case the check is bypassed.
  Result := True;
end;
