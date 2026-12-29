package com.micropcstudio.app.protocol

import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** Construcción y lectura de tramas del protocolo. */
object Frames {
    /**
     * Construye una trama completa: cabecera de 14 bytes + payload.
     */
    fun build(type: Int, payload: ByteArray, seq: Int = 0, flags: Int = 0): ByteArray {
        require(payload.size <= Proto.MAX_PAYLOAD) { "Payload demasiado grande: ${payload.size}" }
        val out = ByteArray(Proto.HEADER_SIZE + payload.size)
        out[0] = Proto.MAGIC0.toByte()
        out[1] = Proto.MAGIC1.toByte()
        out[2] = Proto.VERSION.toByte()
        out[3] = type.toByte()
        out[4] = (flags and 0xFF).toByte()
        out[5] = ((flags shr 8) and 0xFF).toByte()
        out[6] = (seq and 0xFF).toByte()
        out[7] = ((seq shr 8) and 0xFF).toByte()
        out[8] = ((seq shr 16) and 0xFF).toByte()
        out[9] = ((seq shr 24) and 0xFF).toByte()
        val len = payload.size
        out[10] = (len and 0xFF).toByte()
        out[11] = ((len shr 8) and 0xFF).toByte()
        out[12] = ((len shr 16) and 0xFF).toByte()
        out[13] = ((len shr 24) and 0xFF).toByte()
        System.arraycopy(payload, 0, out, Proto.HEADER_SIZE, len)
        return out
    }
}

/** Lector de tramas sobre un stream (TCP o RFCOMM). No es thread-safe: un lector por conexión. */
class FrameReader(private val input: InputStream) {

    /**
     * Lee la siguiente trama. Devuelve null si el stream termina limpiamente en un límite de trama.
     * Lanza ProtocolException si la trama es inválida y IOException (p. ej. SocketTimeoutException) en el resto.
     */
    fun readFrame(): Frame? {
        val header = ByteArray(Proto.HEADER_SIZE)
        var read = 0
        while (read < header.size) {
            val n = input.read(header, read, header.size - read)
            if (n < 0) {
                if (read == 0) return null
                throw ProtocolException(Proto.ERR_BAD_FRAME, "Conexión cerrada a mitad de cabecera")
            }
            read += n
        }
        if ((header[0].toInt() and 0xFF) != Proto.MAGIC0 || (header[1].toInt() and 0xFF) != Proto.MAGIC1) {
            throw ProtocolException(Proto.ERR_BAD_FRAME, "Firma mágica inválida")
        }
        val version = header[2].toInt() and 0xFF
        if (version != Proto.VERSION) {
            throw ProtocolException(Proto.ERR_BAD_VERSION, "Versión de protocolo no soportada: $version")
        }
        val type = header[3].toInt() and 0xFF
        val flags = (header[4].toInt() and 0xFF) or ((header[5].toInt() and 0xFF) shl 8)
        val seq = (header[6].toInt() and 0xFF) or
            ((header[7].toInt() and 0xFF) shl 8) or
            ((header[8].toInt() and 0xFF) shl 16) or
            ((header[9].toInt() and 0xFF) shl 24)
        val len = (header[10].toInt() and 0xFF) or
            ((header[11].toInt() and 0xFF) shl 8) or
            ((header[12].toInt() and 0xFF) shl 16) or
            ((header[13].toInt() and 0xFF) shl 24)
        if (len < 0 || len > Proto.MAX_PAYLOAD) {
            throw ProtocolException(Proto.ERR_BAD_FRAME, "Longitud de payload inválida: $len")
        }
        val payload = ByteArray(len)
        var off = 0
        while (off < len) {
            val n = input.read(payload, off, len - off)
            if (n < 0) throw EOFException("Conexión cerrada a mitad de payload")
            off += n
        }
        return Frame(type, seq, flags, payload)
    }
}

/** Escritor de tramas sincronizado: seguro para varios hilos (audio, heartbeat, control). */
class FrameWriter(output: OutputStream) {
    private val out: OutputStream = output
    private val lock = Any()

    fun write(type: Int, payload: ByteArray = ByteArray(0), seq: Int = 0, flags: Int = 0) {
        val packet = Frames.build(type, payload, seq, flags)
        synchronized(lock) {
            out.write(packet)
            out.flush()
        }
    }

    /** Escribe un paquete ya construido (usado por el hilo de audio para evitar copias). */
    fun writePacket(packet: ByteArray) {
        synchronized(lock) {
            out.write(packet)
        }
    }
}
