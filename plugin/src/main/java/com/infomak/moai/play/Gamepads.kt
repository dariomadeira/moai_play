package com.infomak.moai.play

import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import com.limelight.nvstream.input.ControllerPacket
import com.limelight.nvstream.jni.MoonBridge
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max

/**
 * Mandos del TV → mandos de Xbox en la PC. Hasta 4, en el orden en que se
 * usan. Eventos en el hilo principal.
 *
 * shortcut: sin giroscopio, panel táctil ni mandos USB que Android no
 * reconoce; si hacen falta, portar ControllerHandler de Artemis.
 */
class Gamepads(private val onExitRequested: () -> Unit) {
    private class Pad(val number: Int) {
        var buttons = 0
        var leftTrigger = 0f
        var rightTrigger = 0f
        var lx = 0f
        var ly = 0f
        var rx = 0f
        var ry = 0f
    }

    private val main = Handler(Looper.getMainLooper())
    private val pads = LinkedHashMap<Int, Pad>()
    private val exit = Runnable { onExitRequested() }

    /** Sólo se manda a la PC entre que arranca y se corta la transmisión. */
    @Volatile
    var enabled = false

    fun onKey(event: KeyEvent): Boolean {
        val device = event.device ?: return false
        if (!isGamepad(device)) return false
        val pad = padFor(device) ?: return true
        val down = event.action == KeyEvent.ACTION_DOWN
        when (event.keyCode) {
            // Gatillos digitales, en mandos que no los mandan como eje.
            KeyEvent.KEYCODE_BUTTON_L2 -> if (!hasLeftTrigger(device)) pad.leftTrigger = if (down) 1f else 0f
            KeyEvent.KEYCODE_BUTTON_R2 -> if (!hasRightTrigger(device)) pad.rightTrigger = if (down) 1f else 0f
            else -> {
                val flag = buttonFlag(event.keyCode)
                // Volumen y demás teclas del sistema no son del juego.
                if (flag == 0) return false
                pad.buttons = if (down) pad.buttons or flag else pad.buttons and flag.inv()
            }
        }
        if (event.repeatCount == 0) send(pad)
        watchExit(pad)
        return true
    }

    fun onMotion(event: MotionEvent): Boolean {
        if (!event.isFromSource(InputDevice.SOURCE_JOYSTICK)) return false
        val device = event.device ?: return false
        if (!isGamepad(device)) return false
        val pad = padFor(device) ?: return true

        stick(event.getAxisValue(MotionEvent.AXIS_X), event.getAxisValue(MotionEvent.AXIS_Y)) { x, y ->
            pad.lx = x
            pad.ly = y
        }
        // Stick derecho en Z/RZ (casi todos) o RX/RY (los que usan Z/RZ de gatillo).
        val rightOnZ = !usesZForTriggers(device)
        stick(
            event.getAxisValue(if (rightOnZ) MotionEvent.AXIS_Z else MotionEvent.AXIS_RX),
            event.getAxisValue(if (rightOnZ) MotionEvent.AXIS_RZ else MotionEvent.AXIS_RY),
        ) { x, y ->
            pad.rx = x
            pad.ry = y
        }
        if (hasLeftTrigger(device)) {
            pad.leftTrigger = if (rightOnZ) {
                max(event.getAxisValue(MotionEvent.AXIS_LTRIGGER), event.getAxisValue(MotionEvent.AXIS_BRAKE))
            } else {
                event.getAxisValue(MotionEvent.AXIS_Z)
            }
        }
        if (hasRightTrigger(device)) {
            pad.rightTrigger = if (rightOnZ) {
                max(event.getAxisValue(MotionEvent.AXIS_RTRIGGER), event.getAxisValue(MotionEvent.AXIS_GAS))
            } else {
                event.getAxisValue(MotionEvent.AXIS_RZ)
            }
        }
        if (device.getMotionRange(MotionEvent.AXIS_HAT_X, event.source) != null) {
            pad.buttons = hatButtons(
                pad.buttons,
                event.getAxisValue(MotionEvent.AXIS_HAT_X),
                event.getAxisValue(MotionEvent.AXIS_HAT_Y),
            )
        }
        send(pad)
        return true
    }

    fun rumble(number: Int, low: Int, high: Int) {
        main.post {
            val id = pads.entries.firstOrNull { it.value.number == number }?.key ?: return@post
            val vibrator = InputDevice.getDevice(id)?.vibrator ?: return@post
            if (!vibrator.hasVibrator()) return@post
            // 16 bits por motor → un solo motor de 8 bits.
            val strength = max(low, high) shr 8
            if (strength == 0) {
                vibrator.cancel()
            } else {
                // La PC avisa cada cambio; el tope es por si se corta la red.
                vibrator.vibrate(VibrationEffect.createOneShot(5_000, strength))
            }
        }
    }

    /** Suelta todo, para que no quede un botón apretado en la próxima partida. */
    fun reset() {
        enabled = false
        main.post {
            main.removeCallbacks(exit)
            pads.keys.forEach { InputDevice.getDevice(it)?.vibrator?.cancel() }
            pads.clear()
        }
    }

    private fun padFor(device: InputDevice): Pad? {
        pads[device.id]?.let { return it }
        // Un mando que se apagó deja su lugar libre.
        pads.keys.filter { InputDevice.getDevice(it) == null }.forEach(pads::remove)
        val number = (0 until MAX_PADS).firstOrNull { n -> pads.values.none { it.number == n } } ?: return null
        return Pad(number).also { pads[device.id] = it }
    }

    private fun activeMask(): Int = pads.values.fold(0) { mask, pad -> mask or (1 shl pad.number) }

    private fun send(pad: Pad) {
        if (!enabled) return
        MoonBridge.sendMultiControllerInput(
            pad.number.toShort(), activeMask().toShort(), pad.buttons,
            trigger(pad.leftTrigger), trigger(pad.rightTrigger),
            // En la PC, arriba es positivo.
            axis(pad.lx), axis(-pad.ly), axis(pad.rx), axis(-pad.ry),
        )
    }

    private fun watchExit(pad: Pad) {
        main.removeCallbacks(exit)
        if (pad.buttons and EXIT_COMBO == EXIT_COMBO) main.postDelayed(exit, 1_000)
    }

    companion object {
        private const val MAX_PADS = 4
        private const val DEAD_ZONE = 0.1f
        private const val EXIT_COMBO = ControllerPacket.PLAY_FLAG or ControllerPacket.BACK_FLAG

        private const val DPAD_X = ControllerPacket.LEFT_FLAG or ControllerPacket.RIGHT_FLAG
        private const val DPAD_Y = ControllerPacket.UP_FLAG or ControllerPacket.DOWN_FLAG

        /** Por los botones, no por el tipo: hay controles remotos que se anuncian como mando. */
        fun isGamepad(device: InputDevice): Boolean {
            val face = device.hasKeys(
                KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_BUTTON_B,
                KeyEvent.KEYCODE_BUTTON_X, KeyEvent.KEYCODE_BUTTON_Y,
            ).count { it }
            return face >= 3 || (face >= 2 && device.supportsSource(InputDevice.SOURCE_JOYSTICK))
        }

        private fun hasAxis(device: InputDevice, axis: Int) =
            device.getMotionRange(axis, InputDevice.SOURCE_JOYSTICK) != null

        private fun hasPedals(device: InputDevice) =
            hasAxis(device, MotionEvent.AXIS_LTRIGGER) || hasAxis(device, MotionEvent.AXIS_BRAKE) ||
                hasAxis(device, MotionEvent.AXIS_RTRIGGER) || hasAxis(device, MotionEvent.AXIS_GAS)

        private fun usesZForTriggers(device: InputDevice) =
            !hasPedals(device) && hasAxis(device, MotionEvent.AXIS_RX) && hasAxis(device, MotionEvent.AXIS_RY)

        private fun hasLeftTrigger(device: InputDevice) = hasPedals(device) || usesZForTriggers(device)

        private fun hasRightTrigger(device: InputDevice) = hasPedals(device) || usesZForTriggers(device)

        private inline fun stick(x: Float, y: Float, set: (Float, Float) -> Unit) =
            if (hypot(x, y) < DEAD_ZONE) set(0f, 0f) else set(x, y)

        fun axis(value: Float): Short = (value.coerceIn(-1f, 1f) * Short.MAX_VALUE).toInt().toShort()

        fun trigger(value: Float): Byte = (value.coerceIn(0f, 1f) * 255).toInt().toByte()

        fun hatButtons(buttons: Int, x: Float, y: Float): Int {
            var result = buttons and (DPAD_X or DPAD_Y).inv()
            if (abs(x) > 0.5f) result = result or if (x < 0) ControllerPacket.LEFT_FLAG else ControllerPacket.RIGHT_FLAG
            if (abs(y) > 0.5f) result = result or if (y < 0) ControllerPacket.UP_FLAG else ControllerPacket.DOWN_FLAG
            return result
        }

        fun buttonFlag(keyCode: Int): Int = when (keyCode) {
            KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_DPAD_CENTER -> ControllerPacket.A_FLAG
            KeyEvent.KEYCODE_BUTTON_B -> ControllerPacket.B_FLAG
            KeyEvent.KEYCODE_BUTTON_X -> ControllerPacket.X_FLAG
            KeyEvent.KEYCODE_BUTTON_Y -> ControllerPacket.Y_FLAG
            KeyEvent.KEYCODE_DPAD_UP -> ControllerPacket.UP_FLAG
            KeyEvent.KEYCODE_DPAD_DOWN -> ControllerPacket.DOWN_FLAG
            KeyEvent.KEYCODE_DPAD_LEFT -> ControllerPacket.LEFT_FLAG
            KeyEvent.KEYCODE_DPAD_RIGHT -> ControllerPacket.RIGHT_FLAG
            KeyEvent.KEYCODE_BUTTON_L1 -> ControllerPacket.LB_FLAG
            KeyEvent.KEYCODE_BUTTON_R1 -> ControllerPacket.RB_FLAG
            KeyEvent.KEYCODE_BUTTON_THUMBL -> ControllerPacket.LS_CLK_FLAG
            KeyEvent.KEYCODE_BUTTON_THUMBR -> ControllerPacket.RS_CLK_FLAG
            KeyEvent.KEYCODE_BUTTON_START, KeyEvent.KEYCODE_MENU -> ControllerPacket.PLAY_FLAG
            KeyEvent.KEYCODE_BUTTON_SELECT, KeyEvent.KEYCODE_BACK -> ControllerPacket.BACK_FLAG
            KeyEvent.KEYCODE_BUTTON_MODE -> ControllerPacket.SPECIAL_BUTTON_FLAG
            else -> 0
        }
    }
}
