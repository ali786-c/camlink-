# CamLink for Windows 11 - independent virtual webcam (no OBS)

Use your Android phone's camera as a real Windows 11 webcam. The phone
streams H.264 over local WiFi (TCP port 19377, token auth); this app
decodes it with Media Foundation and exposes it as **"CamLink Camera"**
via the Windows 11 native virtual-camera API (`MFCreateVirtualCamera`).
No OBS, no kernel driver, no driver signing - user-mode only.

Windows shows the camera as "CamLink Camera Windows Virtual Camera"
(the suffix is added by Windows itself, per Microsoft Docs).

## Layout

```
windows/
  CamLink.sln                        Visual Studio solution (x64 only)
  CamLink.Windows/                   C# .NET 8 WPF app (UI + receiver + decoder)
    CamLink.Windows.csproj
    App.xaml(.cs)                    MFStartup/Shutdown + /register-camera hooks
    MainWindow.xaml(.cs)             device list, connect, preview, controls
    Models/PhoneDevice.cs            device + VideoSettings presets
    Protocol/CamLinkProtocol.cs      wire framing + JSON control messages
    Services/
      DiscoveryService.cs            mDNS _camlink._tcp + manual/QR entry
      PhoneClient.cs                 TCP 19377, token auth, jitter buffer, auto-reconnect
      H264Decoder.cs                 MF H.264 MFT -> NV12 (verified COM IIDs)
      FrameHub.cs                    shared-memory publisher (Global\CamLinkFrameBuffer)
      PreviewRenderer.cs             NV12 -> BGRA32 software preview
      VirtualCameraManager.cs        P/Invoke to the native DLL
  CamLink.VirtualCamera/             C++ media source DLL (the virtual camera)
    CamLink.VirtualCamera.vcxproj    v143, C++17, SDK 10.0.22621.0+
    dllmain.cpp                      DllRegisterServer (HKLM CLSID keys)
    MediaSource.h/.cpp               IMFActivate + IMFMediaSource + IMFMediaStream
    SharedMemoryReader.h/.cpp        reads the newest NV12 frame
    VirtualCameraRegistrar.h/.cpp    MFCreateVirtualCamera wrapper + exports
  CamLink.Shared/FrameRingBuffer.h   shared-memory layout (single source of truth)
  installer/camlink.iss              Inno Setup 6 script (draft)
```

## How the virtual camera works (read before changing it)

1. `CamLinkVirtualCamera.dll` is a COM DLL. It is **not** loaded by
   CamLink.exe - it is loaded by the Windows **Frame Server** service
   inside Zoom / Chrome / Camera app processes.
2. That is why frames travel through **shared memory**
   (`Global\CamLinkFrameBuffer`, 64-byte header + one NV12 slot, max
   1920x1080). The WPF app publishes decoded frames; the media source
   pulls the newest one whenever a consumer calls `RequestSample`.
   The header's `Sequence` field is a tearing guard (odd = writing).
3. Registration is two steps, both admin-once (the installer does them):
   `regsvr32 CamLinkVirtualCamera.dll` (HKLM CLSID keys) and
   `MFCreateVirtualCamera(SoftwareCameraSource, Lifetime_System,
   Access_AllUsers, "CamLink Camera", "{34DA4ADD-9520-486F-9F9E-5D48E777B654}")`.
   `Lifetime_System` means the camera survives reboots until removed.
4. The DLL **must** live in `C:\Program Files\CamLink\`, not in a user
   folder: Frame Server runs as Local Service / Local System and cannot
   read user-profile paths. This is the #1 cause of "camera shows black"
   in Microsoft's own sample too.

References: Microsoft Learn `MFCreateVirtualCamera`,
`IMFMediaStream::RequestSample` (token via `MFSampleExtension_Token`),
and the Microsoft `Windows-Camera/Samples/VirtualCamera` sample
(activation via `IMFActivate`, HKLM registration, Frame Server loading).
COM interface GUIDs in `H264Decoder.cs` were verified against Wine's
`mfobjects.idl` / `mftransform.idl` (IMFMediaType
`44ae0fa8-ea31-4109-8d2e-4cae4997c555`, IMFSample
`c40a00f2-b93a-4d80-ae8c-5a1c634f58e4`, IMFTransform
`bf94c121-5b05-4e6f-8000-ba598961414d`, plus the corrected
`MF_MT_*` attribute GUIDs).

## Build (on Windows 11)

Requirements: Windows 11 21H2+ (build 22000+), Visual Studio 2022 with
".NET desktop development" + "Desktop development with C++", .NET 8 SDK,
Windows SDK 10.0.22621.0+.

```powershell
# From a Developer PowerShell / Developer Command Prompt:
cd windows
msbuild CamLink.sln /p:Configuration=Release /p:Platform=x64
# or open CamLink.sln in Visual Studio and Build > Build Solution (Release, x64).

# Publish the WPF app self-contained so users need no .NET runtime:
dotnet publish CamLink.Windows\CamLink.Windows.csproj -c Release -r win-x64 --self-contained true -o publish
# Then copy publish\CamLinkVirtualCamera.dll next to publish\CamLink.exe
# (the .csproj already copies it on a normal build).
```

## Install / test

```powershell
# Admin PowerShell, from the build output folder:
regsvr32 CamLinkVirtualCamera.dll
.\CamLink.exe /register-camera        # creates + starts the camera, then exits
```

1. Settings > Bluetooth & devices > Cameras - "CamLink Camera Windows
   Virtual Camera" should be listed.
2. Open the CamLink app on the phone, tap Pair, paste the token into
   CamLink on the PC, pick the phone, Connect. The preview should show
   live video; the virtual camera starts on the first decoded frame.
3. Windows **Camera app** - select CamLink Camera, video should appear.
4. **Zoom** - new meeting > video settings > Camera > CamLink Camera.
5. **Google Meet in Chrome** - meet.google.com > Settings > Video >
   Camera > CamLink Camera. (Chrome reads cameras through Media
   Foundation, so the MF virtual camera is visible there.)
6. Disconnect in CamLink: the camera stops but stays registered; the
   Camera app shows black until you Connect again (by design - see below).

Uninstall:

```powershell
.\CamLink.exe /unregister-camera
regsvr32 /u CamLinkVirtualCamera.dll
# or run the Inno Setup uninstaller, which does both in order.
```

## What is implemented vs. what is still untested

Implemented (full code, no placeholder TODOs in the receiver/decode path):
- mDNS discovery + manual IP / QR (`camlink://IP:19377?token=`) entry
- TCP client: length-prefixed framing, token auth, ping/pong, JSON
  control (switch camera, flash, zoom, resolution), jitter buffer
  (80 ms, bounded, drops stale packets), exponential-backoff
  auto-reconnect, auth-failure does NOT retry forever
- H.264 decode via the inbox MF decoder MFT to NV12, with decoder
  rebuild on resolution change and keyframe request after 60 inputs
  with no output
- Preview (NV12->BGRA32, mirror/flip) + shared-memory publish with
  mirror/flip flags the native source applies to the virtual feed
- Native media source: `IMFActivate`, `IMFMediaSource`,
  `IMFMediaStream`, `IMFMediaTypeHandler`, event queue, token handling
  per the RequestSample contract, NV12 + RGB32 types at 720p30 and
  1080p30, black frames when no phone is connected (never stalls)
- Registration / Start / Stop / Remove via `MFCreateVirtualCamera`
- Inno Setup draft (register DLL, create camera, launch app; reverse
  on uninstall)

NOT yet tested (no Windows 11 machine was available in this Linux
build environment, and `dotnet` is not installed here, so **no build
has been run** - see Build status below):
- Nothing in this folder has been compiled or run. The C# project,
  the C++ DLL, the registration flow, and the Zoom/Meet/Camera-app
  checks all need a real Windows 11 PC with Visual Studio 2022.
- The `CamLink_IsCameraRegistered` check uses `MFEnumDeviceSources`
  (correct, side-effect-free); it has not been run against a live system.

Known limitations (by design, v1):
- Audio: the mic mute toggle sends `audio_mute` to the phone, but
  there is no Opus audio transport on the PC yet (Phase 2). The phone
  may ignore it in v1.
- Resolution: the virtual camera offers 720p30 and 1080p30; the
  consumer picks one when it opens the camera. Changing Quality in
  CamLink while Zoom is already using the camera sends the new size to
  the phone, but Zoom keeps the type it negotiated - re-select the
  camera in Zoom to pick the new size up.
- Latency target is < 180 ms on 5 GHz WiFi; the 80 ms jitter buffer is
  part of that budget. 2.4 GHz will be higher.
- Windows 10 is intentionally NOT supported (no DirectShow fallback).

## Build status (honest)

- `dotnet` is **not installed** in this Linux VM (`dotnet: command not found`),
  so `dotnet build` could not be run. No compile errors were observed
  because no compile was attempted.
- The C++ code cannot be compiled on Linux (Windows SDK headers).
- What WAS checked here: brace/paren balance and cross-file symbol
  consistency (every type, method, and export referenced from C# exists
  in the C++ side and vice versa, GUIDs match across the .csproj,
  registrar, and installer). The first real build must happen on
  Windows 11; expect the usual first-build fixes (SDK paths, the
  C++ project's `OutDir` assumes a solution build - build the .sln,
  not the .vcxproj alone).
```

Exact build command (to run on Windows 11):

```powershell
cd windows
msbuild CamLink.sln /p:Configuration=Release /p:Platform=x64
```

## Troubleshooting

- Camera not in Settings: DLL not registered (`regsvr32` as admin),
  or DLL is in a user folder instead of Program Files.
- Camera listed but black in Zoom: CamLink.exe is not running / phone
  not connected (the source sends black frames then - by design), or
  the shared-memory mapping could not be opened by Frame Server
  (check the mapping's security descriptor in `FrameHub.cs`).
- `0x80070005` (access denied) from Register: run as admin once.
- Preview works but Zoom shows nothing: Zoom was already open when
  the camera was created - restart Zoom so it re-enumerates cameras.
