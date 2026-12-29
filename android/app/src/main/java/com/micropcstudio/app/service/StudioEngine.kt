package com.micropcstudio.app.service

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.util.Log
import androidx.core.content.ContextCompat
import com.micropcstudio.app.audio.AndroidCaptureFactory
import com.micropcstudio.app.audio.AudioProbe
import com.micropcstudio.app.audio.DeviceCaps
import com.micropcstudio.app.core.Connection
import com.micropcstudio.app.core.SessionHandler
import com.micropcstudio.app.core.SessionResult
import com.micropcstudio.app.core.StreamPolicy
import com.micropcstudio.app.core.StreamTelemetry
import com.micropcstudio.app.core.TcpConnection
import com.micropcstudio.app.core.TransportKind
import com.micropcstudio.app.data.Settings
import com.micropcstudio.app.data.SettingsStore
import com.micropcstudio.app.data.StudioMode
import com.micropcstudio.app.protocol.Auth
import com.micropcstudio.app.protocol.Proto
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID

enum class Phase { IDLE, LISTENING, CONNECTED, STREAMING }

/** Estado completo que observa la interfaz. */
data class UiState(
    val phase: Phase = Phase.IDLE,
    val transport: TransportKind? = null,
    val status: String = "Desconectado",
    val detail: String = "Pulsa CONECTAR POR USB o CONECTAR POR BLUETOOTH para empezar.",
    val pin: String? = null,
    val armed: Boolean = false,
    val clientName: String? = null,
    val telemetry: StreamTelemetry = StreamTelemetry(),
    val reconnectCount: Int = 0,
    val adbEnabled: Boolean? = null,
    val usbPowered: Boolean = false,
    val btTargetName: String? = null,
    val caps: DeviceCaps? = null,
    val authBlocked: Boolean = false,
)

/** Adaptador RFCOMM de BluetoothSocket a la abstracción Connection. */
class BtConnection(private val socket: BluetoothSocket) : Connection {
    override fun inputStream(): InputStream = socket.inputStream
    override fun outputStream(): OutputStream = socket.outputStream
    // BluetoothSocket no ofrece setSoTimeout en la API pública de Android.
    // Los timeouts de handshake y de sesión los aplica el watchdog de SessionHandler.
    override fun setTimeout(ms: Int) = Unit

    override fun close() {
        try {
            socket.close()
        } catch (_: Exception) {
        }
    }
}

/**
 * Motor único de MicroPC Studio: mantiene el estado, los servidores de escucha
 * (TCP loopback para USB/adb y RFCOMM para Bluetooth), la sesión activa y el wakelock.
 * Vive mientras viva el proceso; el servicio en primer plano lo mantiene vivo.
 */
class StudioEngine(private val app: Context) {

    val settingsStore = SettingsStore(app)
    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    private val _events = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val events = _events.asSharedFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()

    @Volatile private var generation = 0
    @Volatile private var activeTransport: TransportKind? = null
    @Volatile private var currentPin: String = ""
    @Volatile private var currentSession: SessionHandler? = null
    @Volatile private var currentSocket: Connection? = null
    private var serverSocket: ServerSocket? = null
    private var btServerSocket: BluetoothServerSocket? = null
    private var transportJob: Job? = null
    @Volatile private var caps: DeviceCaps? = null
    @Volatile private var armedFlag = false
    @Volatile private var sessionStreaming = false
    @Volatile private var attemptsLeft: Int = Proto.MAX_AUTH_ATTEMPTS
    private var wakeLock: PowerManager.WakeLock? = null

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            refreshUsbInfo()
        }
    }

    init {
        try {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_POWER_CONNECTED)
                addAction(Intent.ACTION_POWER_DISCONNECTED)
            }
            ContextCompat.registerReceiver(app, usbReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        } catch (_: Exception) {
        }
        refreshUsbInfo()
    }

    // ------------------------------------------------------------------
    // API pública (hilo de UI / servicio)
    // ------------------------------------------------------------------

    fun startUsb(armed: Boolean = false) {
        synchronized(lock) {
            stopLocked()
            generation++
            val gen = generation
            val pin = Auth.generatePin()
            currentPin = pin
            armedFlag = armed
            attemptsLeft = Proto.MAX_AUTH_ATTEMPTS
            activeTransport = TransportKind.USB
            refreshUsbInfo()
            settingsStore.update { it.copy(lastTransport = "usb") }
            _state.update {
                it.copy(
                    phase = Phase.LISTENING, transport = TransportKind.USB,
                    status = "Esperando conexión USB",
                    detail = "Conecta el cable y ejecuta el receptor en el PC. El receptor hará «adb reverse» y se conectará al teléfono.",
                    pin = pin, armed = armed, clientName = null, telemetry = StreamTelemetry(),
                    reconnectCount = 0, btTargetName = null, authBlocked = false,
                )
            }
            transportJob = scope.launch { usbLoop(gen, pin) }
            scope.launch { ensureCaps(gen) }
        }
    }

    fun startBluetooth(mac: String, name: String, armed: Boolean = false) {
        if (!hasBluetoothConnectPermission()) {
            emitEvent("Falta el permiso de Bluetooth. Pulsa CONECTAR POR BLUETOOTH para concederlo.")
            return
        }
        val adapter = try {
            BluetoothAdapter.getDefaultAdapter()
        } catch (e: SecurityException) {
            null
        }
        if (adapter == null) {
            emitEvent("Este teléfono no tiene Bluetooth Classic disponible.")
            return
        }
        val enabled = try {
            adapter.isEnabled
        } catch (e: SecurityException) {
            false
        }
        if (!enabled) {
            emitEvent("Activa Bluetooth antes de conectar.")
            return
        }
        synchronized(lock) {
            stopLocked()
            generation++
            val gen = generation
            val pin = Auth.generatePin()
            currentPin = pin
            armedFlag = armed
            attemptsLeft = Proto.MAX_AUTH_ATTEMPTS
            activeTransport = TransportKind.BLUETOOTH
            settingsStore.update { it.copy(lastTransport = "bt", btMac = mac, btName = name) }
            _state.update {
                it.copy(
                    phase = Phase.LISTENING, transport = TransportKind.BLUETOOTH,
                    status = "Esperando conexión Bluetooth",
                    detail = "Empareja el teléfono con «$name» y conecta el receptor en el PC. El teléfono anuncia el servicio SPP de MicroPC Studio.",
                    pin = pin, armed = armed, clientName = null, telemetry = StreamTelemetry(),
                    reconnectCount = 0, btTargetName = name, authBlocked = false,
                )
            }
            transportJob = scope.launch { btLoop(gen, pin, mac) }
            scope.launch { ensureCaps(gen) }
        }
    }

    /** Botón ACTIVAR MICRÓFONO. */
    fun arm() {
        val st = _state.value
        when (st.phase) {
            Phase.IDLE -> {
                val s = settingsStore.current
                if (s.lastTransport == "bt" && !s.btMac.isNullOrBlank() && hasBluetoothConnectPermission() && isBluetoothEnabled()) {
                    startBluetooth(s.btMac, s.btName ?: "PC", armed = true)
                } else {
                    startUsb(armed = true)
                }
            }
            Phase.LISTENING -> {
                armedFlag = true
                _state.update {
                    it.copy(
                        armed = true,
                        detail = "Micrófono armado. Cuando el receptor se conecte y autentique, la transmisión iniciará automáticamente.",
                    )
                }
            }
            Phase.CONNECTED -> {
                armedFlag = true
                _state.update { it.copy(armed = true) }
                currentSession?.startStreamFromPhone()
            }
            Phase.STREAMING -> emitEvent("El micrófono ya está transmitiendo")
        }
    }

    /** Detener todo: stream, conexión, escucha y servicio en primer plano. */
    fun stopAll() {
        synchronized(lock) { stopLocked() }
        resetToIdle()
        stopService()
    }

    /** Llamado por StudioService.onDestroy(): no vuelve a llamar a stopService. */
    fun shutdown() {
        synchronized(lock) { stopLocked() }
        resetToIdle()
    }

    fun updateSettings(transform: (Settings) -> Settings) {
        val before = settingsStore.current
        settingsStore.update(transform)
        val after = settingsStore.current
        val gainChanged = before.effectiveGainDb != after.effectiveGainDb
        if (gainChanged) {
            currentSession?.updateGain(after.effectiveGainDb.toFloat())
        }
        val structuralChanged = before.effectiveFrameMs != after.effectiveFrameMs ||
            before.effectiveBufferFrames != after.effectiveBufferFrames ||
            before.effectiveSource != after.effectiveSource ||
            before.effectiveBtPcm != after.effectiveBtPcm ||
            before.effectiveUse24Bit != after.effectiveUse24Bit
        if (structuralChanged && _state.value.phase == Phase.STREAMING) {
            emitEvent("Los cambios de formato se aplicarán en la próxima transmisión")
        }
        if (after.effectiveUse24Bit && caps?.supports24Bit != true) {
            emitEvent("Este dispositivo no expone captura PCM de 24 bits; se usará PCM de 16 bits")
        }
    }

    fun emitEvent(message: String) {
        _events.tryEmit(message)
    }

    fun refreshUsbInfo() {
        val adb = isAdbEnabled()
        val powered = isUsbPowered()
        _state.update { it.copy(adbEnabled = adb, usbPowered = powered) }
    }

    fun isAdbEnabled(): Boolean = try {
        android.provider.Settings.Global.getInt(app.contentResolver, android.provider.Settings.Global.ADB_ENABLED, 0) == 1
    } catch (e: Exception) {
        false
    }

    private fun isUsbPowered(): Boolean = try {
        val intent = app.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        (intent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
    } catch (e: Exception) {
        false
    }

    // ------------------------------------------------------------------
    // Internos
    // ------------------------------------------------------------------

    private fun resetToIdle() {
        _state.update {
            UiState(
                phase = Phase.IDLE, transport = null, status = "Desconectado",
                detail = "Pulsa CONECTAR POR USB o CONECTAR POR BLUETOOTH para empezar.",
                caps = it.caps, adbEnabled = it.adbEnabled, usbPowered = it.usbPowered,
            )
        }
    }

    /** Debe llamarse con lock tomado. */
    private fun stopLocked() {
        generation++
        activeTransport = null
        val s = currentSession
        currentSession = null
        val c = currentSocket
        currentSocket = null
        try {
            s?.shutdown("Detenido por el usuario")
        } catch (_: Exception) {
        }
        try {
            c?.close()
        } catch (_: Exception) {
        }
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
        try {
            btServerSocket?.close()
        } catch (_: Exception) {
        }
        btServerSocket = null
        try {
            transportJob?.cancel()
        } catch (_: Exception) {
        }
        transportJob = null
        releaseWakeLock()
        sessionStreaming = false
        currentPin = ""
        armedFlag = false
    }

    private fun stopService() {
        try {
            app.stopService(Intent(app, StudioService::class.java))
        } catch (_: Exception) {
        }
    }

    private fun ensureCaps(gen: Int) {
        if (caps != null) {
            if (gen == generation) _state.update { it.copy(caps = caps) }
            return
        }
        val c = try {
            AudioProbe.probe()
        } catch (e: Exception) {
            DeviceCaps(listOf(Proto.DEFAULT_SAMPLE_RATE), false, false, false, "Sondeo no disponible: ${e.message ?: "error"}")
        }
        caps = c
        if (gen == generation) {
            _state.update { it.copy(caps = c) }
        }
    }

    private fun buildPolicy(s: Settings): StreamPolicy {
        val use24 = s.effectiveUse24Bit && caps?.supports24Bit == true
        return StreamPolicy(
            defaultCodecUsb = if (use24) Proto.CODEC_PCM24 else Proto.CODEC_PCM16,
            defaultCodecBt = Proto.CODEC_IMA_ADPCM,
            btPcmAllowed = s.effectiveBtPcm,
            pcm24Allowed = use24,
            defaultFrameMs = s.effectiveFrameMs,
        )
    }

    private suspend fun usbLoop(gen: Int, pin: String) {
        var ss: ServerSocket? = null
        try {
            ss = ServerSocket()
            ss.reuseAddress = true
            ss.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), Proto.DEFAULT_PORT))
            synchronized(lock) {
                if (gen != generation) {
                    ss.close()
                    return
                }
                serverSocket = ss
            }
            while (scope.isActive && gen == generation) {
                val sock: Socket = try {
                    ss.accept()
                } catch (e: Exception) {
                    if (gen != generation) break
                    throw e
                }
                handleConnection(TcpConnection(sock), TransportKind.USB, gen, pin)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (gen == generation) {
                Log.w(TAG, "USB loop error", e)
                synchronized(lock) { activeTransport = null }
                _state.update {
                    it.copy(
                        phase = Phase.IDLE, status = "No se pudo abrir el canal USB", pin = null,
                        detail = "No se pudo escuchar en 127.0.0.1:${Proto.DEFAULT_PORT} (${e.message ?: "error"}). Pulsa CONECTAR POR USB para reintentar.",
                    )
                }
                stopService()
            }
        } finally {
            try {
                ss?.close()
            } catch (_: Exception) {
            }
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun btLoop(gen: Int, pin: String, mac: String) {
        val adapter = BluetoothAdapter.getDefaultAdapter() ?: return
        val uuid = UUID.fromString(Proto.SPP_UUID)
        while (scope.isActive && gen == generation) {
            var server: BluetoothServerSocket? = null
            try {
                server = try {
                    adapter.listenUsingRfcommWithServiceRecord(Proto.SERVICE_NAME, uuid)
                } catch (e: IOException) {
                    adapter.listenUsingInsecureRfcommWithServiceRecord(Proto.SERVICE_NAME, uuid)
                }
                synchronized(lock) {
                    if (gen != generation) {
                        server.close()
                        return
                    }
                    btServerSocket = server
                }
                while (scope.isActive && gen == generation) {
                    val sock: BluetoothSocket = server.accept()
                    val remote = try {
                        sock.remoteDevice.address
                    } catch (e: Exception) {
                        null
                    }
                    if (remote == null || !remote.equals(mac, ignoreCase = true)) {
                        // Solo se acepta la computadora seleccionada por el usuario.
                        try {
                            sock.close()
                        } catch (_: Exception) {
                        }
                        continue
                    }
                    handleConnection(BtConnection(sock), TransportKind.BLUETOOTH, gen, pin)
                    if (gen != generation) break
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: SecurityException) {
                if (gen == generation) {
                    synchronized(lock) { activeTransport = null }
                    _state.update {
                        it.copy(phase = Phase.IDLE, status = "Permiso de Bluetooth revocado", pin = null, detail = "Concede los permisos de Bluetooth y vuelve a intentarlo.")
                    }
                    stopService()
                }
                break
            } catch (e: Exception) {
                if (gen != generation) break
                Log.w(TAG, "BT loop error", e)
                _state.update { it.copy(detail = "Bluetooth: ${e.message ?: "servicio no disponible"}. Reintentando…") }
                delay(1500)
            } finally {
                try {
                    server?.close()
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun handleConnection(conn: Connection, kind: TransportKind, gen: Int, pin: String) {
        if (gen != generation) {
            conn.close()
            return
        }
        sessionStreaming = false
        currentSocket = conn
        _state.update {
            if (gen == generation) it.copy(phase = Phase.CONNECTED, status = "Autenticando…", detail = "Comprobando el código de emparejamiento…", clientName = null)
            else it
        }

        val settings = settingsStore.current
        val c = caps
        val use24 = settings.effectiveUse24Bit && c?.supports24Bit == true
        val mask = Proto.CODEC_BIT_PCM16 or Proto.CODEC_BIT_ADPCM or (if (use24) Proto.CODEC_BIT_PCM24 else 0)
        val policy = buildPolicy(settings)
        val factory = AndroidCaptureFactory(
            sourceChoice = settings.effectiveSource,
            bufferFrames = settings.effectiveBufferFrames,
            gainDb = settings.effectiveGainDb.toFloat(),
        )

        val callbacks = object : SessionHandler.SessionCallbacks {
            override fun onAuthenticated(clientName: String, sessionId: Int) {
                if (gen != generation) return
                _state.update {
                    it.copy(
                        phase = Phase.CONNECTED, status = "Conectado", clientName = clientName, authBlocked = false,
                        detail = if (armedFlag) "Receptor autenticado: $clientName · iniciando micrófono…"
                        else "Receptor autenticado: $clientName · pulsa ACTIVAR MICRÓFONO",
                    )
                }
            }

            override fun onAuthFailed(remaining: Int) {
                attemptsLeft = remaining
                if (gen != generation) return
                _state.update {
                    it.copy(detail = if (remaining > 0) "Código incorrecto. Intentos restantes: $remaining." else "Demasiados intentos fallidos.")
                }
            }

            override fun onTelemetry(t: StreamTelemetry) {
                if (gen != generation) return
                val was = sessionStreaming
                sessionStreaming = t.active
                if (t.active != was) {
                    if (t.active) acquireWakeLock() else releaseWakeLock()
                }
                _state.update { st ->
                    when {
                        t.active -> st.copy(
                            phase = Phase.STREAMING, status = "Transmitiendo", telemetry = t,
                            detail = "Enviando audio a ${st.clientName ?: "el PC"} · ${Proto.codecShortName(t.config?.codec ?: 0)} · ${t.config?.sampleRate ?: 0} Hz",
                        )
                        st.phase == Phase.STREAMING || st.phase == Phase.CONNECTED -> st.copy(
                            phase = Phase.CONNECTED, status = "Conectado", telemetry = t,
                            detail = "Receptor autenticado: ${st.clientName ?: "PC"} · listo para transmitir",
                        )
                        else -> st.copy(telemetry = t)
                    }
                }
            }
        }

        val handler = SessionHandler(
            conn = conn, transport = kind, pin = pin,
            deviceName = "${Build.MANUFACTURER} ${Build.MODEL}".trim(),
            androidVersion = "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})",
            supportedRates = c?.supportedRates ?: listOf(Proto.DEFAULT_SAMPLE_RATE),
            maxPcmBits = if (use24) 24 else 16,
            codecsMask = mask, policy = policy, factory = factory, callbacks = callbacks,
            initiallyArmed = armedFlag, attemptsLeft = attemptsLeft,
            log = { msg -> Log.d(TAG, msg) },
        )
        currentSession = handler

        val result: SessionResult = handler.run()

        synchronized(lock) {
            if (currentSession === handler) {
                currentSession = null
                currentSocket = null
            }
        }
        releaseWakeLock()
        sessionStreaming = false
        if (gen != generation) return

        if (result.authFailed) {
            if (result.attemptsExhausted) {
                blockAuth(gen)
            } else {
                _state.update {
                    it.copy(
                        phase = Phase.LISTENING, status = "Esperando conexión ${if (kind == TransportKind.USB) "USB" else "Bluetooth"}",
                        detail = "Código incorrecto. Esperando un nuevo intento del receptor…",
                        clientName = null, telemetry = StreamTelemetry(), pin = currentPin,
                    )
                }
            }
            return
        }
        if (result.authenticated) {
            _state.update {
                it.copy(
                    phase = Phase.LISTENING, status = "Esperando reconexión",
                    detail = "Se perdió la conexión (${result.reason}). Reconectando automáticamente cuando el receptor vuelva…",
                    clientName = null, telemetry = StreamTelemetry(), reconnectCount = it.reconnectCount + 1, pin = currentPin,
                )
            }
        } else {
            _state.update {
                it.copy(
                    phase = Phase.LISTENING, status = "Esperando conexión ${if (kind == TransportKind.USB) "USB" else "Bluetooth"}",
                    detail = "El receptor no completó la conexión: ${result.reason}",
                    clientName = null, telemetry = StreamTelemetry(), pin = currentPin,
                )
            }
        }
    }

    /** Tres intentos fallidos: se cierra la escucha y se invalida el PIN. */
    private fun blockAuth(gen: Int) {
        synchronized(lock) {
            if (gen != generation) return
            generation++
            activeTransport = null
            try {
                serverSocket?.close()
            } catch (_: Exception) {
            }
            serverSocket = null
            try {
                btServerSocket?.close()
            } catch (_: Exception) {
            }
            btServerSocket = null
            try {
                transportJob?.cancel()
            } catch (_: Exception) {
            }
            transportJob = null
            currentPin = ""
            armedFlag = false
        }
        _state.update {
            it.copy(
                phase = Phase.IDLE, status = "Conexión bloqueada", pin = null, armed = false, clientName = null,
                telemetry = StreamTelemetry(), authBlocked = true,
                detail = "Demasiados intentos fallidos. Pulsa CONECTAR POR USB o BLUETOOTH para generar un código nuevo.",
            )
        }
        stopService()
    }

    @SuppressLint("WakelockTimeout")
    private fun acquireWakeLock() {
        try {
            if (wakeLock == null) {
                val pm = app.getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MicroPCStudio:capture")
                wakeLock?.setReferenceCounted(false)
            }
            if (wakeLock?.isHeld != true) wakeLock?.acquire()
        } catch (_: Exception) {
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {
        }
    }

    private fun hasBluetoothConnectPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            app.checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) == android.content.pm.PackageManager.PERMISSION_GRANTED
        } else true
    }

    private fun isBluetoothEnabled(): Boolean = try {
        BluetoothAdapter.getDefaultAdapter()?.isEnabled == true
    } catch (e: SecurityException) {
        false
    }

    companion object {
        private const val TAG = "MicroPCStudio"
    }
}
