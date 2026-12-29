package com.micropcstudio.app.protocol

import java.nio.ByteBuffer

/** HELLO (receptor -> teléfono). */
data class Hello(
    val clientName: String,
    val clientVersion: String,
    val authMethod: Int = 1,
    val codecsMask: Int = Proto.CODEC_MASK_ALL,
    val preferredFrameMs: Int = Proto.DEFAULT_FRAME_MS,
) {
    fun encode(): ByteArray {
        val size = 2 + Bytes.string16Size(clientName) + Bytes.string16Size(clientVersion) + 1 + 4 + 2 + 2
        val b = Bytes.buffer(size)
        Bytes.putString16(b, clientName, 64)
        Bytes.putString16(b, clientVersion, 64)
        b.put(authMethod.toByte())
        b.putInt(codecsMask)
        b.putShort(preferredFrameMs.toShort())
        b.putShort(0)
        return b.array()
    }

    companion object {
        fun decode(payload: ByteArray): Hello {
            val b = ByteBuffer.wrap(payload).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            val name = Bytes.getString16(b, 64)
            val version = Bytes.getString16(b, 64)
            if (b.remaining() < 1 + 4 + 2 + 2) throw ProtocolException(Proto.ERR_BAD_FRAME, "HELLO incompleto")
            val auth = b.get().toInt() and 0xFF
            val mask = b.getInt()
            val frameMs = b.short.toInt() and 0xFFFF
            return Hello(name, version, auth, mask, frameMs)
        }
    }
}

/** CHALLENGE (teléfono -> receptor). */
data class Challenge(
    val nonce: ByteArray,
    val salt: ByteArray,
    val iterations: Int,
    val transport: Int,
    val deviceName: String,
    val androidVersion: String,
    val nativeSampleRate: Int,
    val maxPcmBits: Int,
    val codecsMask: Int,
    val maxFrameMs: Int = Proto.MAX_FRAME_MS,
) {
    fun encode(): ByteArray {
        val size = 16 + 16 + 4 + 1 + Bytes.string16Size(deviceName) + Bytes.string16Size(androidVersion) + 4 + 1 + 4 + 2 + 2
        val b = Bytes.buffer(size)
        b.put(nonce)
        b.put(salt)
        b.putInt(iterations)
        b.put(transport.toByte())
        Bytes.putString16(b, deviceName, 64)
        Bytes.putString16(b, androidVersion, 64)
        b.putInt(nativeSampleRate)
        b.put(maxPcmBits.toByte())
        b.putInt(codecsMask)
        b.putShort(maxFrameMs.toShort())
        b.putShort(0)
        return b.array()
    }

    companion object {
        fun decode(payload: ByteArray): Challenge {
            val b = ByteBuffer.wrap(payload).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            if (payload.size < 16 + 16 + 4 + 1) throw ProtocolException(Proto.ERR_BAD_FRAME, "CHALLENGE incompleto")
            val nonce = ByteArray(16).also { b.get(it) }
            val salt = ByteArray(16).also { b.get(it) }
            val iterations = b.getInt()
            val transport = b.get().toInt() and 0xFF
            val deviceName = Bytes.getString16(b, 64)
            val androidVersion = Bytes.getString16(b, 64)
            if (b.remaining() < 4 + 1 + 4 + 2 + 2) throw ProtocolException(Proto.ERR_BAD_FRAME, "CHALLENGE incompleto")
            val nativeRate = b.getInt()
            val maxBits = b.get().toInt() and 0xFF
            val mask = b.getInt()
            val maxFrameMs = b.short.toInt() and 0xFFFF
            return Challenge(nonce, salt, iterations, transport, deviceName, androidVersion, nativeRate, maxBits, mask, maxFrameMs)
        }
    }
}

/** AUTH_OK (teléfono -> receptor). */
data class AuthOk(val serverMac: ByteArray, val sessionId: Int) {
    fun encode(): ByteArray = Bytes.buffer(36).put(serverMac).putInt(sessionId).array()

    companion object {
        fun decode(payload: ByteArray): AuthOk {
            if (payload.size < 36) throw ProtocolException(Proto.ERR_BAD_FRAME, "AUTH_OK incompleto")
            val b = ByteBuffer.wrap(payload).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            val mac = ByteArray(32).also { b.get(it) }
            val sid = b.getInt()
            return AuthOk(mac, sid)
        }
    }
}

/** AUTH_FAIL (teléfono -> receptor). */
data class AuthFail(val code: Int, val message: String) {
    fun encode(): ByteArray {
        val b = Bytes.buffer(1 + Bytes.string16Size(message))
        b.put(code.toByte())
        Bytes.putString16(b, message, 128)
        return b.array()
    }

    companion object {
        fun decode(payload: ByteArray): AuthFail {
            val b = ByteBuffer.wrap(payload).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            if (payload.isEmpty()) throw ProtocolException(Proto.ERR_BAD_FRAME, "AUTH_FAIL vacío")
            val code = b.get().toInt() and 0xFF
            val msg = if (b.remaining() >= 2) Bytes.getString16(b, 128) else ""
            return AuthFail(code, msg)
        }
    }
}

/** START (receptor -> teléfono). Solicitud de inicio de streaming. */
data class StartRequest(
    val codec: Int = Proto.CODEC_AUTO,
    val frameMs: Int = 0,
    val sampleRate: Int = 0,
    val channels: Int = 1,
    val flags: Int = Proto.START_FLAG_ALLOW_FALLBACK,
) {
    fun encode(): ByteArray {
        val b = Bytes.buffer(11)
        b.put(codec.toByte())
        b.putShort(frameMs.toShort())
        b.putInt(sampleRate)
        b.put(channels.toByte())
        b.put(flags.toByte())
        b.putShort(0)
        return b.array()
    }

    companion object {
        fun decode(payload: ByteArray): StartRequest {
            if (payload.size < 11) throw ProtocolException(Proto.ERR_BAD_FRAME, "START incompleto")
            val b = ByteBuffer.wrap(payload).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            val codec = b.get().toInt() and 0xFF
            val frameMs = b.short.toInt() and 0xFFFF
            val rate = b.getInt()
            val ch = b.get().toInt() and 0xFF
            val flags = b.get().toInt() and 0xFF
            return StartRequest(codec, frameMs, rate, ch, flags)
        }
    }
}

/** CONFIG (teléfono -> receptor). Formato real aceptado para el stream. */
data class StreamConfig(
    val sessionId: Int,
    val codec: Int,
    val sampleRate: Int,
    val channels: Int,
    val bitsPerSample: Int,
    val frameMs: Int,
    val samplesPerFrame: Int,
    val payloadBytes: Int,
    val bitrateBps: Int,
    val transport: Int,
    val flags: Int = 0,
) {
    fun encode(): ByteArray {
        val b = Bytes.buffer(25)
        b.putInt(sessionId)
        b.put(codec.toByte())
        b.putInt(sampleRate)
        b.put(channels.toByte())
        b.put(bitsPerSample.toByte())
        b.putShort(frameMs.toShort())
        b.putShort(samplesPerFrame.toShort())
        b.putShort(payloadBytes.toShort())
        b.putInt(bitrateBps)
        b.put(transport.toByte())
        b.put(flags.toByte())
        b.putShort(0)
        return b.array()
    }

    companion object {
        fun decode(payload: ByteArray): StreamConfig {
            if (payload.size < 25) throw ProtocolException(Proto.ERR_BAD_FRAME, "CONFIG incompleto")
            val b = ByteBuffer.wrap(payload).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            val sid = b.getInt()
            val codec = b.get().toInt() and 0xFF
            val rate = b.getInt()
            val ch = b.get().toInt() and 0xFF
            val bits = b.get().toInt() and 0xFF
            val frameMs = b.short.toInt() and 0xFFFF
            val spf = b.short.toInt() and 0xFFFF
            val payload = b.short.toInt() and 0xFFFF
            val bitrate = b.getInt()
            val transport = b.get().toInt() and 0xFF
            val flags = b.get().toInt() and 0xFF
            return StreamConfig(sid, codec, rate, ch, bits, frameMs, spf, payload, bitrate, transport, flags)
        }
    }
}

/** STATS (teléfono -> receptor). */
data class Stats(
    val sessionId: Int,
    val framesCaptured: Int,
    val framesSent: Int,
    val framesDropped: Int,
    val bytesSent: Long,
    val levelDbfs: Float,
    val peakDbfs: Float,
    val flags: Int,
    val queueMs: Int,
    val uptimeMs: Int,
) {
    fun encode(): ByteArray {
        val b = Bytes.buffer(36)
        b.putInt(sessionId)
        b.putInt(framesCaptured)
        b.putInt(framesSent)
        b.putInt(framesDropped)
        b.putLong(bytesSent)
        b.putShort(dbfsToShort(levelDbfs))
        b.putShort(dbfsToShort(peakDbfs))
        b.putShort(flags.toShort())
        b.putShort(queueMs.toShort())
        b.putInt(uptimeMs)
        return b.array()
    }

    companion object {
        fun decode(payload: ByteArray): Stats {
            if (payload.size < 36) throw ProtocolException(Proto.ERR_BAD_FRAME, "STATS incompleto")
            val b = ByteBuffer.wrap(payload).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            val sid = b.getInt()
            val cap = b.getInt()
            val sent = b.getInt()
            val dropped = b.getInt()
            val bytes = b.getLong()
            val level = b.short.toInt() / 100f
            val peak = b.short.toInt() / 100f
            val flags = b.short.toInt() and 0xFFFF
            val queueMs = b.short.toInt() and 0xFFFF
            val uptime = b.getInt()
            return Stats(sid, cap, sent, dropped, bytes, level, peak, flags, queueMs, uptime)
        }

        fun dbfsToShort(db: Float): Short {
            if (db.isNaN() || db.isInfinite()) return (-12000).toShort()
            val v = (db.coerceIn(-120f, 0f) * 100f).toInt()
            return v.toShort()
        }
    }
}

/** PING: id + tiempo del emisor en microsegundos (reloj monotónico del emisor). */
data class Ping(val id: Int, val timeUs: Long) {
    fun encode(): ByteArray = Bytes.buffer(12).putInt(id).putLong(timeUs).array()

    companion object {
        fun decode(payload: ByteArray): Ping {
            if (payload.size < 12) throw ProtocolException(Proto.ERR_BAD_FRAME, "PING incompleto")
            val b = ByteBuffer.wrap(payload).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            return Ping(b.getInt(), b.getLong())
        }
    }
}

/** PONG: id + tiempo originalmente enviado + tiempo del respondedor. */
data class Pong(val id: Int, val echoTimeUs: Long, val responderTimeUs: Long) {
    fun encode(): ByteArray = Bytes.buffer(20).putInt(id).putLong(echoTimeUs).putLong(responderTimeUs).array()

    companion object {
        fun decode(payload: ByteArray): Pong {
            if (payload.size < 20) throw ProtocolException(Proto.ERR_BAD_FRAME, "PONG incompleto")
            val b = ByteBuffer.wrap(payload).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            return Pong(b.getInt(), b.getLong(), b.getLong())
        }
    }
}

/** STOPPED: contadores finales del stream detenido. */
data class Stopped(val framesCaptured: Int, val framesSent: Int, val framesDropped: Int) {
    fun encode(): ByteArray = Bytes.buffer(12).putInt(framesCaptured).putInt(framesSent).putInt(framesDropped).array()

    companion object {
        fun decode(payload: ByteArray): Stopped {
            if (payload.size < 12) throw ProtocolException(Proto.ERR_BAD_FRAME, "STOPPED incompleto")
            val b = ByteBuffer.wrap(payload).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            return Stopped(b.getInt(), b.getInt(), b.getInt())
        }
    }
}

/** ERROR: código + mensaje. */
data class ErrorMsg(val code: Int, val message: String) {
    fun encode(): ByteArray {
        val b = Bytes.buffer(2 + Bytes.string16Size(message))
        b.putShort(code.toShort())
        Bytes.putString16(b, message, 200)
        return b.array()
    }

    companion object {
        fun decode(payload: ByteArray): ErrorMsg {
            if (payload.size < 4) throw ProtocolException(Proto.ERR_BAD_FRAME, "ERROR incompleto")
            val b = ByteBuffer.wrap(payload).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            val code = b.short.toInt() and 0xFFFF
            val msg = Bytes.getString16(b, 200)
            return ErrorMsg(code, msg)
        }
    }
}
