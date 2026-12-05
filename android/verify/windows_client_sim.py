#!/usr/bin/env python3
"""Independent Windows-client simulation for the CamLink protocol fix.

Speaks the framed protocol exactly like C# PhoneClient does (see
windows/CamLink.Windows/Protocol/CamLinkProtocol.cs and
Services/PhoneClient.cs), against the REAL Android StreamServer compiled
from the edited Kotlin sources. This script is intentionally written in
Python, not Kotlin, so a framing bug shared by both Kotlin sides would
still be caught here.

It starts the JVM server itself (TestMainKt serve mode), waits for READY,
then runs:
  1. framed auth with correct token -> MsgAuthOk, then hello MsgControl
  2. framed MsgVideo arrives, payload starts with Annex B 00 00 00 01
  3. framed MsgControl switch_camera / zoom / focus / audio_mute /
     resolution / ping -> framed MsgControl {"cmd":"ok",...} replies
  4. framed MsgPing -> MsgPong, MsgKeyframeRequest -> ok keyframe reply
  5. framed auth with wrong token -> MsgAuthFailed, then EOF
  6. raw silent connection -> raw Annex B bytes (ffplay compat)
  7. line CTRL connection -> line JSON replies in "type" shape

Usage:
  python3 windows_client_sim.py --java /path/to/java --classpath out:kotlin-stdlib.jar
Exit code 0 = all checks passed, 1 = any failed.
"""
import argparse
import json
import socket
import struct
import subprocess
import sys
import time

PORT = 19399
TOKEN = "testtok1"

MSG_VIDEO = 0x01
MSG_CONTROL = 0x02
MSG_AUTH = 0x03
MSG_AUTH_OK = 0x04
MSG_AUTH_FAILED = 0x05
MSG_PING = 0x06
MSG_PONG = 0x07
MSG_KEYFRAME_REQUEST = 0x08

results = []


def check(name, ok, detail=""):
    results.append((name, ok))
    print(("PASS " if ok else "FAIL ") + name + ("" if ok else f": {detail}"))


def send_frame(sock, mtype, payload=b""):
    header = struct.pack("<IB", 1 + len(payload), mtype)
    sock.sendall(header + payload)


def read_exact(sock, n):
    buf = b""
    while len(buf) < n:
        chunk = sock.recv(n - len(buf))
        if not chunk:
            return None
        buf += chunk
    return buf


def read_frame(sock):
    header = read_exact(sock, 5)
    if header is None:
        return None
    (length,) = struct.unpack_from("<I", header, 0)
    mtype = header[4]
    if length < 1 or length > 16 * 1024 * 1024 + 1:
        raise AssertionError(f"bad frame length {length}")
    payload = read_exact(sock, length - 1)
    if payload is None:
        return None
    return mtype, payload


def read_frame_of_type(sock, want, timeout=5.0):
    deadline = time.time() + timeout
    while time.time() < deadline:
        frame = read_frame(sock)
        if frame is None:
            raise AssertionError(f"EOF waiting for frame type 0x{want:02x}")
        if frame[0] == want:
            return frame
    raise AssertionError(f"timed out waiting for frame type 0x{want:02x}")


def connect():
    s = socket.create_connection(("127.0.0.1", PORT), timeout=5)
    s.settimeout(5)
    return s


def framed_login(sock):
    send_frame(sock, MSG_AUTH, TOKEN.encode())
    mtype, _ = read_frame(sock)
    assert mtype == MSG_AUTH_OK, f"expected MsgAuthOk, got 0x{mtype:02x}"
    mtype, payload = read_frame_of_type(sock, MSG_CONTROL)
    hello = json.loads(payload.decode())
    assert hello.get("cmd") == "hello", f"hello cmd wrong: {hello}"
    assert hello.get("model") == "TestPhone", f"hello model wrong: {hello}"
    assert hello.get("maxZoom") == 5.0, f"hello maxZoom wrong: {hello}"
    assert hello.get("hasFlash") is True, f"hello hasFlash wrong: {hello}"
    return hello


def test_framed_auth_hello_video():
    try:
        with connect() as sock:
            framed_login(sock)
            mtype, payload = read_frame_of_type(sock, MSG_VIDEO)
            assert payload[:4] == b"\x00\x00\x00\x01", "video payload is not Annex B"
        check("py framed auth + hello + video", True)
    except Exception as e:
        check("py framed auth + hello + video", False, str(e))


def test_framed_control():
    try:
        with connect() as sock:
            framed_login(sock)
            for payload, cmd in [
                ({"cmd": "switch_camera", "camera": "front"}, "switch_camera"),
                ({"cmd": "zoom", "zoom": 2.0}, "zoom"),
                ({"cmd": "focus", "focusX": 0.25, "focusY": 0.75}, "focus"),
                ({"cmd": "audio_mute", "muted": True}, "audio_mute"),
                ({"cmd": "resolution", "width": 1280, "height": 720, "fps": 30,
                  "bitrateKbps": 4000}, "resolution"),
            ]:
                send_frame(sock, MSG_CONTROL, json.dumps(payload).encode())
                mtype, reply = read_frame_of_type(sock, MSG_CONTROL)
                data = json.loads(reply.decode())
                assert data.get("cmd") == "ok", f"reply cmd not ok: {data}"
                assert data.get("command") == cmd, f"reply command wrong: {data}"
            send_frame(sock, MSG_CONTROL, json.dumps({"cmd": "ping"}).encode())
            mtype, reply = read_frame_of_type(sock, MSG_CONTROL)
            assert json.loads(reply.decode()).get("cmd") == "pong"
        check("py framed control (cmd shape)", True)
    except Exception as e:
        check("py framed control (cmd shape)", False, str(e))


def test_framed_ping_keyframe():
    try:
        with connect() as sock:
            framed_login(sock)
            send_frame(sock, MSG_PING)
            mtype, _ = read_frame(sock)
            assert mtype == MSG_PONG, f"expected MsgPong, got 0x{mtype:02x}"
            send_frame(sock, MSG_KEYFRAME_REQUEST)
            mtype, reply = read_frame_of_type(sock, MSG_CONTROL)
            data = json.loads(reply.decode())
            assert data.get("cmd") == "ok" and data.get("command") == "keyframe", f"bad keyframe reply: {data}"
        check("py framed ping + keyframe request", True)
    except Exception as e:
        check("py framed ping + keyframe request", False, str(e))


def test_wrong_token():
    try:
        with connect() as sock:
            send_frame(sock, MSG_AUTH, b"wrongtok")
            mtype, _ = read_frame(sock)
            assert mtype == MSG_AUTH_FAILED, f"expected MsgAuthFailed, got 0x{mtype:02x}"
            assert sock.recv(1) == b"", "expected EOF after MsgAuthFailed"
        check("py framed wrong token -> AuthFailed + close", True)
    except Exception as e:
        check("py framed wrong token -> AuthFailed + close", False, str(e))


def test_raw_video():
    try:
        with connect() as sock:
            data = b""
            deadline = time.time() + 5
            while len(data) < 4 and time.time() < deadline:
                chunk = sock.recv(64)
                if not chunk:
                    break
                data += chunk
            assert data[:4] == b"\x00\x00\x00\x01", f"raw bytes not Annex B: {data[:8]!r}"
        check("py raw silent video (ffplay compat)", True)
    except Exception as e:
        check("py raw silent video (ffplay compat)", False, str(e))


def test_line_control():
    try:
        with connect() as sock:
            f = sock.makefile("rw", encoding="utf-8", newline="\n")
            f.write(f"CTRL {TOKEN}\n")
            f.flush()
            f.write('{"type":"zoom","ratio":2.5}\n')
            f.flush()
            reply = json.loads(f.readline())
            assert reply.get("type") == "ok" and reply.get("command") == "zoom", f"bad line reply: {reply}"
            f.write('{"type":"ping"}\n')
            f.flush()
            assert json.loads(f.readline()).get("type") == "pong"
        check("py line CTRL control (type shape)", True)
    except Exception as e:
        check("py line CTRL control (type shape)", False, str(e))


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--java", required=True)
    parser.add_argument("--classpath", required=True)
    args = parser.parse_args()

    server = subprocess.Popen(
        [args.java, "-cp", args.classpath,
         "com.zedgehost.camlink.verify.TestMainKt", "serve"],
        stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
    try:
        deadline = time.time() + 30
        ready = False
        while time.time() < deadline:
            line = server.stdout.readline()
            if not line:
                break
            if line.startswith("READY"):
                ready = True
                break
        if not ready:
            print("FAIL server did not print READY")
            return 1
        test_framed_auth_hello_video()
        test_framed_control()
        test_framed_ping_keyframe()
        test_wrong_token()
        test_raw_video()
        test_line_control()
    finally:
        server.terminate()
        try:
            server.wait(timeout=5)
        except subprocess.TimeoutExpired:
            server.kill()
    passed = sum(1 for _, ok in results if ok)
    print(f"PYTHON-SIM: {passed}/{len(results)} passed")
    return 0 if passed == len(results) else 1


if __name__ == "__main__":
    sys.exit(main())
