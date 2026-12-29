package com.micropcstudio.app

import com.micropcstudio.app.core.CaptureFactory
import com.micropcstudio.app.core.CaptureMetrics
import com.micropcstudio.app.core.CaptureSession
import com.micropcstudio.app.core.CaptureSpec
import com.micropcstudio.app.core.SessionHandler
import com.micropcstudio.app.core.StreamPolicy
import com.micropcstudio.app.core.StreamTelemetry
import com.micropcstudio.app.core.TcpConnection
import com.micropcstudio.app.core.TransportKind
import com.micropcstudio.app.protocol.Auth
import com.micropcstudio.app.protocol.AuthFail
import com.micropcstudio.app.protocol.AuthOk
import com.micropcstudio.app.protocol.Challenge
import com.micropcstudio.app.protocol.Frame
import com.micropcstudio.app.protocol.FrameReader
import com.micropcstudio.app.protocol.FrameWriter
import com.micropcstudio.app.protocol.Frames
import com.micropcstudio.app.protocol.Hello
import com.micropcstudio.app.protocol.ImaAdpcmDecoder
import com.micropcstudio.app.protocol.Pcm
import com.micropcstudio.app.protocol.Ping
import com.micropcstudio.app.protocol.Pong
import com.micropcstudio.app.protocol.Proto
import com.micropcstudio.app.protocol.Stats
import com.micropcstudio.app.protocol.StartRequest
import com.micropcstudio.app.protocol.Stopped
import com.micropcstudio.app.protocol.StreamConfig
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.LockSupport
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** Captura sintética: seno de 440 Hz, amplitud 0,5, en tiempo real (100 frames/s a 10 ms). */
class SyntheticCaptureFactory(private val freq: Double = 440.0, private val amp: Double = 0.5) : CaptureFactory {
    override fun create(spec: CaptureSpec, transport: TransportKind): CaptureSession = SyntheticCapture(spec, freq, amp)
}

class SyntheticCapture(private val spec: CaptureSpec, private val freq: Double, private val amp: Double) : CaptureSession {
    @Volatile private var running = false
    private var thread: Thread? = null
    private val metricsRef = AtomicReference(CaptureMetrics())
    private var frames = 0L

    override fun start(onFrame: (ByteArray, Long) -> Unit) {
        running = true
        thread = Thread({ loop(onFrame) }, "synthetic-capture").apply { isDaemon = true; start() }
    }

    override fun stop() {
        running = false
        thread?.interrupt()
        try {
            thread?.join(1000)
        } catch (_: InterruptedException) {
        }
    }

    override fun snapshot(): CaptureMetrics = metricsRef.get()

    private fun loop(onFrame: (ByteArray, Long) -> Unit) {
        val frameNanos = 1_000_000_000L * spec.samplesPerFrame / spec.sampleRate
        var next = System.nanoTime()
        val buf = ByteArray(spec.rawFrameBytes)
        var index = 0L
        val is24 = spec.bits == 24
        while (running) {
            var sumSq = 0.0
            var peak = 0
            for (i in 0 until spec.samplesPerFrame) {
                val v = amp * sin(2.0 * PI * freq * (index++) / spec.sampleRate)
                if (is24) {
                    val s = (v * 8388607.0).roundToInt()
                    Pcm.writeInt24(buf, i * 3, s)
                    peak = max(peak, abs(s))
                    val f = s / 8388608.0
                    sumSq += f * f
                } else {
                    val s = (v * 32767.0).roundToInt()
                    Pcm.writeInt16(buf, i * 2, s)
                    peak = max(peak, abs(s))
                    val f = s / 32768.0
                    sumSq += f * f
                }
            }
            frames++
            val full = if (is24) 8388608.0 else 32768.0
            val level = Pcm.toDbfs(sqrt(sumSq / spec.samplesPerFrame))
            metricsRef.set(
                CaptureMetrics(
                    framesCaptured = frames, levelDbfs = level, peakDbfs = Pcm.toDbfs(peak / full),
                    clipping = false, silence = level <= -60f, gainActive = false, gainDb = 0f,
                )
            )
            onFrame(buf, System.nanoTime())
            next += frameNanos
            val delay = next - System.nanoTime()
            if (delay > 0) LockSupport.parkNanos(delay)
        }
    }
}

class SessionIntegrationTest {

    private val pin = "482913"

    private class Harness(
        val server: ServerSocket,
        val telemetries: CopyOnWriteArrayList<StreamTelemetry>,
        val result: AtomicReference<com.micropcstudio.app.core.SessionResult?>,
        val thread: Thread,
        val handlerRef: AtomicReference<SessionHandler>,
    ) {
        fun awaitResult(): com.micropcstudio.app.core.SessionResult {
            thread.join(8000)
            return result.get() ?: error("El servidor no terminó")
        }
    }

    private fun startHarness(
        initiallyArmed: Boolean = false,
        attemptsLeft: Int = 3,
        connections: Int = 1,
        onTelemetry: ((SessionHandler, StreamTelemetry) -> Unit)? = null,
        codecsMask: Int = Proto.CODEC_BIT_PCM16 or Proto.CODEC_BIT_ADPCM,
        maxPcmBits: Int = 16,
        policy: StreamPolicy = StreamPolicy(),
    ): Harness {
        val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val telemetries = CopyOnWriteArrayList<StreamTelemetry>()
        val result = AtomicReference<com.micropcstudio.app.core.SessionResult?>()
        val handlerRef = AtomicReference<SessionHandler>()
        val attempts = java.util.concurrent.atomic.AtomicInteger(attemptsLeft)
        val thread = Thread({
            try {
                repeat(connections) {
                    val sock = server.accept()
                    lateinit var handler: SessionHandler
                    val cb = object : SessionHandler.SessionCallbacks {
                        override fun onAuthenticated(clientName: String, sessionId: Int) {}
                        override fun onAuthFailed(attemptsLeft: Int) { attempts.set(attemptsLeft) }
                        override fun onTelemetry(t: StreamTelemetry) {
                            telemetries.add(t)
                            if (onTelemetry != null && handlerRef.get() != null) onTelemetry.invoke(handlerRef.get(), t)
                        }
                    }
                    handler = SessionHandler(
                        conn = TcpConnection(sock), transport = TransportKind.USB, pin = pin,
                        deviceName = "Simulador JVM", androidVersion = "Android simulado (JVM)",
                        supportedRates = listOf(48000), maxPcmBits = maxPcmBits, codecsMask = codecsMask,
                        policy = policy, factory = SyntheticCaptureFactory(), callbacks = cb,
                        initiallyArmed = initiallyArmed, attemptsLeft = attempts.get(),
                    )
                    handlerRef.set(handler)
                    val r = handler.run()
                    result.set(r)
                }
            } catch (e: Exception) {
                result.set(com.micropcstudio.app.core.SessionResult("fallo del harness: ${e.message}", false))
            } finally {
                try {
                    server.close()
                } catch (_: Exception) {
                }
            }
        }, "harness-server")
        thread.isDaemon = true
        thread.start()
        return Harness(server, telemetries, result, thread, handlerRef)
    }

    private inner class TestClient(h: Harness) {
        val socket = Socket("127.0.0.1", h.server.localPort)
        val reader: FrameReader
        val writer: FrameWriter

        init {
            socket.soTimeout = 5000
            reader = FrameReader(socket.getInputStream())
            writer = FrameWriter(socket.getOutputStream())
        }

        fun hello(): Frame {
            writer.write(Proto.T_HELLO, Hello("Cliente de prueba", "1.0.0").encode())
            return nextOfType(Proto.T_CHALLENGE)
        }

        fun authenticate(pinToUse: String): Frame {
            val ch = Challenge.decode(hello().payload)
            val key = Auth.deriveKey(pinToUse, ch.salt, ch.iterations)
            writer.write(Proto.T_AUTH, Auth.receiverProof(key, ch.nonce))
            val f = reader.readFrame() ?: error("sin respuesta a AUTH")
            if (f.type == Proto.T_AUTH_OK) {
                val ok = AuthOk.decode(f.payload)
                assertArrayEquals(Auth.serverProof(key, ch.nonce), ok.serverMac)
            }
            return f
        }

        fun nextOfType(type: Int, timeoutMs: Long = 5000): Frame {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                val f = try {
                    reader.readFrame()
                } catch (e: SocketTimeoutException) {
                    continue
                }
                if (f == null) error("EOF esperando tipo 0x${type.toString(16)}")
                if (f.type == type) return f
                if (f.type == Proto.T_ERROR) error("ERROR del teléfono: ${f.payload.joinToString()}")
                if (f.type == Proto.T_PING) {
                    // Responder para que el teléfono no agote su timeout.
                    val p = Ping.decode(f.payload)
                    writer.write(Proto.T_PONG, Pong(p.id, p.timeUs, System.nanoTime() / 1000).encode())
                }
            }
            error("Timeout esperando tipo 0x${type.toString(16)}")
        }

        fun start(codec: Int = Proto.CODEC_AUTO, frameMs: Int = 0, rate: Int = 0): Frame {
            writer.write(Proto.T_START, StartRequest(codec, frameMs, rate, 1, Proto.START_FLAG_ALLOW_FALLBACK).encode())
            return nextOfType(Proto.T_CONFIG)
        }

        fun collectAudio(count: Int): List<Frame> {
            val out = ArrayList<Frame>(count)
            while (out.size < count) out.add(nextOfType(Proto.T_AUDIO))
            return out
        }

        fun stopAndBye(): Stopped {
            writer.write(Proto.T_STOP)
            val stopped = Stopped.decode(nextOfType(Proto.T_STOPPED).payload)
            writer.write(Proto.T_BYE)
            return stopped
        }

        fun close() {
            try {
                socket.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun expectedSample16(n: Long, freq: Double = 440.0, amp: Double = 0.5): Int =
        (amp * 32767.0 * sin(2.0 * PI * freq * n / 48000.0)).roundToInt()

    @Test
    fun pcm16EndToEndExactAudioIntegrity() {
        val h = startHarness()
        val c = TestClient(h)
        val ok = c.authenticate(pin)
        assertEquals(Proto.T_AUTH_OK, ok.type)

        val cfgFrame = c.start()
        val cfg = StreamConfig.decode(cfgFrame.payload)
        assertEquals(Proto.CODEC_PCM16, cfg.codec)
        assertEquals(48000, cfg.sampleRate)
        assertEquals(1, cfg.channels)
        assertEquals(16, cfg.bitsPerSample)
        assertEquals(10, cfg.frameMs)
        assertEquals(480, cfg.samplesPerFrame)
        assertEquals(960, cfg.payloadBytes)
        assertEquals(768000, cfg.bitrateBps)
        assertEquals(Proto.TRANSPORT_USB, cfg.transport)

        val frames = c.collectAudio(30)
        for ((i, f) in frames.withIndex()) {
            assertEquals(i, f.seq)
            assertEquals(8 + 960, f.payload.size)
            val ts = SessionHandler.getLongLE(f.payload, 0)
            if (i > 0) assertTrue("timestamps deben crecer", ts > SessionHandler.getLongLE(frames[i - 1].payload, 0))
            for (j in 0 until 480) {
                val got = Pcm.readInt16(f.payload, 8 + j * 2)
                val exp = expectedSample16(i * 480L + j)
                assertEquals("frame $i muestra $j", exp, got)
            }
        }
        assertTrue("timestamp del primer frame debe ser ~0", SessionHandler.getLongLE(frames[0].payload, 0) < 50_000L)

        // PING -> PONG
        val t0 = System.nanoTime() / 1000
        c.writer.write(Proto.T_PING, Ping(99, t0).encode())
        val pong = Pong.decode(c.nextOfType(Proto.T_PONG).payload)
        assertEquals(99, pong.id)
        assertEquals(t0, pong.echoTimeUs)
        assertTrue(pong.responderTimeUs > 0)

        val stopped = c.stopAndBye()
        assertTrue(stopped.framesCaptured >= 30)
        assertTrue(stopped.framesSent >= 30)
        c.close()

        val res = h.awaitResult()
        assertTrue(res.authenticated)
        assertTrue(res.reason.contains("finalizó", ignoreCase = true))
        assertTrue(h.telemetries.any { it.active && it.config?.codec == Proto.CODEC_PCM16 })
        assertTrue(h.telemetries.any { !it.active })
        val active = h.telemetries.last { it.active }
        assertTrue("nivel ≈ -9 dBFS, fue ${active.levelDbfs}", active.levelDbfs in -10.0f..-8.0f)
        assertEquals(0L, active.framesDropped)
    }

    @Test
    fun adpcmEndToEndDecodesWithGoodSnr() {
        val h = startHarness()
        val c = TestClient(h)
        assertEquals(Proto.T_AUTH_OK, c.authenticate(pin).type)
        val cfg = StreamConfig.decode(c.start(Proto.CODEC_IMA_ADPCM).payload)
        assertEquals(Proto.CODEC_IMA_ADPCM, cfg.codec)
        assertEquals(244, cfg.payloadBytes)
        assertEquals(16, cfg.bitsPerSample)
        assertEquals(195200, cfg.bitrateBps)

        val frames = c.collectAudio(25)
        val dec = ImaAdpcmDecoder()
        val pcmOut = ByteArray(960)
        var sig = 0.0
        var noise = 0.0
        for ((i, f) in frames.withIndex()) {
            assertEquals(i, f.seq)
            assertEquals(8 + 244, f.payload.size)
            val block = f.payload.copyOfRange(8, f.payload.size)
            assertEquals(480, dec.decode(block, 480, pcmOut))
            for (j in 0 until 480) {
                val got = Pcm.readInt16(pcmOut, j * 2).toDouble()
                val exp = expectedSample16(i * 480L + j).toDouble()
                sig += exp * exp
                noise += (exp - got) * (exp - got)
            }
        }
        val snr = 10.0 * log10(sig / noise)
        assertTrue("SNR ADPCM extremo a extremo = $snr dB", snr > 30.0)
        c.stopAndBye()
        c.close()
        val res = h.awaitResult()
        assertTrue(res.authenticated)
    }

    @Test
    fun wrongPinIsRejectedAndCountsAttempts() {
        val h = startHarness(attemptsLeft = 1)
        val c = TestClient(h)
        val f = c.authenticate("000000")
        assertEquals(Proto.T_AUTH_FAIL, f.type)
        assertEquals(1, AuthFail.decode(f.payload).code)
        c.close()
        val res = h.awaitResult()
        assertFalse(res.authenticated)
        assertTrue(res.authFailed)
        assertTrue(res.attemptsExhausted)
    }

    @Test
    fun wrongPinWithRemainingAttemptsDoesNotExhaust() {
        val h = startHarness(attemptsLeft = 3)
        val c = TestClient(h)
        assertEquals(Proto.T_AUTH_FAIL, c.authenticate("999999").type)
        c.close()
        val res = h.awaitResult()
        assertTrue(res.authFailed)
        assertFalse(res.attemptsExhausted)
    }

    @Test
    fun phoneInitiatedStartSendsUnsolicitedConfigAndDuplicateIsIdempotent() {
        val h = startHarness(initiallyArmed = true)
        val c = TestClient(h)
        assertEquals(Proto.T_AUTH_OK, c.authenticate(pin).type)
        // El teléfono arranca solo: CONFIG no solicitado con flag UNSOLICITED.
        val cfgFrame = c.nextOfType(Proto.T_CONFIG)
        assertTrue((cfgFrame.flags and Proto.CONFIG_FLAG_UNSOLICITED) != 0)
        val cfg = StreamConfig.decode(cfgFrame.payload)
        assertEquals(Proto.CODEC_PCM16, cfg.codec)
        // El receptor envía START igualmente: el teléfono reenvía CONFIG (idempotente) sin reiniciar el stream.
        val cfg2Frame = c.start()
        val cfg2 = StreamConfig.decode(cfg2Frame.payload)
        assertEquals(cfg.sessionId, cfg2.sessionId)
        assertTrue((cfg2Frame.flags and Proto.CONFIG_FLAG_UNSOLICITED) != 0)
        val frames = c.collectAudio(8)
        val seqs = frames.map { it.seq }
        assertEquals((seqs.first() until seqs.first() + 8).toList(), seqs)
        c.stopAndBye()
        c.close()
        assertTrue(h.awaitResult().authenticated)
    }

    @Test
    fun stopWithoutStreamReturnsZeroCounters() {
        val h = startHarness()
        val c = TestClient(h)
        assertEquals(Proto.T_AUTH_OK, c.authenticate(pin).type)
        c.writer.write(Proto.T_STOP)
        val stopped = Stopped.decode(c.nextOfType(Proto.T_STOPPED).payload)
        assertEquals(0, stopped.framesSent)
        c.writer.write(Proto.T_BYE)
        c.close()
        assertTrue(h.awaitResult().authenticated)
    }

    @Test
    fun receiverCanReconnectAfterByeAndStreamAgain() {
        val h = startHarness(connections = 2)
        // Sesión 1
        var c = TestClient(h)
        assertEquals(Proto.T_AUTH_OK, c.authenticate(pin).type)
        assertEquals(Proto.CODEC_PCM16, StreamConfig.decode(c.start().payload).codec)
        assertEquals(listOf(0, 1, 2), c.collectAudio(3).map { it.seq })
        c.stopAndBye()
        c.close()
        // Sesión 2 (mismo PIN, nueva sesión): secuencia reinicia en 0 y el audio llega íntegro.
        c = TestClient(h)
        assertEquals(Proto.T_AUTH_OK, c.authenticate(pin).type)
        assertEquals(Proto.CODEC_PCM16, StreamConfig.decode(c.start().payload).codec)
        val frames = c.collectAudio(5)
        assertEquals(listOf(0, 1, 2, 3, 4), frames.map { it.seq })
        for (j in 0 until 480) assertEquals(expectedSample16(j.toLong()), Pcm.readInt16(frames[0].payload, 8 + j * 2))
        c.stopAndBye()
        c.close()
        val res = h.awaitResult()
        assertTrue(res.authenticated)
    }

    @Test
    fun wrongPinDoesNotBreakReconnectButExhaustedAttemptsReported() {
        val h = startHarness(attemptsLeft = 2, connections = 2)
        var c = TestClient(h)
        assertEquals(Proto.T_AUTH_FAIL, c.authenticate("111111").type)
        c.close()
        c = TestClient(h)
        assertEquals(Proto.T_AUTH_FAIL, c.authenticate("222222").type)
        c.close()
        val res = h.awaitResult()
        assertTrue(res.attemptsExhausted)
    }
}
