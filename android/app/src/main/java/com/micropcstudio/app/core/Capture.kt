package com.micropcstudio.app.core

import com.micropcstudio.app.protocol.Proto
import com.micropcstudio.app.protocol.StreamConfig

/** Transporte físico lógico del protocolo. */
enum class TransportKind(val wire: Int) {
    USB(Proto.TRANSPORT_USB),
    BLUETOOTH(Proto.TRANSPORT_BLUETOOTH);

    companion object {
        fun fromWire(wire: Int): TransportKind? = entries.firstOrNull { it.wire == wire }
    }
}

/**
 * Formato efectivo de captura solicitado a la fábrica de audio.
 * - codec: códec de transporte (PCM16, PCM24 o IMA ADPCM).
 * - bits: bits por muestra del PCM crudo que entrega la captura (16 o 24).
 * - rawFrameBytes: bytes PCM crudos por frame = samplesPerFrame * bits/8.
 * - payloadBytes: bytes del payload codificado por frame (ver Proto.payloadBytes).
 */
data class CaptureSpec(
    val codec: Int,
    val sampleRate: Int,
    val bits: Int,
    val frameMs: Int,
    val samplesPerFrame: Int,
    val payloadBytes: Int,
    val rawFrameBytes: Int,
)

/** Métricas instantáneas de la captura (las escribe el hilo de AudioRecord). */
data class CaptureMetrics(
    val framesCaptured: Long = 0,
    val framesDropped: Long = 0,
    val levelDbfs: Float = -120f,
    val peakDbfs: Float = -120f,
    val clipping: Boolean = false,
    val silence: Boolean = true,
    val gainActive: Boolean = false,
    val gainDb: Float = 0f,
)

/**
 * Fuente de audio PCM crudo por frames.
 * El callback onFrame se invoca desde el hilo de captura con un buffer reutilizado:
 * el consumidor debe procesarlo/copiarlo antes de volver.
 */
interface CaptureSession {
    fun start(onFrame: (pcm: ByteArray, captureTimeNanos: Long) -> Unit)
    fun stop()
    fun snapshot(): CaptureMetrics
    fun updateGain(db: Float) {}
}

/** Fábrica de captura: en Android usa AudioRecord; en tests JVM usa audio sintético. */
interface CaptureFactory {
    fun create(spec: CaptureSpec, transport: TransportKind): CaptureSession?
}

/** Política de selección de formato (se construye desde los ajustes y las capacidades del dispositivo). */
data class StreamPolicy(
    val defaultCodecUsb: Int = Proto.CODEC_PCM16,
    val defaultCodecBt: Int = Proto.CODEC_IMA_ADPCM,
    val btPcmAllowed: Boolean = false,
    val pcm24Allowed: Boolean = false,
    val defaultFrameMs: Int = Proto.DEFAULT_FRAME_MS,
)

/** Telemetría que el motor publica hacia la UI (20 Hz mientras hay stream, 1 Hz en reposo). */
data class StreamTelemetry(
    val active: Boolean = false,
    val config: StreamConfig? = null,
    val levelDbfs: Float = -120f,
    val peakDbfs: Float = -120f,
    val clipping: Boolean = false,
    val silence: Boolean = false,
    val framesCaptured: Long = 0,
    val framesSent: Long = 0,
    val framesDropped: Long = 0,
    val queueMs: Int = 0,
    val rttMs: Int? = null,
    val latencyMs: Int? = null,
    val gainActive: Boolean = false,
    val gainDb: Float = 0f,
)

/** Resultado de una conexión (cuando SessionHandler.run() termina). */
data class SessionResult(
    val reason: String,
    val authenticated: Boolean,
    val authFailed: Boolean = false,
    val attemptsExhausted: Boolean = false,
)
