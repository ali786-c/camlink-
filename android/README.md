# CamLink Android - phone camera as a Windows 11 webcam

Independent system, Windows 11 only, no OBS, no third-party streaming SDK.
Only AndroidX (CameraX, Compose) + Android stdlib (`org.json`, `MediaCodec`).

## What it does

- CameraX preview + frame capture, front/back switch, flash, tap-to-focus, pinch zoom
- Hardware H.264 encode (`MediaCodec`, `video/avc`, NV12) at 480p / 720p / 1080p, 30 fps
- TCP server on port **19377** streaming raw H.264 Annex B
  (SPS/PPS first, then frames, SPS/PPS re-sent before every keyframe)
- Control channel on the **same port 19377**: client sends `CTRL <token>`
  then one JSON object per line (`keyframe`, `switch_camera`, `flash`,
  `zoom`, `resolution`, `bitrate`, `ping`) and gets one JSON reply per line
- QR pairing screen: QR encodes `camlink://IP:19377?token=xxxxxxxx`
  (pure-Kotlin QR generator, no ZXing), plus mDNS `_camlink._tcp`
- Foreground service so the stream keeps running in the background;
  keep-screen-on toggle in the UI

## Project

- Language: Kotlin, Jetpack Compose, CameraX 1.4.2
- min SDK 26 (Android 8.0), target SDK 34, compile SDK 36
- AGP 8.7.3, Gradle 8.9, Kotlin 2.0.21
- Package: `com.zedgehost.camlink`

### Layout

```
app/src/main/java/com/zedgehost/camlink/
  MainActivity.kt            - permission gate + Compose host
  CamLinkEngine.kt           - owns the pipeline (camera -> encoder -> server),
                               LifecycleOwner so CameraX survives backgrounding
  camera/CameraController.kt - CameraX bind, switch/flash/zoom/focus/resolution
  camera/YuvConverter.kt     - YUV_420_888 -> NV12
  encode/H264Encoder.kt      - MediaCodec H.264, AVCC -> Annex B
  stream/StreamServer.kt     - TCP 19377, video/control multiplex
  stream/ControlCommand.kt   - JSON command parsing (org.json)
  discovery/Pairing.kt       - token, local IP, pairing string
  discovery/MdnsAdvertiser.kt- NsdManager _camlink._tcp
  qr/QrCode.kt               - pure-Kotlin QR encoder (byte mode, level M)
  qr/QrBitmap.kt             - QR -> Bitmap
  service/StreamService.kt   - foreground service (camera|connectedDevice)
  ui/CamLinkViewModel.kt     - UI actions, QR bitmap, copy pairing string
  ui/CamLinkScreen.kt        - preview, controls, QR pairing card
```

## Permissions

- `CAMERA` - runtime, asked on first launch
- `INTERNET`, `ACCESS_NETWORK_STATE`, `ACCESS_WIFI_STATE` - TCP server
- `CHANGE_WIFI_MULTICAST_STATE` - mDNS
- `FOREGROUND_SERVICE` + `FOREGROUND_SERVICE_CAMERA` / `CONNECTED_DEVICE`
- `POST_NOTIFICATIONS` (Android 13+) - foreground-service notification
- `WAKE_LOCK` - keep streaming with the screen off

## Build the APK

Prerequisites: Android SDK with platform 36 + build-tools 36, JDK 17+.

```bash
cd android
# First run only: point Gradle at your SDK
echo "sdk.dir=$ANDROID_HOME" > local.properties   # e.g. /home/hatch/android-sdk

./gradlew :app:assembleDebug
# APK: app/build/outputs/apk/debug/app-debug.apk

./gradlew :app:testDebugUnitTest   # unit tests: QR encoder, control JSON, AVCC->Annex B
```

Install on the phone:

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

## Test the stream (no Windows app needed)

1. Open CamLink on the phone, allow the camera, tap **Start streaming**.
2. Note the IP on the pairing card (or scan the QR).
3. On the same Wi-Fi network, from a PC:

```bash
# ffplay (FFmpeg must be installed) - plays the raw Annex B stream live
ffplay tcp://192.168.1.5:19377

# or VLC: Media > Open Network Stream > tcp://192.168.1.5:19377
# or ffprobe to confirm the codec:
ffprobe tcp://192.168.1.5:19377
```

4. Test the control channel (token is shown on the pairing card):

```bash
# JSON commands, one per line, after the CTRL handshake:
printf 'CTRL abcd1234\n{"type":"keyframe"}\n{"type":"switch_camera","front":true}\n{"type":"ping"}\n' \
  | nc 192.168.1.5 19377
# Expected replies: {"type":"ok","command":"keyframe"} ... {"type":"pong"}
```

5. Test in the app: switch camera, flash, pinch-zoom, tap-to-focus,
   change 720p -> 1080p while streaming (encoder + camera restart, the
   Windows client gets a fresh SPS/PPS + keyframe).

## Protocol (CamLink Local Protocol v1)

- Transport: TCP, port 19377, local network only, no cloud, no TLS
- Video: H.264 Annex B, `00 00 00 01` start codes, SPS/PPS on connect
  and before every keyframe, IDR every 2 s or on demand
- Control: `CTRL <token>` then JSON lines, replies are JSON lines
- Discovery: mDNS `_camlink._tcp`, TXT `token`, `version=1`
- QR: `camlink://IP:19377?token=xxxxxxxx`

## Verification status (5 Dec 2026)

- Full source compiles clean with kotlinc 2.0.20 against the real
  CameraX 1.4.2 / Compose 1.7.6 / lifecycle 2.6.2 artifacts: 0 errors.
- Unit tests: 9/9 pass (`QrCodeTest`, `ControlCommandTest` - QR structure,
  control JSON parsing, AVCC -> Annex B conversion).
- QR encoder independently verified: ZXing decodes the generated QR back
  to the exact pairing string (versions 1 and 3).
- Gradle build in this VM is BLOCKED: the Gradle daemon starts and
  listens but the client never receives its first reply ("The first result
  from the daemon was empty"). Reproduced on Gradle 8.9, 8.11.1 and 9.3.1,
  including on a trivial empty project, so it is a VM issue, not this
  project. Build the APK in Android Studio or on a machine where Gradle
  works: `./gradlew :app:assembleDebug`.
- Live socket test of the TCP server in this VM was INCONCLUSIVE: a silent
  video client was not registered within 3 s (count stayed 0), and the
  follow-up diagnostic run was stopped by an approval timeout, so the
  root cause (VM socket behaviour vs. real bug) is NOT yet established.
  On-device test (phone + `ffplay tcp://PHONE_IP:19377`) is still required
  before calling the stream path proven. Watch logcat for
  "Client connected" / "First line" / "Video client registered" lines.

## Known limits (v1)

- Video only - phone mic audio (Opus) is Phase 2, not in this build
- Wi-Fi only - USB mode is Phase 2
- Windows 11 only by design (IMFVirtualCamera on the PC side)
- Video clients that send no token (ffplay/VLC) are accepted; control
  clients must present the pairing token
