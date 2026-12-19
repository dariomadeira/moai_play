package com.infomak.moai.play.contract

import android.app.Activity
import android.content.Context
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface

/**
 * Contrato de Moai Play (v1): jugar en el TV los juegos de la PC.
 *
 * Vive igual en Moai3 (host) y en `moai_play` (compileOnly). Los datos van
 * como texto JSON. Todo lo que usa la red bloquea: llamarlo fuera del hilo
 * principal.
 */
interface IPcPlayPlugin {
    fun contractVersion(): Int

    fun pluginVersion(): String

    fun init(context: Context)

    /** PCs que se anuncian en la red: `{"hosts":[{"address","port","name"}]}`. */
    fun discover(timeoutMs: Long): String

    /** `{"uuid","name","paired","runningAppId"}`. */
    fun hostInfo(address: String, port: Int): String

    /** Espera a que se escriba [pin] en la PC. `{"state":"PAIRED|PIN_WRONG|FAILED|ALREADY_IN_PROGRESS"}`. */
    fun pair(address: String, port: Int, pin: String): String

    /**
     * Aborta el [pair] en curso para que no quede bloqueado esperando el PIN
     * cuando el usuario cancela en el TV. Cuerpo por defecto para no romper un
     * plugin que todavía no lo implemente; no hace nada si no hay nada en curso.
     */
    fun cancelPair() {}

    /** `{"apps":[{"id","uuid","name"}]}`. */
    fun apps(address: String, port: Int): String

    /**
     * Abre [optionsJson] = `{"address","port","appId","appUuid","appName","width",
     * "height","fps","bitrateKbps"}` y dibuja en [surface].
     */
    fun start(activity: Activity, surface: Surface, optionsJson: String, listener: Listener)

    /** `true` si el evento era de un mando y ya se mandó a la PC. */
    fun onKey(event: KeyEvent): Boolean

    fun onMotion(event: MotionEvent): Boolean

    /** Prende o apaga los números que llegan por [Listener.onStats]. */
    fun setStatsEnabled(enabled: Boolean)

    /** Corta la transmisión; el juego sigue abierto en la PC. */
    fun stop()

    /** Los avisos llegan desde cualquier hilo. */
    interface Listener {
        fun onStarted()

        /** Terminó sola o no pudo empezar. [error] es `null` si la PC cerró el juego. */
        fun onStopped(error: String?)

        fun onStats(text: String)

        /** Select + Start apretados un segundo. */
        fun onExitRequested()
    }

    companion object {
        const val CONTRACT_VERSION = 1
        const val ENTRY_CLASS = "com.infomak.moai.play.MoaiPlayPlugin"
    }
}
