package com.zedgehost.camlink.verify

import com.zedgehost.camlink.stream.ControlCommand
import com.zedgehost.camlink.stream.StreamServer
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.system.exitProcess

/**
 * JVM verification driver for the protocol-unification fix. Runs the REAL
 * edited StreamServer.kt + ControlCommand.kt (compiled with kotlinc
 * against JVM stubs for android.util.Log / org.json) and talks to it
 * exactly like the Windows PhoneClient does.
 *
 * Usage:
 *   java -cp <out>:<kotlin-stdlib> com.zedgehost.camlink.verify.TestMainKt serve
 *     Starts the server + a fake H.264 frame pump, prints READY, and
 *     serves for 120 s so an independent client can connect to it.
 *   java -cp <out>:<kotlin-stdlib> com.zedgehost.camlink.verify.TestMainKt client
 *     Runs all checks against a server that is ALREADY running (started
 *     with "serve") and exits 0 (all pass) or 1.
 *     NOTE: the client MUST run in a separate JVM from the server, and
 *     even then JVM clients cannot read loopback replies in this Linux
 *     sandbox (server accepts + authenticates them, but the JVM
 *     client's first read gets "Connection reset", while a Python
 *     client reads the same live server fine). That is a sandbox
 *     JVM-loopback quirk, not a CamLink bug - on a real phone/PC the
 *     two apps are separate processes on real systems and the real
 *     Windows client is .NET. See verify/README.md; the Python sim is
 *     the gating check here.
 *
 * The fake control handler mimics CamLinkEngine.handleControlCommand: it
 * records the parsed command and returns a legacy "type"-shape reply, so
 * the test also proves StreamServer translates replies into the "cmd"
 * shape for framed clients. A reply of {"cmd":"ok","command":"zoom"}
 * can only be produced if the server parsed the command and dispatched
 * it, so the reply content itself proves dispatch.
 */
private const val PORT = 19399
private const val TOKEN = "testtok1" // 8 chars, like the real Pairing.token

fun main(args: Array<String>) {
    when {
        args.contains("serve") -> runServer()
        args.contains("client") -> runClientTests()
        else -> {
            System.err.println("Usage: TestMainKt serve | client")
            exitProcess(2)
        }
    }
}

private fun buildServer(): StreamServer = StreamServer(
    port = PORT,
    token = TOKEN,
    onControlCommand = { cmd ->
        when (cmd) {
            is ControlCommand.Ping -> ControlCommand.pong()
            is ControlCommand.Keyframe -> ControlCommand.ok("keyframe")
            is ControlCommand.SwitchCamera -> ControlCommand.ok("switch_camera")
            is ControlCommand.Flash -> ControlCommand.ok("flash")
            is ControlCommand.Zoom -> ControlCommand.ok("zoom")
            is ControlCommand.Focus -> ControlCommand.ok("focus")
            is ControlCommand.Resolution -> ControlCommand.ok("resolution")
            is ControlCommand.Bitrate -> ControlCommand.ok("bitrate")
            is ControlCommand.AudioMute -> ControlCommand.ok("audio_mute")
        }
    },
    onClientCountChanged = {},
    helloJson = { ControlCommand.helloCmd("TestPhone", 5.0f, true, 1280, 720, 30) }
)

private fun runServer() {
    val server = buildServer()
    server.start()

    // Fake H.264 pump: one Annex B access unit every 100 ms, SPS/PPS once.
    val pump = Thread {
        val spsPps = byteArrayOf(0, 0, 0, 1, 0x67, 0x64, 0, 0x1f, 0, 0, 0, 1, 0x68, 0xee.toByte(), 0x3c, 0x80.toByte())
        val frame = byteArrayOf(0, 0, 0, 1, 0x65, 0x88.toByte(), 0x84.toByte(), 0x01, 0x02, 0x03)
        server.sendSpsPps(spsPps)
        while (!Thread.currentThread().isInterrupted) {
            try {
                Thread.sleep(100)
            } catch (_: InterruptedException) {
                break
            }
            server.broadcastFrame(frame)
        }
    }.apply { isDaemon = true; start() }

    println("READY port=$PORT token=$TOKEN")
    System.out.flush()
    Thread.sleep(120_000)
    pump.interrupt()
    server.stop()
}

private fun runClientTests() {
    val results = mutableListOf<Pair<String, Boolean>>()
    fun check(name: String, block: () -> Unit) {
        try {
            block()
            results.add(name to true)
            println("PASS $name")
        } catch (e: Throwable) {
            results.add(name to false)
            println("FAIL $name: ${e.message}")
        }
    }

    check("framed auth ok + hello + video") { testFramedAuthAndVideo() }
    check("framed control (cmd shape)") { testFramedControl() }
    check("framed ping + keyframe request") { testFramedPingKeyframe() }
    check("framed unknown type ignored, framing stays in sync") { testUnknownTypeIgnored() }
    check("framed wrong token -> MsgAuthFailed + close") { testWrongToken() }
    check("raw silent video (ffplay compat)") { testRawVideo() }
    check("line CTRL control (type shape, back-compat)") { testLineControl() }
    check("parse unit: cmd + type shapes, hello not a command") { testParseUnit() }

    val passed = results.count { it.second }
    println("SELFTEST: $passed/${results.size} passed")
    exitProcess(if (passed == results.size) 0 else 1)
}

// ---- framed helpers (mirror of C# CamLinkProtocol / PhoneClient) ----

private fun sendFrame(out: OutputStream, type: Byte, payload: ByteArray) {
    val header = ByteBuffer.allocate(5).order(ByteOrder.LITTLE_ENDIAN)
        .putInt(1 + payload.size).put(type).array()
    out.write(header)
    out.write(payload)
    out.flush()
}

private data class Frame(val type: Byte, val payload: ByteArray)

private fun readFrame(input: InputStream): Frame? {
    val header = ByteArray(5)
    if (!readExact(input, header)) return null
    val length = ByteBuffer.wrap(header, 0, 4).order(ByteOrder.LITTLE_ENDIAN).int
    require(length in 1..(16 * 1024 * 1024 + 1)) { "bad frame length $length" }
    val payload = ByteArray(length - 1)
    if (!readExact(input, payload)) return null
    return Frame(header[4], payload)
}

private fun readExact(input: InputStream, buffer: ByteArray): Boolean {
    var offset = 0
    while (offset < buffer.size) {
        val n = input.read(buffer, offset, buffer.size - offset)
        if (n == -1) return false
        offset += n
    }
    return true
}

private fun readFrameOfType(input: InputStream, want: Byte, timeoutMs: Int = 5000): Frame {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < deadline) {
        val frame = readFrame(input) ?: throw AssertionError("EOF waiting for frame type 0x${"%02x".format(want)}")
        if (frame.type == want) return frame
    }
    throw AssertionError("timed out waiting for frame type 0x${"%02x".format(want)}")
}

private fun assertContains(haystack: String, needle: String) {
    if (!haystack.contains(needle)) throw AssertionError("expected <$needle> in <$haystack>")
}

private fun framedSocket(): Socket = Socket("127.0.0.1", PORT).apply { soTimeout = 5000 }

// ---- tests ----

private fun testFramedAuthAndVideo() {
    Socket("127.0.0.1", PORT).use { socket ->
        socket.soTimeout = 5000
        val out = socket.getOutputStream()
        val input = socket.getInputStream()
        sendFrame(out, 0x03, TOKEN.toByteArray(Charsets.UTF_8))
        val authOk = readFrame(input) ?: throw AssertionError("no auth reply")
        check(authOk.type == 0x04.toByte()) { "expected MsgAuthOk 0x04, got 0x${"%02x".format(authOk.type)}" }
        val hello = readFrameOfType(input, 0x02)
        val helloJson = String(hello.payload, Charsets.UTF_8)
        assertContains(helloJson, "\"cmd\":\"hello\"")
        assertContains(helloJson, "\"model\":\"TestPhone\"")
        assertContains(helloJson, "\"maxZoom\":5.0")
        assertContains(helloJson, "\"hasFlash\":true")
        val video = readFrameOfType(input, 0x01)
        val annexB = byteArrayOf(0, 0, 0, 1)
        check(video.payload.copyOf(4).contentEquals(annexB)) { "video payload is not Annex B" }
    }
}

private fun testFramedControl() {
    framedSocket().use { socket ->
        val out = socket.getOutputStream()
        val input = socket.getInputStream()
        sendFrame(out, 0x03, TOKEN.toByteArray(Charsets.UTF_8))
        readFrame(input) // AuthOk
        readFrame(input) // hello
        fun control(json: String, expectCmd: String): String {
            sendFrame(out, 0x02, json.toByteArray(Charsets.UTF_8))
            val reply = readFrameOfType(input, 0x02)
            val text = String(reply.payload, Charsets.UTF_8)
            assertContains(text, "\"cmd\":\"ok\"")
            assertContains(text, "\"command\":\"$expectCmd\"")
            return text
        }
        control("""{"cmd":"switch_camera","camera":"front"}""", "switch_camera")
        control("""{"cmd":"zoom","zoom":2.0}""", "zoom")
        control("""{"cmd":"focus","focusX":0.25,"focusY":0.75}""", "focus")
        control("""{"cmd":"audio_mute","muted":true}""", "audio_mute")
        control("""{"cmd":"resolution","width":1280,"height":720,"fps":30,"bitrateKbps":4000}""", "resolution")
        // Ping is special: its reply is {"cmd":"pong"} with no "command" field.
        sendFrame(out, 0x02, """{"cmd":"ping"}""".toByteArray(Charsets.UTF_8))
        val pongReply = readFrameOfType(input, 0x02)
        assertContains(String(pongReply.payload, Charsets.UTF_8), "\"cmd\":\"pong\"")
        // An {"cmd":"ok","command":"<name>"} reply can only be produced if
        // the server parsed the command and dispatched it, so the replies
        // above already prove dispatch (the received-commands list lives
        // in the server process and is not visible to this client).
    }
}

private fun testFramedPingKeyframe() {
    framedSocket().use { socket ->
        val out = socket.getOutputStream()
        val input = socket.getInputStream()
        sendFrame(out, 0x03, TOKEN.toByteArray(Charsets.UTF_8))
        readFrame(input) // AuthOk
        readFrame(input) // hello
        sendFrame(out, 0x06, ByteArray(0))
        val pong = readFrame(input) ?: throw AssertionError("no pong reply")
        check(pong.type == 0x07.toByte()) { "expected MsgPong 0x07, got 0x${"%02x".format(pong.type)}" }
        sendFrame(out, 0x08, ByteArray(0))
        val reply = readFrameOfType(input, 0x02)
        val text = String(reply.payload, Charsets.UTF_8)
        assertContains(text, "\"cmd\":\"ok\"")
        assertContains(text, "\"command\":\"keyframe\"")
    }
}

private fun testUnknownTypeIgnored() {
    framedSocket().use { socket ->
        val out = socket.getOutputStream()
        val input = socket.getInputStream()
        sendFrame(out, 0x03, TOKEN.toByteArray(Charsets.UTF_8))
        readFrame(input) // AuthOk
        readFrame(input) // hello
        sendFrame(out, 0x7F, "xx".toByteArray(Charsets.UTF_8))
        // Framing must stay in sync: a ping right after still gets a pong.
        sendFrame(out, 0x06, ByteArray(0))
        val pong = readFrameOfType(input, 0x07)
        check(pong.payload.isEmpty()) { "pong should have an empty payload" }
    }
}

private fun testWrongToken() {
    framedSocket().use { socket ->
        val out = socket.getOutputStream()
        val input = socket.getInputStream()
        sendFrame(out, 0x03, "wrongtok".toByteArray(Charsets.UTF_8))
        val reply = readFrame(input) ?: throw AssertionError("no auth-failed reply")
        check(reply.type == 0x05.toByte()) { "expected MsgAuthFailed 0x05, got 0x${"%02x".format(reply.type)}" }
        // Server must close after AuthFailed: next read is EOF.
        val eof = input.read()
        check(eof == -1) { "expected EOF after MsgAuthFailed, got byte $eof" }
    }
}

private fun testRawVideo() {
    Socket("127.0.0.1", PORT).use { socket ->
        socket.soTimeout = 5000
        val input = socket.getInputStream()
        val buf = ByteArray(64)
        val deadline = System.currentTimeMillis() + 4000
        val seen = mutableListOf<Byte>()
        while (System.currentTimeMillis() < deadline && seen.size < 4) {
            val n = input.read(buf)
            if (n == -1) break
            for (i in 0 until n) seen.add(buf[i])
        }
        val first4 = seen.take(4).toByteArray()
        check(first4.contentEquals(byteArrayOf(0, 0, 0, 1))) {
            "raw video did not start with Annex B start code, got ${first4.toList()}"
        }
    }
}

private fun testLineControl() {
    Socket("127.0.0.1", PORT).use { socket ->
        socket.soTimeout = 5000
        val out = socket.getOutputStream()
        val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
        out.write("CTRL $TOKEN\n".toByteArray(Charsets.UTF_8))
        out.flush()
        out.write("{\"type\":\"zoom\",\"ratio\":2.5}\n".toByteArray(Charsets.UTF_8))
        out.flush()
        val reply1 = reader.readLine() ?: throw AssertionError("no line reply to zoom")
        assertContains(reply1, "\"type\":\"ok\"")
        assertContains(reply1, "\"command\":\"zoom\"")
        out.write("{\"type\":\"ping\"}\n".toByteArray(Charsets.UTF_8))
        out.flush()
        val reply2 = reader.readLine() ?: throw AssertionError("no line reply to ping")
        assertContains(reply2, "\"type\":\"pong\"")
        out.write("{\"cmd\":\"switch_camera\",\"camera\":\"back\"}\n".toByteArray(Charsets.UTF_8))
        out.flush()
        val reply3 = reader.readLine() ?: throw AssertionError("no line reply to cmd switch_camera")
        assertContains(reply3, "\"type\":\"ok\"")
    }
}

private fun testParseUnit() {
    check(ControlCommand.parse("""{"cmd":"switch_camera","camera":"front"}""") == ControlCommand.SwitchCamera(true)) { "cmd switch_camera front" }
    check(ControlCommand.parse("""{"cmd":"switch_camera","camera":"back"}""") == ControlCommand.SwitchCamera(false)) { "cmd switch_camera back" }
    check(ControlCommand.parse("""{"cmd":"zoom","zoom":2.0}""") == ControlCommand.Zoom(2.0f)) { "cmd zoom" }
    check(ControlCommand.parse("""{"cmd":"focus","focusX":0.25,"focusY":0.75}""") == ControlCommand.Focus(0.25f, 0.75f)) { "cmd focus" }
    check(ControlCommand.parse("""{"cmd":"bitrate","bitrateKbps":4000}""") == ControlCommand.Bitrate(4_000_000)) { "cmd bitrate kbps->bps" }
    check(ControlCommand.parse("""{"cmd":"audio_mute","muted":true}""") == ControlCommand.AudioMute(true)) { "cmd audio_mute" }
    check(ControlCommand.parse("""{"cmd":"hello","model":"Pixel 8","maxZoom":5.0,"hasFlash":true}""") == null) { "hello must not parse as a command" }
    check(ControlCommand.parse("""{"cmd":"ok","command":"zoom"}""") == null) { "ok reply must not parse as a command" }
    val hello = ControlCommand.helloCmd("Pixel 8", 5.0f, true, 1280, 720, 30)
    assertContains(hello, "\"cmd\":\"hello\"")
    assertContains(hello, "\"maxZoom\":5.0")
}
