package com.micropcstudio.app.core

import com.micropcstudio.app.protocol.Auth
import com.micropcstudio.app.protocol.AuthFail
import com.micropcstudio.app.protocol.AuthOk
import com.micropcstudio.app.protocol.Challenge
import com.micropcstudio.app.protocol.ErrorMsg
import com.micropcstudio.app.protocol.Frame
import com.micropcstudio.app.protocol.FrameReader
import com.micropcstudio.app.protocol.FrameWriter
import com.micropcstudio.app.protocol.Frames
import com.micropcstudio.app.protocol.Hello
import com.micropcstudio.app.protocol.ImaAdpcmEncoder
import com.micropcstudio.app.protocol.Ping
import com.micropcstudio.app.protocol.Pong
import com.micropcstudio.app.protocol.Proto
import com.micropcstudio.app.protocol.ProtocolException
import com.micropcstudio.app.protocol.Stats
import com.micropcstudio.app.protocol.StartRequest
import com.micropcstudio.app.protocol.Stopped
import com.micropcstudio.app.protocol.StreamConfig
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt

/**
 * Maneja UNA conexión de receptor (TCP sobre USB/adb o RFCOMM Bluetooth):
 * handshake -> autenticación HMAC -> negociación -> streaming -> heartbeat -> cierre.
 *
 * Es Kotlin/JVM puro (no usa clases de Android), de modo que los tests JVM pueden
 * ejercitarlo de extremo a extremo contra el mismo receptor Python que se usa en Windows.
 *
 * callbacks se invocan desde hilos internos (nunca desde el hilo principal de Android).
 */
class SessionHandler(
    private val conn: Connection,
    private val transport: TransportKind,
    private val pin: String,
    private val deviceName: String,
    private val androidVersion: String,
    private val supportedRates: List<Int>,
    private val maxPcmBits: Int,
    private val codecsMask: Int,
    private val policy: StreamPolicy,
    private val factory: CaptureFactory,
    private val callbacks: SessionCallbacks,
    private val initiallyArmed: Boolean = false,
    private var attemptsLeft: Int = Proto.MAX_AUTH_ATTEMPTS,
    private val log: (String) -> Unit = {},
) {
    interface SessionCallbacks {
        fun onAuthenticated(clientName: String, sessionId: Int)
        fun onAuthFailed(attemptsLeft: Int)
        fun onTelemetry(t: StreamTelemetry)
    }

    private val reader = FrameReader(conn.inputStream())
    private val writer = FrameWriter(conn.outputStream())
    private val sessionId: Int = (java.security.SecureRandom().nextInt() and 0x7FFFFFFF).let { if (it == 0) 1 else it }

    @Volatile private var closed = false
    @Volatile private var authenticated = false
    @Volatile private var stream: ActiveStream? = null
    @Volatile private var abortReason: String? = null
    @Volatile private var lastRttUs: Long = -1L
    private var pingSeq = 0
    private var heartbeatThread: Thread? = null
    private var watchdogThread: Thread? = null
    @Volatile private var lastRxNanos: Long = 0L
    @Volatile private var handshakeDeadlineNanos: Long = 0L
    private val stateLock = Any()

    fun run(): SessionResult {
        var reason = "Conexión cerrada"
        var authFailed = false
        var exhausted = false
        try {
            lastRxNanos = System.nanoTime()
            handshakeDeadlineNanos = lastRxNanos + Proto.HANDSHAKE_TIMEOUT_MS * 1_000_000L
            startWatchdog()
            conn.setTimeout(Proto.HANDSHAKE_TIMEOUT_MS)

            // 1. HELLO del receptor
            val helloFrame = reader.readFrame() ?: return SessionResult("El receptor cerró la conexión", false)
            lastRxNanos = System.nanoTime()
            if (helloFrame.type != Proto.T_HELLO) {
                sendError(Proto.ERR_INVALID_STATE, "Se esperaba HELLO como primer mensaje")
                return SessionResult("Mensaje inicial inválido", false)
            }
            val hello = Hello.decode(helloFrame.payload)
            if (hello.authMethod != 1) {
                sendError(Proto.ERR_BAD_FRAME, "Método de autenticación no soportado")
                return SessionResult("Método de autenticación no soportado", false)
            }
            log("HELLO de '${hello.clientName}' v${hello.clientVersion}")

            // 2. CHALLENGE
            val nonce = Auth.randomBytes(16)
            val salt = Auth.randomBytes(16)
            val challenge = Challenge(
                nonce = nonce, salt = salt, iterations = Proto.AUTH_ITERATIONS,
                transport = transport.wire, deviceName = deviceName, androidVersion = androidVersion,
                nativeSampleRate = supportedRates.firstOrNull() ?: Proto.DEFAULT_SAMPLE_RATE,
                maxPcmBits = maxPcmBits, codecsMask = codecsMask,
            )
            writer.write(Proto.T_CHALLENGE, challenge.encode())

            // 3. AUTH del receptor
            val authFrame = reader.readFrame() ?: return SessionResult("El receptor cerró durante la autenticación", false)
            lastRxNanos = System.nanoTime()
            if (authFrame.type != Proto.T_AUTH || authFrame.payload.size != 32) {
                sendError(Proto.ERR_INVALID_STATE, "Se esperaba AUTH")
                return SessionResult("Autenticación inválida", false)
            }
            val key = Auth.deriveKey(pin, salt, Proto.AUTH_ITERATIONS)
            val expected = Auth.receiverProof(key, nonce)
            if (!Auth.constantTimeEquals(expected, authFrame.payload)) {
                attemptsLeft--
                authFailed = true
                exhausted = attemptsLeft <= 0
                writer.write(Proto.T_AUTH_FAIL, AuthFail(1, "Código de emparejamiento incorrecto").encode())
                callbacks.onAuthFailed(attemptsLeft.coerceAtLeast(0))
                log("AUTH fallida; intentos restantes: ${attemptsLeft.coerceAtLeast(0)}")
                return SessionResult("Código de emparejamiento incorrecto", false, true, exhausted)
            }

            // 4. AUTH_OK
            writer.write(Proto.T_AUTH_OK, AuthOk(Auth.serverProof(key, nonce), sessionId).encode())
            authenticated = true
            lastRxNanos = System.nanoTime()
            conn.setTimeout(Proto.SESSION_TIMEOUT_MS)
            callbacks.onAuthenticated(hello.clientName.ifBlank { "Receptor" }, sessionId)
            startHeartbeat()

            // 5. Inicio iniciado por el teléfono (botón ACTIVAR MICRÓFONO pulsado antes de conectar)
            if (initiallyArmed) {
                startStreamLocked(StartRequest(), unsolicited = true)
            }

            // 6. Bucle de control
            while (!closed) {
                val frame: Frame? = try {
                    reader.readFrame()
                } catch (e: ProtocolException) {
                    sendError(e.code, e.message ?: "Trama inválida")
                    reason = e.message ?: "Trama inválida"
                    break
                } catch (e: SocketTimeoutException) {
                    reason = "Tiempo de espera agotado: el receptor no responde"
                    break
                } catch (e: IOException) {
                    reason = abortReason ?: "Conexión interrumpida"
                    break
                }
                if (frame == null) {
                    reason = "El receptor cerró la conexión"
                    break
                }
                lastRxNanos = System.nanoTime()
                try {
                    when (frame.type) {
                        Proto.T_START -> {
                            val req = StartRequest.decode(frame.payload)
                            synchronized(stateLock) {
                                val active = stream
                                if (active != null) {
                                    // Ya estamos transmitiendo: reenvío idempotente de CONFIG.
                                    writer.write(
                                        Proto.T_CONFIG, active.config.encode(),
                                        flags = if (active.unsolicited) Proto.CONFIG_FLAG_UNSOLICITED else 0
                                    )
                                } else {
                                    startStreamLocked(req, unsolicited = false)
                                }
                            }
                        }
                        Proto.T_STOP -> synchronized(stateLock) { stopStreamLocked(sendStopped = true) }
                        Proto.T_PING -> {
                            val ping = Ping.decode(frame.payload)
                            writer.write(Proto.T_PONG, Pong(ping.id, ping.timeUs, nowUs()).encode())
                        }
                        Proto.T_PONG -> {
                            val pong = Pong.decode(frame.payload)
                            val rtt = nowUs() - pong.echoTimeUs
                            if (rtt in 0..5_000_000) {
                                lastRttUs = rtt
                                stream?.lastRttUs = rtt
                            }
                        }
                        Proto.T_BYE -> {
                            reason = "El receptor finalizó la sesión"
                            break
                        }
                        Proto.T_ERROR -> {
                            val err = ErrorMsg.decode(frame.payload)
                            reason = "Error del receptor (${err.code}): ${err.message}"
                            break
                        }
                        Proto.T_HELLO, Proto.T_AUTH, Proto.T_CHALLENGE, Proto.T_AUTH_OK, Proto.T_AUTH_FAIL -> {
                            sendError(Proto.ERR_INVALID_STATE, "Mensaje fuera de secuencia")
                        }
                        else -> {
                            // Tipos desconocidos: ignorar (compatibilidad futura).
                            log("Trama desconocida ignorada: tipo 0x${frame.type.toString(16)}")
                        }
                    }
                } catch (e: ProtocolException) {
                    sendError(e.code, e.message ?: "Mensaje inválido")
                }
            }
        } catch (e: ProtocolException) {
            sendError(e.code, e.message ?: "Trama inválida")
            reason = e.message ?: "Trama inválida"
        } catch (e: SocketTimeoutException) {
            reason = if (!authenticated) "Tiempo de espera agotado durante la conexión" else "Tiempo de espera agotado"
        } catch (e: IOException) {
            reason = abortReason ?: if (!authenticated) "El receptor no completó la conexión" else "Conexión interrumpida"
        } catch (e: Exception) {
            reason = "Error interno: ${e.message ?: e.javaClass.simpleName}"
        } finally {
            cleanup()
        }
        log("Sesión terminada: $reason")
        return SessionResult(reason, authenticated, authFailed, exhausted)
    }

    /** Llamado por el motor cuando el usuario pulsa ACTIVAR MICRÓFONO con un receptor ya autenticado. */
    fun startStreamFromPhone() {
        if (!authenticated || closed) return
        try {
            synchronized(stateLock) {
                if (closed) return
                startStreamLocked(StartRequest(), unsolicited = true)
            }
        } catch (e: IOException) {
            abort("Conexión perdida al iniciar la transmisión")
        }
    }

    /** Ajuste de ganancia en caliente (no reinicia la transmisión). */
    fun updateGain(db: Float) {
        stream?.capture?.updateGain(db)
    }

    /** Cierre solicitado desde el motor (DETENER). */
    fun shutdown(reason: String = "Detenido por el usuario") {
        abort(reason)
    }

    private fun abort(reason: String) {
        if (abortReason == null) abortReason = reason
        closed = true
        try {
            conn.close()
        } catch (_: Exception) {
        }
    }

    // ---------------------------------------------------------------------
    // Streaming
    // ---------------------------------------------------------------------

    private fun startStreamLocked(req: StartRequest, unsolicited: Boolean) {
        val existing = stream
        if (existing != null) {
            writer.write(
                Proto.T_CONFIG, existing.config.encode(),
                flags = if (existing.unsolicited) Proto.CONFIG_FLAG_UNSOLICITED else 0
            )
            return
        }
        val cfg: StreamConfig = try {
            resolveConfig(req)
        } catch (e: ProtocolException) {
            sendError(e.code, e.message ?: "Formato no soportado")
            return
        }
        val spec = CaptureSpec(
            codec = cfg.codec, sampleRate = cfg.sampleRate, bits = cfg.bitsPerSample,
            frameMs = cfg.frameMs, samplesPerFrame = cfg.samplesPerFrame,
            payloadBytes = cfg.payloadBytes, rawFrameBytes = cfg.samplesPerFrame * (cfg.bitsPerSample / 8),
        )
        val capture = try {
            factory.create(spec, transport)
        } catch (e: Exception) {
            log("Fallo creando captura: ${e.message}")
            null
        }
        if (capture == null) {
            sendError(Proto.ERR_AUDIO_INIT_FAILED, "No se pudo iniciar la captura de micrófono con el formato solicitado")
            return
        }
        val active = ActiveStream(cfg, capture, unsolicited)
        stream = active
        try {
            writer.write(
                Proto.T_CONFIG, cfg.encode(),
                flags = if (unsolicited) Proto.CONFIG_FLAG_UNSOLICITED else 0
            )
        } catch (e: IOException) {
            stream = null
            capture.stop()
            throw e
        }
        active.start()
        log("Stream iniciado: ${Proto.codecShortName(cfg.codec)} ${cfg.sampleRate} Hz ${cfg.frameMs} ms (${cfg.payloadBytes} B/frame)")
        callbacks.onTelemetry(active.buildTelemetry())
    }

    private fun stopStreamLocked(sendStopped: Boolean) {
        val s = stream ?: run {
            if (sendStopped) {
                try {
                    writer.write(Proto.T_STOPPED, Stopped(0, 0, 0).encode())
                } catch (_: IOException) {
                }
            }
            return
        }
        stream = null
        s.stop()
        val stopped = Stopped(
            s.framesCaptured.get().toInt(), s.framesSent.get().toInt(), s.framesDropped.get().toInt()
        )
        if (sendStopped) {
            try {
                writer.write(Proto.T_STOPPED, stopped.encode())
            } catch (_: IOException) {
            }
        }
        log("Stream detenido: capturados=${stopped.framesCaptured} enviados=${stopped.framesSent} perdidos=${stopped.framesDropped}")
        callbacks.onTelemetry(StreamTelemetry(active = false))
    }

    /**
     * Negociación: decide el formato real según la petición, el transporte, la política
     * y las capacidades reales del dispositivo. Lanza ProtocolException si se rechaza.
     */
    private fun resolveConfig(req: StartRequest): StreamConfig {
        val allowFallback = (req.flags and Proto.START_FLAG_ALLOW_FALLBACK) != 0
        if (req.channels != 1) {
            throw ProtocolException(Proto.ERR_UNSUPPORTED_CODEC, "Solo se admite audio mono (1 canal)")
        }
        val defaultRate = supportedRates.firstOrNull() ?: Proto.DEFAULT_SAMPLE_RATE
        val defaultCodec = if (transport == TransportKind.USB) policy.defaultCodecUsb else policy.defaultCodecBt
        val defaultFrameMs = policy.defaultFrameMs

        fun fallbackOrFail(msg: String): Int = if (allowFallback) defaultCodec else throw ProtocolException(Proto.ERR_UNSUPPORTED_CODEC, msg)

        // ---- Códec ----
        val codec: Int = when (req.codec) {
            Proto.CODEC_AUTO -> defaultCodec
            Proto.CODEC_PCM16 -> {
                val allowed = transport == TransportKind.USB || policy.btPcmAllowed
                if (allowed) Proto.CODEC_PCM16 else fallbackOrFail("PCM 16 bits no está permitido por Bluetooth en la configuración actual")
            }
            Proto.CODEC_PCM24 -> {
                val allowed = transport == TransportKind.USB && policy.pcm24Allowed && maxPcmBits >= 24
                if (allowed) Proto.CODEC_PCM24 else fallbackOrFail("PCM de 24 bits no está disponible en este dispositivo o transporte")
            }
            Proto.CODEC_IMA_ADPCM -> Proto.CODEC_IMA_ADPCM
            else -> fallbackOrFail("Códec desconocido: ${req.codec}")
        }
        if ((codecsMask and Proto.codecBit(codec)) == 0) {
            throw ProtocolException(Proto.ERR_UNSUPPORTED_CODEC, "Códec no soportado por el dispositivo: $codec")
        }
        if (codec == Proto.CODEC_PCM24 && maxPcmBits < 24) {
            throw ProtocolException(Proto.ERR_UNSUPPORTED_CODEC, "El dispositivo no expone captura PCM de 24 bits")
        }
        if (codec == Proto.CODEC_PCM16 && transport == TransportKind.BLUETOOTH && !policy.btPcmAllowed) {
            throw ProtocolException(Proto.ERR_UNSUPPORTED_CODEC, "PCM por Bluetooth deshabilitado")
        }

        // ---- Frecuencia de muestreo ----
        val sampleRate: Int = when {
            req.sampleRate == 0 -> defaultRate
            supportedRates.contains(req.sampleRate) -> req.sampleRate
            allowFallback -> defaultRate
            else -> throw ProtocolException(Proto.ERR_UNSUPPORTED_CODEC, "Frecuencia no soportada: ${req.sampleRate} Hz")
        }

        // ---- Duración de frame ----
        val allowedFrameMs = intArrayOf(10, 20, 40)
        val frameMs: Int = when {
            req.frameMs == 0 -> defaultFrameMs
            allowedFrameMs.contains(req.frameMs) && (sampleRate.toLong() * req.frameMs) % 1000L == 0L -> req.frameMs
            allowFallback -> defaultFrameMs
            else -> throw ProtocolException(Proto.ERR_UNSUPPORTED_CODEC, "Duración de frame no soportada: ${req.frameMs} ms")
        }
        val samples = sampleRate * frameMs / 1000
        val payloadBytes = Proto.payloadBytes(codec, samples)
        if (samples < 160 || payloadBytes <= 0 || payloadBytes > 8000) {
            throw ProtocolException(Proto.ERR_UNSUPPORTED_CODEC, "Frame inválido para el formato elegido")
        }
        val bits = if (codec == Proto.CODEC_PCM24) 24 else 16
        var flags = 0
        if (codec == Proto.CODEC_PCM24) flags = flags or Proto.CONFIG_FLAG_PCM24_EXPERIMENTAL
        return StreamConfig(
            sessionId = sessionId, codec = codec, sampleRate = sampleRate, channels = 1,
            bitsPerSample = bits, frameMs = frameMs, samplesPerFrame = samples,
            payloadBytes = payloadBytes, bitrateBps = Proto.bitrateBps(payloadBytes, frameMs),
            transport = transport.wire, flags = flags,
        )
    }

    // ---------------------------------------------------------------------
    // Heartbeat / stats / ping
    // ---------------------------------------------------------------------

    private fun startHeartbeat() {
        val t = Thread({
            var tick = 0
            try {
                while (!closed) {
                    Thread.sleep(Proto.HEARTBEAT_MS.toLong())
                    if (closed) break
                    val s = stream
                    val now = nowUs()
                    val pingEvery = (Proto.PING_INTERVAL_MS / Proto.HEARTBEAT_MS).coerceAtLeast(1)
                    if (tick % pingEvery == 0) {
                        val id = ++pingSeq
                        writer.write(Proto.T_PING, Ping(id, now).encode())
                    }
                    tick++
                    writer.write(Proto.T_STATS, buildStats(s).encode())
                }
            } catch (_: InterruptedException) {
            } catch (_: IOException) {
                abort("Conexión perdida (latido)")
            }
        }, "mps-heartbeat")
        t.isDaemon = true
        t.start()
        heartbeatThread = t
    }

    private fun buildStats(s: ActiveStream?): Stats {
        val m = s?.lastMetrics ?: CaptureMetrics()
        var flags = 0
        if (m.clipping) flags = flags or Proto.STATS_FLAG_CLIPPING
        if (m.silence) flags = flags or Proto.STATS_FLAG_SILENCE
        if (m.gainActive) flags = flags or Proto.STATS_FLAG_GAIN_ACTIVE
        if (s != null) flags = flags or Proto.STATS_FLAG_STREAM_ACTIVE
        val queueMs = if (s != null) s.queue.size * s.config.frameMs else 0
        val uptimeMs = if (s != null) ((System.nanoTime() - s.startedAtNanos) / 1_000_000L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt() else 0
        return Stats(
            sessionId = sessionId,
            framesCaptured = (s?.framesCaptured?.get() ?: 0L).toInt(),
            framesSent = (s?.framesSent?.get() ?: 0L).toInt(),
            framesDropped = (s?.framesDropped?.get() ?: 0L).toInt(),
            bytesSent = s?.bytesSent?.get() ?: 0L,
            levelDbfs = m.levelDbfs, peakDbfs = m.peakDbfs, flags = flags,
            queueMs = queueMs, uptimeMs = uptimeMs,
        )
    }

    private fun sendError(code: Int, message: String) {
        try {
            writer.write(Proto.T_ERROR, ErrorMsg(code, message).encode())
        } catch (_: Exception) {
        }
    }

    /** Vigila timeouts de handshake y de sesión incluso en RFCOMM, donde no hay setSoTimeout. */
    private fun startWatchdog() {
        val t = Thread({
            while (!closed) {
                try {
                    Thread.sleep(250)
                } catch (_: InterruptedException) {
                    break
                }
                if (closed) break
                val now = System.nanoTime()
                if (!authenticated) {
                    if (now > handshakeDeadlineNanos) {
                        abort("Tiempo de espera agotado durante la conexión")
                        break
                    }
                } else if (now - lastRxNanos > Proto.SESSION_TIMEOUT_MS * 1_000_000L) {
                    abort("Tiempo de espera agotado: el receptor no responde")
                    break
                }
            }
        }, "mps-watchdog")
        t.isDaemon = true
        t.start()
        watchdogThread = t
    }

    private fun cleanup() {
        closed = true
        synchronized(stateLock) {
            val s = stream
            stream = null
            s?.stop()
        }
        heartbeatThread?.interrupt()
        watchdogThread?.interrupt()
        try {
            conn.close()
        } catch (_: Exception) {
        }
        if (authenticated) {
            callbacks.onTelemetry(StreamTelemetry(active = false))
        }
    }

    private fun nowUs(): Long = System.nanoTime() / 1000L

    // ---------------------------------------------------------------------
    // Stream activo
    // ---------------------------------------------------------------------

    private class EncodedFrame(val seq: Int, val timestampUs: Long, val payload: ByteArray)

    private inner class ActiveStream(
        val config: StreamConfig,
        val capture: CaptureSession,
        val unsolicited: Boolean,
    ) {
        val queue = ArrayBlockingQueue<EncodedFrame>(64)
        private val encoder: ImaAdpcmEncoder? = if (config.codec == Proto.CODEC_IMA_ADPCM) ImaAdpcmEncoder() else null
        val seq = AtomicInteger(0)
        val framesCaptured = AtomicLong(0)
        val framesSent = AtomicLong(0)
        val framesDropped = AtomicLong(0)
        val bytesSent = AtomicLong(0)
        val startedAtNanos: Long = System.nanoTime()
        @Volatile var t0Nanos: Long = 0L
        @Volatile var running = true
        @Volatile var lastMetrics: CaptureMetrics = CaptureMetrics()
        @Volatile var lastRttUs: Long = -1L
        private var senderThread: Thread? = null
        private var tickerThread: Thread? = null

        fun start() {
            senderThread = Thread({ senderLoop() }, "mps-sender").apply { isDaemon = true; start() }
            tickerThread = Thread({ tickerLoop() }, "mps-ticker").apply { isDaemon = true; start() }
            capture.start { pcm, captureTimeNanos -> onPcm(pcm, captureTimeNanos) }
        }

        private fun onPcm(pcm: ByteArray, captureTimeNanos: Long) {
            if (!running) return
            var t0 = t0Nanos
            if (t0 == 0L) {
                t0 = captureTimeNanos
                t0Nanos = t0
            }
            val relUs = ((captureTimeNanos - t0) / 1000L).coerceAtLeast(0L)
            val s = seq.getAndIncrement()
            framesCaptured.incrementAndGet()
            val payload = ByteArray(config.payloadBytes)
            val enc = encoder
            if (enc != null) {
                enc.encode(pcm, config.samplesPerFrame, payload)
            } else {
                System.arraycopy(pcm, 0, payload, 0, config.payloadBytes)
            }
            if (!queue.offer(EncodedFrame(s, relUs, payload))) {
                framesDropped.incrementAndGet()
            }
        }

        private fun senderLoop() {
            try {
                while (running) {
                    val f = queue.poll(100, TimeUnit.MILLISECONDS) ?: continue
                    val combined = ByteArray(8 + f.payload.size)
                    putLongLE(combined, 0, f.timestampUs)
                    System.arraycopy(f.payload, 0, combined, 8, f.payload.size)
                    val packet = Frames.build(Proto.T_AUDIO, combined, f.seq, 0)
                    writer.writePacket(packet)
                    framesSent.incrementAndGet()
                    bytesSent.addAndGet(packet.size.toLong())
                }
            } catch (_: InterruptedException) {
            } catch (_: IOException) {
                abort("Conexión perdida al enviar audio")
            }
        }

        private fun tickerLoop() {
            try {
                while (running) {
                    Thread.sleep(100)
                    val m = capture.snapshot()
                    lastMetrics = m
                    callbacks.onTelemetry(buildTelemetry())
                }
            } catch (_: InterruptedException) {
            }
        }

        fun buildTelemetry(): StreamTelemetry {
            val m = lastMetrics
            val qMs = queue.size * config.frameMs
            val rtt = lastRttUs
            val rttMs = if (rtt >= 0) (rtt / 1000L).toInt() else null
            val latency = if (rtt >= 0) (rtt / 2000L).toInt() + config.frameMs + qMs else null
            return StreamTelemetry(
                active = running, config = config, levelDbfs = m.levelDbfs, peakDbfs = m.peakDbfs,
                clipping = m.clipping, silence = m.silence,
                framesCaptured = framesCaptured.get(), framesSent = framesSent.get(),
                framesDropped = framesDropped.get(), queueMs = qMs, rttMs = rttMs, latencyMs = latency,
                gainActive = m.gainActive, gainDb = m.gainDb,
            )
        }

        fun stop() {
            if (!running) return
            running = false
            try {
                capture.stop()
            } catch (_: Exception) {
            }
            senderThread?.interrupt()
            tickerThread?.interrupt()
            try {
                senderThread?.join(800)
            } catch (_: InterruptedException) {
            }
            try {
                tickerThread?.join(300)
            } catch (_: InterruptedException) {
            }
        }
    }

    companion object {
        fun putLongLE(buf: ByteArray, offset: Int, v: Long) {
            var x = v
            for (i in 0 until 8) {
                buf[offset + i] = (x and 0xFF).toByte()
                x = x shr 8
            }
        }

        fun getLongLE(buf: ByteArray, offset: Int): Long {
            var v = 0L
            for (i in 7 downTo 0) {
                v = (v shl 8) or (buf[offset + i].toLong() and 0xFF)
            }
            return v
        }

        /** dBFS con dos decimales para telemetría de texto. */
        fun fmtDb(db: Float): String = ((db * 100f).roundToInt() / 100f).toString()
    }
}
