package com.zedgehost.camlink

import com.zedgehost.camlink.encode.H264Encoder
import com.zedgehost.camlink.stream.ControlCommand
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ControlCommandTest {

    @Test
    fun parseKeyframe() {
        assertEquals(ControlCommand.Keyframe, ControlCommand.parse("""{"type":"keyframe"}"""))
    }

    @Test
    fun parseSwitchCamera() {
        assertEquals(ControlCommand.SwitchCamera(true), ControlCommand.parse("""{"type":"switch_camera","front":true}"""))
    }

    @Test
    fun parseResolution() {
        assertEquals(ControlCommand.Resolution(1920, 1080), ControlCommand.parse("""{"type":"resolution","width":1920,"height":1080}"""))
    }

    @Test
    fun parseZoomAndFlash() {
        assertEquals(ControlCommand.Zoom(2.5f), ControlCommand.parse("""{"type":"zoom","ratio":2.5}"""))
        assertEquals(ControlCommand.Flash(true), ControlCommand.parse("""{"type":"flash","on":true}"""))
    }

    @Test
    fun parsePingAndUnknown() {
        assertEquals(ControlCommand.Ping, ControlCommand.parse("""{"type":"ping"}"""))
        assertNull(ControlCommand.parse("""{"type":"explode"}"""))
        assertNull(ControlCommand.parse("not json"))
    }

    // Windows "cmd" shape (canonical wire format) must parse to the same
    // commands as the legacy "type" shape - protocol-unification regression.
    @Test
    fun parseCmdShape() {
        assertEquals(ControlCommand.Keyframe, ControlCommand.parse("""{"cmd":"keyframe"}"""))
        assertEquals(ControlCommand.SwitchCamera(true), ControlCommand.parse("""{"cmd":"switch_camera","camera":"front"}"""))
        assertEquals(ControlCommand.SwitchCamera(false), ControlCommand.parse("""{"cmd":"switch_camera","camera":"back"}"""))
        assertEquals(ControlCommand.Flash(true), ControlCommand.parse("""{"cmd":"flash","flash":true}"""))
        assertEquals(ControlCommand.Zoom(2.0f), ControlCommand.parse("""{"cmd":"zoom","zoom":2.0}"""))
        assertEquals(ControlCommand.Focus(0.25f, 0.75f), ControlCommand.parse("""{"cmd":"focus","focusX":0.25,"focusY":0.75}"""))
        assertEquals(
            ControlCommand.Resolution(1280, 720, 30, 4000),
            ControlCommand.parse("""{"cmd":"resolution","width":1280,"height":720,"fps":30,"bitrateKbps":4000}""")
        )
        assertEquals(ControlCommand.Bitrate(4_000_000), ControlCommand.parse("""{"cmd":"bitrate","bitrateKbps":4000}"""))
        assertEquals(ControlCommand.Bitrate(4_000_000), ControlCommand.parse("""{"type":"bitrate","bps":4000000}"""))
        assertEquals(ControlCommand.AudioMute(true), ControlCommand.parse("""{"cmd":"audio_mute","muted":true}"""))
        assertEquals(ControlCommand.Ping, ControlCommand.parse("""{"cmd":"ping"}"""))
        // Replies / server-to-client messages are not commands.
        assertNull(ControlCommand.parse("""{"cmd":"hello","model":"Pixel 8","maxZoom":5.0,"hasFlash":true}"""))
        assertNull(ControlCommand.parse("""{"cmd":"ok","command":"zoom"}"""))
    }

    @Test
    fun framedReplyShapesUseCmd() {
        assertTrue(ControlCommand.okCmd("zoom").contains("\"cmd\":\"ok\""))
        assertTrue(ControlCommand.okCmd("zoom").contains("\"command\":\"zoom\""))
        assertTrue(ControlCommand.pongCmd().contains("\"cmd\":\"pong\""))
        assertTrue(ControlCommand.errorCmd("boom").contains("\"cmd\":\"error\""))
        val hello = ControlCommand.helloCmd("Pixel 8", 5.0f, true, 1280, 720, 30)
        assertTrue(hello.contains("\"cmd\":\"hello\""))
        assertTrue(hello.contains("\"model\":\"Pixel 8\""))
        assertTrue(hello.contains("\"maxZoom\":5.0"))
        assertTrue(hello.contains("\"hasFlash\":true"))
    }

    @Test
    fun avccToAnnexBConvertsLengthPrefixes() {
        val encoder = H264Encoder(1280, 720, onSpsPps = {}, onFrame = { _, _, _ -> })
        // Two NALs: length 3 payload {1,2,3}, length 2 payload {4,5}
        val avcc = byteArrayOf(0, 0, 0, 3, 1, 2, 3, 0, 0, 0, 2, 4, 5)
        val annexB = encoder.avccToAnnexB(avcc)
        assertEquals(
            byteArrayOf(0, 0, 0, 1, 1, 2, 3, 0, 0, 0, 1, 4, 5).toList(),
            annexB.toList()
        )
        // A buffer whose first length prefix is 0 is not valid AVCC, so it
        // passes through unchanged (the safety-net branch).
        val raw = byteArrayOf(0, 0, 0, 0, 9, 9)
        assertTrue(encoder.avccToAnnexB(raw).contentEquals(raw))
    }
}
