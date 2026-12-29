package com.micropcstudio.app.protocol

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * MicroPC Studio Protocol v1 — constantes y utilidades de bajo nivel.
 *
 * Este paquete es Kotlin/JVM puro (sin dependencias de Android) para poder
 * probarlo con tests unitarios JVM y con el receptor de referencia en Python.
 * La especificación completa está en MICROPC_PROTOCOL.md (raíz del repositorio).
 */
object Proto {
    const val VERSION = 1

    /** Bytes mágicos 'M' 'P' al inicio de cada trama. */
    const val MAGIC0 = 0x4D
    const val MAGIC1 = 0x50

    /** Cabecera común: magic(2) + version(1) + type(1) + flags(2) + seq(4) + length(4). */
    const val HEADER_SIZE = 14
    const val MAX_PAYLOAD = 8192

    /** Puerto TCP de loopback para el transporte USB (adb reverse). */
    const val DEFAULT_PORT = 47110

    /** UUID estándar de Bluetooth Classic SPP (Serial Port Profile). */
    const val SPP_UUID = "00001101-0000-1000-8000-00805F9B34FB"
    const val SERVICE_NAME = "MicroPC Studio"

    const val DEFAULT_SAMPLE_RATE = 48000
    const val FALLBACK_SAMPLE_RATE = 44100
    const val DEFAULT_FRAME_MS = 10
    const val MAX_FRAME_MS = 40

    const val AUTH_ITERATIONS = 20000
    const val MAX_AUTH_ATTEMPTS = 3
    const val HANDSHAKE_TIMEOUT_MS = 10000
    const val SESSION_TIMEOUT_MS = 6000
    const val HEARTBEAT_MS = 1000
    const val PING_INTERVAL_MS = 2000

    // ---- Tipos de trama ----
    const val T_HELLO = 0x01
    const val T_CHALLENGE = 0x02
    const val T_AUTH = 0x03
    const val T_AUTH_OK = 0x04
    const val T_AUTH_FAIL = 0x05
    const val T_START = 0x06
    const val T_CONFIG = 0x07
    const val T_AUDIO = 0x10
    const val T_STATS = 0x11
    const val T_PING = 0x12
    const val T_PONG = 0x13
    const val T_STOP = 0x14
    const val T_STOPPED = 0x15
    const val T_BYE = 0x16
    const val T_ERROR = 0x17

    // ---- Códecs ----
    const val CODEC_AUTO = 0
    const val CODEC_PCM16 = 1
    const val CODEC_PCM24 = 2
    const val CODEC_IMA_ADPCM = 3

    const val CODEC_BIT_PCM16 = 1
    const val CODEC_BIT_PCM24 = 2
    const val CODEC_BIT_ADPCM = 4
    const val CODEC_MASK_ALL = CODEC_BIT_PCM16 or CODEC_BIT_PCM24 or CODEC_BIT_ADPCM

    fun codecBit(codec: Int): Int = when (codec) {
        CODEC_PCM16 -> CODEC_BIT_PCM16
        CODEC_PCM24 -> CODEC_BIT_PCM24
        CODEC_IMA_ADPCM -> CODEC_BIT_ADPCM
        else -> 0
    }

    fun codecName(codec: Int): String = when (codec) {
        CODEC_PCM16 -> "PCM 16 bits"
        CODEC_PCM24 -> "PCM 24 bits"
        CODEC_IMA_ADPCM -> "IMA ADPCM 4 bits"
        else -> "Desconocido"
    }

    fun codecShortName(codec: Int): String = when (codec) {
        CODEC_PCM16 -> "PCM16"
        CODEC_PCM24 -> "PCM24"
        CODEC_IMA_ADPCM -> "IMA-ADPCM"
        else -> "?"
    }

    // ---- Transportes ----
    const val TRANSPORT_USB = 1
    const val TRANSPORT_BLUETOOTH = 2

    // ---- Códigos de error ----
    const val ERR_BAD_FRAME = 0x0001
    const val ERR_BAD_VERSION = 0x0002
    const val ERR_NOT_AUTHENTICATED = 0x0003
    const val ERR_INVALID_STATE = 0x0004
    const val ERR_UNSUPPORTED_CODEC = 0x0005
    const val ERR_AUDIO_INIT_FAILED = 0x0006
    const val ERR_AUTH_FAILED = 0x0007
    const val ERR_TIMEOUT = 0x0008
    const val ERR_INTERNAL = 0x0009

    // ---- Flags de CONFIG ----
    const val CONFIG_FLAG_UNSOLICITED = 0x01
    const val CONFIG_FLAG_PCM24_EXPERIMENTAL = 0x02

    // ---- Flags de STATS ----
    const val STATS_FLAG_CLIPPING = 0x0001
    const val STATS_FLAG_SILENCE = 0x0002
    const val STATS_FLAG_GAIN_ACTIVE = 0x0004
    const val STATS_FLAG_STREAM_ACTIVE = 0x0008

    // ---- Flags de START ----
    const val START_FLAG_ALLOW_FALLBACK = 0x01

    /** Tamaño del payload codificado para un frame, según códec y muestras. */
    fun payloadBytes(codec: Int, samplesPerFrame: Int): Int = when (codec) {
        CODEC_PCM16 -> samplesPerFrame * 2
        CODEC_PCM24 -> samplesPerFrame * 3
        CODEC_IMA_ADPCM -> 4 + ((samplesPerFrame - 1 + 1) / 2) // 4 cabecera + nibbles (samples-1)
        else -> 0
    }

    /** Bytes PCM crudos (sin comprimir) que entrega la captura para un frame. */
    fun rawFrameBytes(bits: Int, samplesPerFrame: Int): Int = samplesPerFrame * (bits / 8)

    fun frameDurationUs(sampleRate: Int, samplesPerFrame: Int): Long =
        samplesPerFrame.toLong() * 1_000_000L / sampleRate.toLong()

    fun bitrateBps(payloadBytes: Int, frameMs: Int): Int =
        if (frameMs <= 0) 0 else (payloadBytes.toLong() * 8L * 1000L / frameMs).toInt()
}

/** Excepción de protocolo con código de error del protocolo. */
class ProtocolException(val code: Int, message: String) : Exception(message)

/** Trama ya parseada. */
data class Frame(val type: Int, val seq: Int, val flags: Int, val payload: ByteArray)

/** Utilidades de lectura/escritura little-endian. */
object Bytes {
    fun buffer(size: Int): ByteBuffer = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)

    fun putString16(buf: ByteBuffer, s: String, maxBytes: Int = 96) {
        val raw = s.toByteArray(Charsets.UTF_8)
        require(raw.size <= maxBytes) { "String demasiado largo: ${raw.size}" }
        buf.putShort(raw.size.toShort())
        buf.put(raw)
    }

    fun getString16(buf: ByteBuffer, maxBytes: Int = 512): String {
        if (buf.remaining() < 2) throw ProtocolException(Proto.ERR_BAD_FRAME, "String truncado")
        val len = buf.short.toInt() and 0xFFFF
        if (len > maxBytes || buf.remaining() < len) throw ProtocolException(Proto.ERR_BAD_FRAME, "String inválido")
        val raw = ByteArray(len)
        buf.get(raw)
        return String(raw, Charsets.UTF_8)
    }

    fun string16Size(s: String): Int = 2 + s.toByteArray(Charsets.UTF_8).size
}
