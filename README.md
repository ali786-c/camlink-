# CamLink

Android phone as a webcam for Windows 11. Independent system, no OBS.

- **Android app** (`android/`): Kotlin + CameraX, hardware H.264, TCP stream on port 19377, QR pairing, mDNS `_camlink._tcp`
- **Windows app** (`windows/`): C# .NET 8 WPF + C++/WinRT `IMFVirtualCamera`, camera appears as "CamLink Camera" in Zoom, Meet, Teams
- **Protocol**: framed TCP, `[4-byte LE length][1-byte type][payload]`, MsgAuth 0x03, MsgVideo 0x01, MsgControl 0x02, MsgPing 0x06. See `android/verify/README.md` and the architecture doc in the project files.

## Build the APK (GitHub Actions)

Push to `main` and the workflow in `.github/workflows/build-apk.yml` builds the debug APK and uploads it as artifact `CamLink-debug-apk`.

Or in Android Studio: open `android/`, run `:app:assembleDebug`.

## Build the Windows app (Windows 11, VS2022)

```
msbuild windows\CamLink.sln /p:Configuration=Release /p:Platform=x64
```

Then compile `windows/installer/camlink.iss` with Inno Setup 6. See `windows/README.md`.

## Status

Code complete, protocol verified with a Python Windows-client simulation 6/6 passed. Live phone + Windows 11 Zoom/Meet test still pending.
