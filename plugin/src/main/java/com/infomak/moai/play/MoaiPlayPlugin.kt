package com.infomak.moai.play

import android.app.Activity
import android.content.Context
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import com.infomak.moai.play.contract.IPcPlayPlugin
import com.limelight.binding.audio.AndroidAudioRenderer
import com.limelight.binding.crypto.AndroidCryptoProvider
import com.limelight.binding.video.MediaCodecDecoderRenderer
import com.limelight.binding.video.MediaCodecHelper
import com.limelight.nvstream.NvConnection
import com.limelight.nvstream.NvConnectionListener
import com.limelight.nvstream.StreamConfiguration
import com.limelight.nvstream.http.ComputerDetails
import com.limelight.nvstream.http.NvApp
import com.limelight.nvstream.http.NvHTTP
import com.limelight.nvstream.http.PairingManager.PairState
import com.limelight.nvstream.jni.MoonBridge
import com.limelight.nvstream.mdns.MdnsComputer
import com.limelight.nvstream.mdns.MdnsDiscoveryListener
import com.limelight.nvstream.mdns.NsdManagerDiscoveryAgent
import com.limelight.preferences.PreferenceConfiguration
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate

/** Fachada del núcleo de Artemis (GPLv3) para Moai. */
class MoaiPlayPlugin : IPcPlayPlugin {
    private lateinit var context: Context
    private val crypto by lazy { AndroidCryptoProvider(context) }
    private val prefs by lazy { context.getSharedPreferences("moai_play", Context.MODE_PRIVATE) }

    private val gamepads = Gamepads { session?.listener?.onExitRequested() }

    @Volatile
    private var session: Session? = null

    /** El `NvHTTP` del [pair] en curso, para poder abortarlo desde [cancelPair]. */
    @Volatile
    private var pairingHttp: NvHTTP? = null

    @Volatile
    private var statsEnabled = false

    override fun contractVersion() = IPcPlayPlugin.CONTRACT_VERSION

    override fun pluginVersion() = VERSION

    override fun init(context: Context) {
        this.context = context.applicationContext
        // shortcut: sin el nombre de la GPU; sólo cambia excepciones de HEVC en
        // Snapdragon y PowerVR. Pasarlo si se apunta a algo más que Chromecast.
        MediaCodecHelper.initialize(this.context, "")
    }

    override fun discover(timeoutMs: Long): String {
        val agent = NsdManagerDiscoveryAgent(context, object : MdnsDiscoveryListener {
            override fun notifyComputerAdded(computer: MdnsComputer) {}

            override fun notifyDiscoveryFailure(e: Exception) {
                Log.w(TAG, "Búsqueda de PCs", e)
            }
        })
        agent.startDiscovery(1_000)
        try {
            SystemClock.sleep(timeoutMs)
        } finally {
            agent.stopDiscovery()
        }
        val hosts = JSONArray()
        for (computer in agent.computerSet) {
            val address = computer.localAddress?.hostAddress ?: continue
            hosts.put(JSONObject().put("address", address).put("port", computer.port).put("name", computer.name))
        }
        return JSONObject().put("hosts", hosts).toString()
    }

    override fun hostInfo(address: String, port: Int): String {
        val host = connect(address, port)
        val details = host.http.getComputerDetails(host.serverInfo)
        return JSONObject()
            .put("uuid", details.uuid)
            .put("name", details.name)
            .put("paired", host.cert != null && details.pairState == PairState.PAIRED)
            .put("runningAppId", details.runningGameId)
            .toString()
    }

    override fun pair(address: String, port: Int, pin: String): String {
        val http = NvHTTP(ComputerDetails.AddressTuple(address, port), 0, CLIENT_ID, null, crypto)
        pairingHttp = http
        try {
            val info = http.getServerInfo(true)
            val manager = http.pairingManager
            val state = manager.pair(info, pin, null)
            if (state == PairState.PAIRED) {
                val uuid = http.getComputerDetails(info).uuid
                val cert = Base64.encodeToString(manager.pairedCert.encoded, Base64.NO_WRAP)
                check(prefs.edit().putString(certKey(uuid), cert).commit()) { "No se pudo guardar el emparejado" }
            }
            return JSONObject().put("state", state.name).toString()
        } finally {
            pairingHttp = null
        }
    }

    /** Aborta el [pair] en curso; si no hay ninguno, no hace nada. */
    override fun cancelPair() {
        pairingHttp?.abortPairing()
    }

    override fun apps(address: String, port: Int): String {
        val apps = JSONArray()
        for (app in connect(address, port).http.appList) {
            apps.put(JSONObject().put("id", app.appId).put("uuid", app.appUUID).put("name", app.appName))
        }
        return JSONObject().put("apps", apps).toString()
    }

    private class Host(val http: NvHTTP, val serverInfo: String, val cert: X509Certificate?)

    /** El certificado se busca por la identidad de la PC: su IP puede cambiar. */
    private fun connect(address: String, port: Int): Host {
        val tuple = ComputerDetails.AddressTuple(address, port)
        val open = NvHTTP(tuple, 0, CLIENT_ID, null, crypto)
        val openInfo = open.getServerInfo(true)
        val cert = prefs.getString(certKey(open.getComputerDetails(openInfo).uuid), null)?.let(::decodeCert)
            ?: return Host(open, openInfo, null)
        val secure = NvHTTP(tuple, open.getHttpsPort(openInfo), CLIENT_ID, cert, crypto)
        return Host(secure, secure.getServerInfo(true), cert)
    }

    private fun decodeCert(text: String) = CertificateFactory.getInstance("X.509")
        .generateCertificate(ByteArrayInputStream(Base64.decode(text, Base64.NO_WRAP))) as X509Certificate

    private fun certKey(uuid: String) = "cert_$uuid"

    override fun start(activity: Activity, surface: Surface, optionsJson: String, listener: IPcPlayPlugin.Listener) {
        check(session == null) { "Ya hay una transmisión" }
        val session = Session(activity, surface, JSONObject(optionsJson), listener)
        this.session = session
        Thread({ session.open() }, "moai-play-start").start()
    }

    override fun onKey(event: KeyEvent) = session != null && gamepads.onKey(event)

    override fun onMotion(event: MotionEvent) = session != null && gamepads.onMotion(event)

    override fun setStatsEnabled(enabled: Boolean) {
        statsEnabled = enabled
        session?.config?.enablePerfOverlay = enabled
    }

    override fun stop() {
        session?.stop()
    }

    private enum class State { STARTING, STREAMING, CLOSED }

    /** Una transmisión, de [open] a [State.CLOSED]. */
    private inner class Session(
        activity: Activity,
        surface: Surface,
        private val options: JSONObject,
        val listener: IPcPlayPlugin.Listener,
    ) : NvConnectionListener {
        val config = PreferenceConfiguration().apply {
            fps = options.getInt("fps").toFloat()
            bitrate = options.getInt("bitrateKbps")
            enablePerfOverlay = statsEnabled
        }
        private val decoder = MediaCodecDecoderRenderer(
            activity, config, { Log.e(TAG, "Decodificador", it) }, 0, false, false, false, "",
            { listener.onStats(it) },
        ).apply { setRenderTarget(surface) }

        private val lock = Any()
        private var state = State.STARTING
        private var stopRequested = false
        private var connection: NvConnection? = null
        private var lastMessage: String? = null

        fun open() {
            try {
                val address = options.getString("address")
                val port = options.getInt("port")
                val host = connect(address, port)
                val cert = checkNotNull(host.cert) { "La PC no está emparejada" }
                var formats = MoonBridge.VIDEO_FORMAT_H264
                if (decoder.isHevcSupported) formats = formats or MoonBridge.VIDEO_FORMAT_H265
                val stream = StreamConfiguration.Builder()
                    .setResolution(options.getInt("width"), options.getInt("height"))
                    .setLaunchRefreshRate(config.fps)
                    .setRefreshRate(config.fps)
                    .setClientRefreshRateX100((config.fps * 100).toInt())
                    .setResolutionScaleFactor(100)
                    .setApp(
                        NvApp(
                            options.getString("appName"), options.getString("appUuid"),
                            options.getInt("appId"), false,
                        ),
                    )
                    .setBitrate(config.bitrate)
                    .setMaxPacketSize(1392)
                    .setRemoteConfiguration(StreamConfiguration.STREAM_CFG_AUTO)
                    .setSupportedVideoFormats(formats)
                    .setAttachedGamepadMask(1)
                    .setAudioConfiguration(MoonBridge.AUDIO_CONFIGURATION_STEREO)
                    .setColorSpace(decoder.preferredColorSpace)
                    .setColorRange(decoder.preferredColorRange)
                    .build()
                val connection = NvConnection(
                    context, ComputerDetails.AddressTuple(address, port),
                    host.http.getHttpsPort(host.serverInfo), CLIENT_ID, stream, crypto, cert,
                )
                synchronized(lock) {
                    if (!stopRequested) {
                        this.connection = connection
                        connection.start(AndroidAudioRenderer(context, false), decoder, this)
                        return
                    }
                }
                close(null)
            } catch (e: Exception) {
                Log.e(TAG, "No se pudo abrir", e)
                close(e.message ?: e.javaClass.simpleName)
            }
        }

        fun stop() {
            gamepads.reset()
            // El Surface se va ya: el decodificador tiene que soltarlo.
            decoder.prepareForStop()
            val streaming = synchronized(lock) {
                stopRequested = true
                state == State.STREAMING
            }
            // Arrancando no se puede cortar de verdad: se interrumpe y termina en
            // stageFailed, o en connectionStarted si ya era tarde.
            if (streaming) disconnect(null) else MoonBridge.interruptConnection()
        }

        private fun disconnect(error: String?) {
            synchronized(lock) {
                if (state != State.STREAMING) return
                state = State.CLOSED
            }
            // Avisa a la PC por la red; no puede ir en el hilo principal ni en
            // el que avisa el corte.
            Thread({
                connection?.stop()
                finish(error)
            }, "moai-play-stop").start()
        }

        /** Termina una que nunca llegó a transmitir. */
        private fun close(error: String?) {
            synchronized(lock) {
                if (state != State.STARTING) return
                state = State.CLOSED
            }
            finish(error)
        }

        private fun finish(error: String?) {
            gamepads.reset()
            session = null
            listener.onStopped(if (stopRequested) null else error)
        }

        override fun connectionStarted() {
            val cancelled = synchronized(lock) {
                state = State.STREAMING
                stopRequested
            }
            if (cancelled) {
                disconnect(null)
                return
            }
            gamepads.enabled = true
            listener.onStarted()
        }

        override fun connectionTerminated(errorCode: Int) {
            decoder.prepareForStop()
            disconnect(
                when (errorCode) {
                    MoonBridge.ML_ERROR_GRACEFUL_TERMINATION -> null
                    MoonBridge.ML_ERROR_NO_VIDEO_TRAFFIC -> "No llega video: revisá el firewall de la PC"
                    else -> "Se cortó la conexión ($errorCode)"
                },
            )
        }

        override fun stageFailed(stage: String, portFlags: Int, errorCode: Int): Boolean {
            close(lastMessage ?: "Falló: $stage ($errorCode)")
            return false
        }

        override fun displayMessage(message: String) {
            lastMessage = message
        }

        override fun displayTransientMessage(message: String) {
            Log.i(TAG, message)
        }

        override fun rumble(controllerNumber: Short, lowFreqMotor: Short, highFreqMotor: Short) =
            gamepads.rumble(
                controllerNumber.toInt(), lowFreqMotor.toInt() and 0xFFFF, highFreqMotor.toInt() and 0xFFFF,
            )

        override fun setHdrMode(enabled: Boolean, hdrMetadata: ByteArray?) = decoder.setHdrMode(enabled, hdrMetadata)

        override fun stageStarting(stage: String) {}

        override fun stageComplete(stage: String) {}

        override fun connectionStatusUpdate(connectionStatus: Int) {}

        override fun rumbleTriggers(controllerNumber: Short, leftTrigger: Short, rightTrigger: Short) {}

        override fun setMotionEventState(controllerNumber: Short, motionType: Byte, reportRateHz: Short) {}

        override fun setControllerLED(controllerNumber: Short, r: Byte, g: Byte, b: Byte) {}
    }

    private companion object {
        const val TAG = "MoaiPlay"
        const val VERSION = "0.1.1"

        /** El mismo en todos los clientes Moonlight: la identidad real es el certificado. */
        const val CLIENT_ID = "0123456789ABCDEF"
    }
}
