package com.zedgehost.camlink.stream

import android.util.Log
import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONObject

/**
 * CamLink Local Protocol v1 - TCP server on port 19377.
 *
 * ONE port, THREE modes, decided by the first bytes the client sends.
 * Framed mode is sniffed FIRST, because the Windows app speaks it and
 * the old line sniffing would otherwise close a Windows auth frame as an
 * "unknown first line".
 *
 *  - FRAMED mode (Windows app, canonical - see
 *    ARCHITECTURE-Win11-Independent.md section 3 and
 *    windows/CamLink.Windows/Protocol/CamLinkProtocol.cs): every message
 *    is [4 bytes LE uint32 length][1 byte type][payload], length =
 *    1 + payload bytes, max 16 MiB. Types: MsgVideo 0x01, MsgControl
 *    0x02, MsgAuth 0x03, MsgAuthOk 0x04, MsgAuthFailed 0x05, MsgPing
 *    0x06, MsgPong 0x07, MsgKeyframeRequest 0x08. Flow: client sends
 *    MsgAuth(token) -> server replies MsgAuthOk (or MsgAuthFailed and
 *    closes) -> server sends a framed MsgControl "hello" (model,
 *    maxZoom, hasFlash, width/height/fps) -> video flows as framed
 *    MsgVideo Annex B payloads on the SAME connection, control as framed
 *    MsgControl JSON with the "cmd" shape. A framed client is registered
 *    as a video client, so broadcastFrame()/sendSpsPps() reach it wrapped
 *    in MsgVideo frames.
 *  - VIDEO mode (default): the client sends nothing and just reads.
 *    The server sends raw H.264 Annex B (SPS/PPS first, then frames).
 *    This is what ffplay / VLC use, so
 *    `ffplay tcp://PHONE_IP:19377` works with no handshake.
 *  - CONTROL mode: the client sends one line `CTRL <token>` (token from
 *    the QR pairing screen). The server then reads JSON lines, one command
 *    per line, and replies with one JSON line per command. A JSON object
 *    sent as the very first line is also accepted as a control command.
 *
 * A video client may also send `VIDEO <token>`; a wrong token closes the
 * connection, a missing token is accepted for ffplay/VLC compatibility.
 * In raw/control modes video and control are separate TCP connections to
 * the same port; in framed mode they share ONE connection.
 */
class StreamServer(
    private val port: Int,
    private val token: String,
    private val onControlCommand: (ControlCommand) -> String,
    private val onClientCountChanged: (Int) -> Unit,
    private val helloJson: () -> String =
        { ControlCommand.helloCmd("CamLink", 1f, false) }
) {
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    @Volatile private var running = false

    private val videoClients = CopyOnWriteArrayList<Socket>()
    private val framedClients = CopyOnWriteArrayList<Socket>()
    private val clientCount = AtomicInteger(0)

    fun start() {
        if (running) return
        running = true
        serverSocket = ServerSocket(port).apply { reuseAddress = true }
        acceptThread = Thread({
            while (running) {
                try {
                    val socket = serverSocket?.accept() ?: break
                    Thread({ handleClient(socket) }, "CamLink-Client").apply {
                        isDaemon = true
                        start()
                    }
                } catch (e: IOException) {
                    if (running) Log.e(TAG, "Accept failed", e)
                }
            }
        }, "CamLink-Accept").apply {
            isDaemon = true
            start()
        }
        Log.i(TAG, "Listening on port $port")
    }

    fun stop() {
        running = false
        try { serverSocket?.close() } catch (_: IOException) { }
        serverSocket = null
        videoClients.forEach { runCatching { it.close() } }
        videoClients.clear()
        framedClients.forEach { runCatching { it.close() } }
        framedClients.clear()
        clientCount.set(0)
        onClientCountChanged(0)
        acceptThread?.join(500)
        acceptThread = null
    }

    val videoClientCount: Int get() = clientCount.get()

    /** Send SPS/PPS (Annex B) to every connected video client. */
    fun sendSpsPps(config: ByteArray) = broadcast(config)

    /** Send one complete Annex B access unit to every connected video client. */
    fun broadcastFrame(frame: ByteArray) = broadcast(frame)

    private fun broadcast(data: ByteArray) {
        for (socket in videoClients) {
            try {
                val out = socket.getOutputStream()
                synchronized(socket) {
                    out.write(data)
                    out.flush()
                }
            } catch (_: IOException) {
                removeClient(socket, framed = false)
            }
        }
        for (socket in framedClients) {
            try {
                writeFrame(socket, MSG_VIDEO, data)
            } catch (_: IOException) {
                removeClient(socket, framed = true)
            }
        }
    }

    private fun addClient(socket: Socket, framed: Boolean) {
        if (framed) framedClients.add(socket) else videoClients.add(socket)
        val total = clientCount.incrementAndGet()
        Log.i(TAG, "Video client registered from ${socket.inetAddress.hostAddress} framed=$framed, total=$total")
        onClientCountChanged(total)
    }

    private fun removeClient(socket: Socket, framed: Boolean) {
        val removed = if (framed) framedClients.remove(socket) else videoClients.remove(socket)
        if (removed) onClientCountChanged(clientCount.decrementAndGet())
        runCatching { socket.close() }
    }

    // ---- Framed protocol helpers (canonical Windows wire format) ----

    private fun writeFrame(socket: Socket, type: Byte, payload: ByteArray) {
        val out = socket.getOutputStream()
        val length = 1 + payload.size
        val header = byteArrayOf(
            (length and 0xFF).toByte(),
            ((length shr 8) and 0xFF).toByte(),
            ((length shr 16) and 0xFF).toByte(),
            ((length shr 24) and 0xFF).toByte(),
            type
        )
        synchronized(socket) {
            out.write(header)
            if (payload.isNotEmpty()) out.write(payload)
            out.flush()
        }
    }

    /** Reads exactly [buffer.size] bytes, or false on EOF. */
    private fun readExact(input: InputStream, buffer: ByteArray): Boolean {
        var offset = 0
        while (offset < buffer.size) {
            val read = input.read(buffer, offset, buffer.size - offset)
            if (read == -1) return false
            offset += read
        }
        return true
    }

    private fun le32(bytes: ByteArray): Int =
        (bytes[0].toInt() and 0xFF) or
            ((bytes[1].toInt() and 0xFF) shl 8) or
            ((bytes[2].toInt() and 0xFF) shl 16) or
            ((bytes[3].toInt() and 0xFF) shl 24)

    /**
     * True when the first 5 bytes look like a framed MsgAuth: a sane
     * little-endian length (type byte + a token of at most 1024 bytes)
     * and type 0x03. Text lines can never match this: "CTRL " and '{'
     * decode to multi-megabyte lengths, and a silent video client sends
     * nothing at all. The pairing token is 8 chars, so a real auth frame
     * is 9 bytes long.
     */
    private fun isFramedAuth(first5: ByteArray): Boolean {
        val length = le32(first5)
        return length in 2..(MAX_AUTH_PAYLOAD + 1) && first5[4] == MSG_AUTH
    }

    private fun handleClient(socket: Socket) {
        Log.i(TAG, "Client connected from ${socket.inetAddress.hostAddress}")
        try {
            val buffered = BufferedInputStream(socket.inputStream, 8192)
            buffered.mark(8192)
            socket.soTimeout = FIRST_LINE_TIMEOUT_MS
            // Sniff the first 5 bytes for a framed MsgAuth before any
            // line-based parsing sees them.
            val first5 = ByteArray(5)
            var got = 0
            var sniffTimedOut = false
            try {
                val first = buffered.read()
                if (first == -1) {
                    socket.close()
                    return
                }
                first5[0] = first.toByte()
                got = 1
                while (got < 5) {
                    val n = buffered.read(first5, got, 5 - got)
                    if (n == -1) break
                    got += n
                }
            } catch (_: SocketTimeoutException) {
                sniffTimedOut = true
            }
            if (!sniffTimedOut && got == 5 && isFramedAuth(first5)) {
                handleFramedAuth(socket, buffered, first5)
                return
            }
            // Not framed: rewind so the legacy line sniffing sees the
            // bytes exactly as the client sent them.
            try {
                buffered.reset()
            } catch (_: IOException) {
                socket.close()
                return
            }
            val reader = BufferedReader(InputStreamReader(buffered, Charsets.UTF_8))
            val firstLine: String? = try {
                reader.readLine()
            } catch (_: SocketTimeoutException) {
                null // Client sent nothing: plain video consumer (ffplay / VLC).
            }
            Log.i(TAG, "First line from ${socket.inetAddress.hostAddress}: ${firstLine ?: "<silent-video>"}")
            socket.soTimeout = 0
            when {
                firstLine == null -> runVideoClient(socket, reader)
                firstLine.startsWith("CTRL") -> {
                    val supplied = firstLine.removePrefix("CTRL").trim()
                    if (supplied != token) {
                        Log.w(TAG, "Control connection rejected: bad token")
                        socket.close()
                        return
                    }
                    runControlClient(socket, reader)
                }
                firstLine.startsWith("VIDEO") -> {
                    val supplied = firstLine.removePrefix("VIDEO").trim()
                    if (supplied.isNotEmpty() && supplied != token) {
                        socket.close()
                        return
                    }
                    runVideoClient(socket, reader)
                }
                firstLine.trimStart().startsWith("{") -> {
                    // JSON sent immediately: treat the whole connection as control.
                    handleControlLine(firstLine, framed = false)
                    runControlClient(socket, reader)
                }
                else -> {
                    socket.close()
                }
            }
        } catch (e: IOException) {
            Log.i(TAG, "Client disconnected: ${e.message}")
            removeClient(socket, framed = false)
        }
    }

    /**
     * Framed auth, entered only after [isFramedAuth] matched the first 5
     * bytes. Reads the token payload, replies MsgAuthOk (or MsgAuthFailed
     * and closes), sends the framed "hello", then runs the framed session.
     */
    private fun handleFramedAuth(socket: Socket, input: InputStream, first5: ByteArray) {
        val length = le32(first5)
        val payload = ByteArray(length - 1)
        try {
            socket.soTimeout = AUTH_PAYLOAD_TIMEOUT_MS
            if (!readExact(input, payload)) {
                socket.close()
                return
            }
            socket.soTimeout = 0
        } catch (_: SocketTimeoutException) {
            Log.w(TAG, "Framed auth payload timed out")
            socket.close()
            return
        } catch (_: IOException) {
            socket.close()
            return
        }
        val supplied = String(payload, Charsets.UTF_8)
        if (supplied != token) {
            Log.w(TAG, "Framed connection rejected: bad token")
            runCatching { writeFrame(socket, MSG_AUTH_FAILED, ByteArray(0)) }
            socket.close()
            return
        }
        Log.i(TAG, "Framed client authenticated from ${socket.inetAddress.hostAddress}")
        writeFrame(socket, MSG_AUTH_OK, ByteArray(0))
        writeFrame(socket, MSG_CONTROL, helloJson().toByteArray(Charsets.UTF_8))
        runFramedClient(socket, input)
    }

    /**
     * Framed session: one connection carries framed video (out) and framed
     * control / ping / keyframe requests (in). Unknown types are ignored -
     * the length prefix keeps framing in sync, so the stream is never
     * aborted by a type we do not know.
     */
    private fun runFramedClient(socket: Socket, input: InputStream) {
        addClient(socket, framed = true)
        try {
            // Fresh keyframe so the client gets SPS/PPS + IDR promptly
            // instead of waiting up to the encoder's 2 s I-frame interval.
            runCatching { onControlCommand(ControlCommand.Keyframe) }
            while (running) {
                val header = ByteArray(5)
                if (!readExact(input, header)) break
                val length = le32(header)
                if (length < 1 || length > MAX_FRAME_PAYLOAD + 1) {
                    Log.w(TAG, "Framed client sent invalid length $length, dropping")
                    break
                }
                val type = header[4]
                val payload = ByteArray(length - 1)
                if (!readExact(input, payload)) break
                when (type) {
                    MSG_CONTROL -> {
                        val reply = handleControlLine(
                            String(payload, Charsets.UTF_8), framed = true
                        )
                        if (reply != null) {
                            writeFrame(socket, MSG_CONTROL, reply.toByteArray(Charsets.UTF_8))
                        }
                    }
                    MSG_PING -> writeFrame(socket, MSG_PONG, ByteArray(0))
                    MSG_KEYFRAME_REQUEST -> {
                        runCatching { onControlCommand(ControlCommand.Keyframe) }
                        writeFrame(
                            socket, MSG_CONTROL,
                            ControlCommand.okCmd("keyframe").toByteArray(Charsets.UTF_8)
                        )
                    }
                    MSG_PONG, MSG_AUTH_OK, MSG_AUTH_FAILED, MSG_AUTH, MSG_VIDEO -> {
                        // Not expected from the client; ignore.
                    }
                    else -> {
                        // Unknown type: ignore, framing stays in sync.
                    }
                }
            }
        } catch (_: IOException) {
            // Client went away.
        } finally {
            removeClient(socket, framed = true)
        }
    }

    /**
     * Video client: register, then block reading until the socket closes.
     * Frames are pushed from [broadcastFrame] on the encoder thread.
     * The reader is kept so a video client that later sends a JSON line
     * (keyframe request) is still honoured.
     */
    private fun runVideoClient(socket: Socket, reader: BufferedReader) {
        addClient(socket, framed = false)
        try {
            while (running) {
                val line = reader.readLine() ?: break
                if (line.trimStart().startsWith("{")) handleControlLine(line, framed = false)
            }
        } catch (_: IOException) {
            // Client went away.
        } finally {
            removeClient(socket, framed = false)
        }
    }

    private fun runControlClient(socket: Socket, reader: BufferedReader) {
        val writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8))
        try {
            while (running) {
                val line = reader.readLine() ?: break
                if (line.isBlank()) continue
                val reply = handleControlLine(line, framed = false)
                if (reply != null) {
                    writer.write(reply)
                    writer.newLine()
                    writer.flush()
                }
            }
        } catch (_: IOException) {
            // Client went away.
        } finally {
            runCatching { socket.close() }
        }
    }

    /**
     * Returns the JSON reply for a command, or null to stay silent.
     * Framed connections get "cmd"-shape replies, line connections get
     * the legacy "type"-shape replies.
     */
    private fun handleControlLine(line: String, framed: Boolean): String? {
        val command = ControlCommand.parse(line)
            ?: return if (framed) ControlCommand.errorCmd("unknown command: $line")
            else ControlCommand.error("unknown command: $line")
        if (command is ControlCommand.Ping) {
            return if (framed) ControlCommand.pongCmd() else ControlCommand.pong()
        }
        val commandName = when (command) {
            is ControlCommand.Keyframe -> "keyframe"
            is ControlCommand.SwitchCamera -> "switch_camera"
            is ControlCommand.Flash -> "flash"
            is ControlCommand.Zoom -> "zoom"
            is ControlCommand.Focus -> "focus"
            is ControlCommand.Resolution -> "resolution"
            is ControlCommand.Bitrate -> "bitrate"
            is ControlCommand.AudioMute -> "audio_mute"
            is ControlCommand.Ping -> "ping"
        }
        return try {
            val reply = onControlCommand(command)
            if (framed) translateReplyToCmd(reply, commandName)
            else reply.ifBlank { ControlCommand.ok(commandName) }
        } catch (e: Exception) {
            Log.e(TAG, "Control command failed", e)
            if (framed) ControlCommand.errorCmd(e.message ?: "command failed")
            else ControlCommand.error(e.message ?: "command failed")
        }
    }

    /**
     * The control callback returns legacy "type"-shape JSON
     * ({"type":"ok","command":"zoom"}). Framed clients must receive the
     * "cmd" shape instead, so translate the reply here. Anything
     * unparseable degrades to a plain ok for the command that ran.
     */
    private fun translateReplyToCmd(reply: String, commandName: String): String {
        return try {
            val json = JSONObject(reply)
            when (json.optString("type")) {
                "ok" -> ControlCommand.okCmd(json.optString("command", commandName))
                "error" -> ControlCommand.errorCmd(json.optString("message", "command failed"))
                "pong" -> ControlCommand.pongCmd()
                else -> ControlCommand.okCmd(commandName)
            }
        } catch (_: Exception) {
            ControlCommand.okCmd(commandName)
        }
    }

    companion object {
        private const val TAG = "StreamServer"
        private const val FIRST_LINE_TIMEOUT_MS = 800
        private const val AUTH_PAYLOAD_TIMEOUT_MS = 5000

        // Canonical framed message types - must match
        // windows/CamLink.Windows/Protocol/CamLinkProtocol.cs exactly.
        private const val MSG_VIDEO: Byte = 0x01
        private const val MSG_CONTROL: Byte = 0x02
        private const val MSG_AUTH: Byte = 0x03
        private const val MSG_AUTH_OK: Byte = 0x04
        private const val MSG_AUTH_FAILED: Byte = 0x05
        private const val MSG_PING: Byte = 0x06
        private const val MSG_PONG: Byte = 0x07
        private const val MSG_KEYFRAME_REQUEST: Byte = 0x08

        private const val MAX_AUTH_PAYLOAD = 1024
        private const val MAX_FRAME_PAYLOAD = 16 * 1024 * 1024
    }
}
