package com.zedgehost.camlink.stream

import org.json.JSONObject

/**
 * Control channel: one JSON object per message, sent by the Windows client.
 * Parsed with org.json (built into Android) - no third-party JSON library.
 *
 * TWO JSON shapes are accepted - the Windows app sends "cmd", older/line
 * clients send "type". Both map to the same sealed commands:
 *
 *   Windows ("cmd") shape - the canonical wire shape, see
 *   ARCHITECTURE-Win11-Independent.md section 3 and
 *   windows/CamLink.Windows/Protocol/CamLinkProtocol.cs:
 *     {"cmd":"keyframe"}
 *     {"cmd":"switch_camera","camera":"front"}            - "front" | "back"
 *     {"cmd":"flash","flash":true}
 *     {"cmd":"zoom","zoom":2.0}                           - absolute zoom ratio
 *     {"cmd":"focus","focusX":0.5,"focusY":0.5}           - normalised 0..1
 *     {"cmd":"resolution","width":1280,"height":720,"fps":30,"bitrateKbps":4000}
 *     {"cmd":"bitrate","bitrateKbps":4000}
 *     {"cmd":"audio_mute","muted":true}                   - acked in v1, no mic
 *                                                            transport yet (Phase 2)
 *     {"cmd":"ping"}                                      - answered with pong
 *
 *   Legacy line ("type") shape - kept for ffplay/VLC-era line clients and
 *   the old raw/CTRL mode of StreamServer:
 *     {"type":"keyframe"}
 *     {"type":"switch_camera","front":true}
 *     {"type":"flash","on":true}
 *     {"type":"zoom","ratio":2.0}
 *     {"type":"focus","focusX":0.5,"focusY":0.5}
 *     {"type":"resolution","width":1280,"height":720}
 *     {"type":"bitrate","bps":4000000}
 *     {"type":"audio_mute","muted":true}
 *     {"type":"ping"}
 *
 * Replies use the SAME shape as the request that triggered them: a framed
 * (Windows) connection gets {"cmd":"ok","command":"zoom"} /
 * {"cmd":"error","message":"..."} / {"cmd":"pong"}; a line connection gets
 * {"type":"ok","command":"zoom"} / {"type":"error",...} / {"type":"pong"}.
 * StreamServer owns that choice; the helpers below are ok()/pong()/error()
 * for line mode and okCmd()/pongCmd()/errorCmd() for framed mode.
 *
 * The phone's "hello" after auth is also a "cmd" message, sent by the
 * server, never parsed as a command:
 *   {"cmd":"hello","model":"Pixel 8","maxZoom":5.0,"hasFlash":true,
 *    "width":1280,"height":720,"fps":30}
 */
sealed class ControlCommand {
    object Keyframe : ControlCommand()
    data class SwitchCamera(val front: Boolean) : ControlCommand()
    data class Flash(val on: Boolean) : ControlCommand()
    data class Zoom(val ratio: Float) : ControlCommand()
    data class Focus(val x: Float, val y: Float) : ControlCommand()
    data class Resolution(
        val width: Int,
        val height: Int,
        val fps: Int? = null,
        val bitrateKbps: Int? = null
    ) : ControlCommand()
    data class Bitrate(val bps: Int) : ControlCommand()
    data class AudioMute(val muted: Boolean) : ControlCommand()
    object Ping : ControlCommand()

    companion object {
        fun parse(line: String): ControlCommand? {
            return try {
                val json = JSONObject(line)
                // Windows sends "cmd", legacy line clients send "type".
                val name = json.optString("cmd").ifEmpty { json.optString("type") }
                when (name) {
                    "keyframe" -> Keyframe
                    "switch_camera" -> SwitchCamera(
                        if (json.has("camera")) json.optString("camera") == "front"
                        else json.optBoolean("front", false)
                    )
                    "flash" -> Flash(
                        if (json.has("flash")) json.optBoolean("flash")
                        else json.optBoolean("on", false)
                    )
                    "zoom" -> Zoom(
                        if (json.has("zoom")) json.optDouble("zoom", 1.0).toFloat()
                        else json.optDouble("ratio", 1.0).toFloat()
                    )
                    "focus" -> Focus(
                        json.optDouble("focusX", 0.5).toFloat(),
                        json.optDouble("focusY", 0.5).toFloat()
                    )
                    "resolution" -> Resolution(
                        json.optInt("width", 1280),
                        json.optInt("height", 720),
                        json.optInt("fps").takeIf { json.has("fps") },
                        json.optInt("bitrateKbps").takeIf { json.has("bitrateKbps") }
                    )
                    "bitrate" -> Bitrate(
                        if (json.has("bps")) json.optInt("bps", 4_000_000)
                        else json.optInt("bitrateKbps", 4000) * 1000
                    )
                    "audio_mute" -> AudioMute(json.optBoolean("muted", false))
                    "ping" -> Ping
                    // "hello" / "status" / "ok" / "pong" / "error" are replies or
                    // server-to-client messages, never commands: ignore them.
                    else -> null
                }
            } catch (_: Exception) {
                null
            }
        }

        // ---- Line-mode replies ("type" shape) ----
        fun ok(command: String): String =
            JSONObject().apply {
                put("type", "ok")
                put("command", command)
            }.toString()

        fun pong(): String =
            JSONObject().apply { put("type", "pong") }.toString()

        fun error(message: String): String =
            JSONObject().apply {
                put("type", "error")
                put("message", message)
            }.toString()

        // ---- Framed-mode replies ("cmd" shape, Windows canonical) ----
        fun okCmd(command: String): String =
            JSONObject().apply {
                put("cmd", "ok")
                put("command", command)
            }.toString()

        fun pongCmd(): String =
            JSONObject().apply { put("cmd", "pong") }.toString()

        fun errorCmd(message: String): String =
            JSONObject().apply {
                put("cmd", "error")
                put("message", message)
            }.toString()

        /** Phone -> Windows hello, sent framed as MsgControl right after MsgAuthOk. */
        fun helloCmd(
            model: String,
            maxZoom: Float,
            hasFlash: Boolean,
            width: Int? = null,
            height: Int? = null,
            fps: Int? = null
        ): String =
            JSONObject().apply {
                put("cmd", "hello")
                put("model", model)
                // Keep maxZoom as a Float, NOT toDouble(): org.json renders
                // Double 5.0 as "5" (integral doubles lose the ".0"), while
                // Float 5.0f renders as "5.0". Windows parses either as a
                // double, but the unit test checks for "5.0" exactly.
                put("maxZoom", maxZoom)
                put("hasFlash", hasFlash)
                if (width != null) put("width", width)
                if (height != null) put("height", height)
                if (fps != null) put("fps", fps)
            }.toString()
    }
}
