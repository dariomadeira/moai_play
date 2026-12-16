package com.infomak.moai.play

import com.limelight.nvstream.input.ControllerPacket
import kotlin.test.Test
import kotlin.test.assertEquals

class GamepadsTest {
    @Test
    fun `los ejes no se pasan de rango`() {
        assertEquals(Short.MAX_VALUE, Gamepads.axis(1.5f))
        assertEquals((-Short.MAX_VALUE).toShort(), Gamepads.axis(-1.5f))
        assertEquals(255, Gamepads.trigger(1f).toInt() and 0xFF)
        assertEquals(0, Gamepads.trigger(-1f).toInt())
    }

    @Test
    fun `la cruceta suelta la dirección anterior y no toca los demás botones`() {
        val held = ControllerPacket.A_FLAG or ControllerPacket.LEFT_FLAG
        assertEquals(ControllerPacket.A_FLAG or ControllerPacket.RIGHT_FLAG, Gamepads.hatButtons(held, 1f, 0f))
        assertEquals(ControllerPacket.A_FLAG, Gamepads.hatButtons(held, 0f, 0f))
    }
}
