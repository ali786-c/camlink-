# Protocol-unification verification (5 Dec 2026 fix)

## What was wrong
Android `StreamServer` spoke raw Annex B video + line-delimited JSON
(`{"type":"switch_camera",...}`), while Windows `PhoneClient` speaks
length-prefixed frames (`[4B LE length][1B type][payload]`, `MsgAuth`
0x03, `MsgControl` with `{"cmd":...}`). A Windows auth frame was closed
by Android as an unknown first line, and raw Android H.264 was misread by
Windows as a frame length. The two apps could never connect.

## The fix
- `StreamServer.kt`: sniffs the first 5 bytes for a framed `MsgAuth`
  header (sane length 2..1025, type 0x03) BEFORE any line parsing.
  Framed clients get `MsgAuthOk`/`MsgAuthFailed`, a framed `MsgControl`
  "hello" (`model`, `maxZoom`, `hasFlash`, `width`, `height`, `fps`),
  framed `MsgVideo` Annex B on the same connection, framed `MsgControl`
  replies in the "cmd" shape, `MsgPing` -> `MsgPong`, and
  `MsgKeyframeRequest` -> keyframe + ok reply. Raw silent-video and
  `CTRL`-line modes are kept for ffplay/VLC/back-compat.
- `ControlCommand.kt`: parses BOTH `{"cmd":...}` (Windows canonical) and
  `{"type":...}` (legacy) JSON into the same commands, including the new
  `focus` and `audio_mute` commands, `resolution` with `fps`/`bitrateKbps`,
  and `bitrate` with `bitrateKbps`. Reply helpers exist in both shapes
  (`ok`/`pong`/`error` and `okCmd`/`pongCmd`/`errorCmd`/`helloCmd`).
- `CamLinkEngine.kt`: handles `Focus` (normalised -> view pixels) and
  `AudioMute` (acked; no mic transport in v1), applies `bitrateKbps` from
  a resolution command, and supplies the real hello
  (`Build.MODEL`, live `maxZoomRatio`, `hasFlashUnit()`).
- `CameraController.kt`: added `hasFlashUnit()` and
  `focusNormalized(x, y)`.
- `files/ARCHITECTURE-Win11-Independent.md` section 3: documents the
  exact unified wire format (byte layout, message-type table, auth flow,
  both JSON shapes, back-compat modes).
- Windows `PhoneClient.cs` / `CamLinkProtocol.cs`: NO change needed -
  they already implement exactly this protocol, including expecting the
  hello. Verified by reading `MainWindow.OnPhoneStatus` (uses
  `hello.maxZoom`, `hello.hasFlash`, `hello.width/height/fps`).

## How to run the verification
```bash
bash android/verify/run_verify.sh
```
It compiles the REAL edited `ControlCommand.kt` + `StreamServer.kt`
with kotlinc (Gradle bypassed, JDK 21 + kotlin-compiler-embeddable from
the Gradle distribution) against JVM stubs for `android.util.Log` /
`org.json` (stubs live in `verify/stubs/`, never shipped), then runs:
1. `TestMainKt client` - Kotlin checks driving the real
   `StreamServer` as the Windows client would (framed auth/hello/video,
   framed control, ping/keyframe, unknown-type resilience, wrong token,
   raw video, line CTRL, parse unit checks). The client runs in a
   separate JVM from the server (`serve` mode). KNOWN SANDBOX LIMIT:
   JVM clients cannot read loopback replies in this Linux sandbox - the
   server accepts + authenticates them (serve.log proves it) but the
   JVM client's first read gets `java.net.SocketException: Connection
   reset`, while a Python client reads the same live server fine
   (proven with a plain `java.net.Socket` probe against the running
   server). This is a sandbox JVM-loopback quirk, not a CamLink bug:
   on a real phone/PC the two apps are separate processes on real
   systems and the real Windows client is .NET. The Kotlin client step
   is therefore informational here; the Python sim gates the result.
2. `windows_client_sim.py` - the same checks from an independent Python
   implementation of the Windows framed protocol, against the server in
   `serve` mode.

`CamLinkEngine.kt` / `CameraController.kt` edits are NOT compiled here
(they need CameraX/AndroidX, i.e. the Android SDK); they were verified
by review + grep that every new cross-reference exists
(`hasFlashUnit`, `focusNormalized`, `helloCmd` signature, `Build.MODEL`
import). The full app still needs a Gradle build + on-device test.

## Still untested (honest)
- No real phone and no real Windows 11 PC were involved: the server ran
  on this Linux JVM with a fake H.264 pump, not CameraX/MediaCodec.
- No live Zoom/Meet/Camera-app check, no WiFi latency measurement, no
  real QR pairing flow. Those need the Gradle APK + the .NET build on
  Windows 11.
