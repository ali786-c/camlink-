package com.zedgehost.camlink

import com.zedgehost.camlink.qr.QrCode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class QrCodeTest {

    @Test
    fun pairingStringFitsAndHasFinderPatterns() {
        val qr = QrCode.encodeText("camlink://192.168.1.5:19377?token=abcd1234")
        // 42 bytes = 348 bits incl. mode/length -> exactly 44 data codewords,
        // so it fits version 3 (29x29 modules) and no smaller version.
        assertEquals(3, qr.version)
        assertEquals(29, qr.size)
        // Top-left finder pattern: 7x7, outer ring dark, centre dark.
        assertTrue(qr.getModule(0, 0))
        assertTrue(qr.getModule(3, 3))
        assertFalse(qr.getModule(1, 1))
        // Top-right and bottom-left finder patterns present too.
        assertTrue(qr.getModule(qr.size - 1, 0))
        assertTrue(qr.getModule(0, qr.size - 1))
        // Out of bounds reads as light.
        assertFalse(qr.getModule(-1, 0))
        assertFalse(qr.getModule(qr.size, 0))
    }

    @Test
    fun shortTextUsesVersion1() {
        val qr = QrCode.encodeText("hi")
        assertEquals(1, qr.version)
        assertEquals(21, qr.size)
    }

    @Test(expected = IllegalArgumentException::class)
    fun tooLongTextIsRejected() {
        QrCode.encodeText("x".repeat(200))
    }
}
