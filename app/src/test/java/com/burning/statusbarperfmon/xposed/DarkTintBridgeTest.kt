package com.burning.statusbarperfmon.xposed

import org.junit.Assert.assertEquals
import org.junit.Test

class DarkTintBridgeTest {

    @Test
    fun evaluateArgb_interpolatesAndClampsCorrectly() {
        val white = 0xFFFFFFFF.toInt()
        val black = 0xFF000000.toInt()

        assertEquals(white, DarkTintBridge.evaluateArgb(0f, white, black))
        assertEquals(black, DarkTintBridge.evaluateArgb(1f, white, black))
        assertEquals(white, DarkTintBridge.evaluateArgb(-0.5f, white, black))
        assertEquals(black, DarkTintBridge.evaluateArgb(1.5f, white, black))

        val mid = DarkTintBridge.evaluateArgb(0.5f, 0xFF000000.toInt(), 0xFF64C8FE.toInt())
        assertEquals(0xFF32647F.toInt(), mid)
    }
}
