package com.micropcstudio.app.protocol

/**
 * Códecs de audio del protocolo v1.
 *
 * - PCM16: bytes PCM little-endian tal cual los entrega AudioRecord (ENCODING_PCM_16BIT).
 * - PCM24: bytes PCM de 24 bits empaquetados (3 bytes/muestra, complemento a dos, LE),
 *          tal cual los entrega AudioRecord con ENCODING_PCM_24BIT_PACKED.
 * - IMA ADPCM: bloque autónomo de 4 bytes de cabecera + nibbles de 4 bits.
 *   Cabecera: predictor int16 LE (primera muestra del bloque), step_index u8 (0..88),
 *   reservado u8 (0). Después (N-1) nibbles: el nibble bajo del byte va primero.
 *   La primera muestra del bloque ES el predictor de la cabecera (no se codifica).
 *   El índice de paso se conserva entre bloques del mismo stream.
 *
 * Implementación de referencia verificada contra el receptor Python
 * (ver CodecsTest.kt y PRUEBAS.md).
 */
object ImaAdpcm {
    val INDEX_TABLE = intArrayOf(-1, -1, -1, -1, 2, 4, 6, 8, -1, -1, -1, -1, 2, 4, 6, 8)

    val STEP_TABLE = intArrayOf(
        7, 8, 9, 10, 11, 12, 13, 14, 16, 17, 19, 21, 23, 25, 28, 31,
        34, 37, 41, 45, 50, 55, 60, 66, 73, 80, 88, 97, 107, 118, 130, 143,
        157, 173, 190, 209, 230, 253, 279, 307, 337, 371, 408, 449, 494, 544, 598, 658,
        724, 796, 876, 963, 1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066, 2272, 2499, 2749, 3024,
        3327, 3660, 4026, 4428, 4871, 5358, 5894, 6484, 7132, 7845, 8630, 9493, 10442, 11487, 12635, 13899,
        15289, 16818, 18500, 20350, 22385, 24623, 27086, 29794, 32767
    )

    fun blockBytes(samples: Int): Int = 4 + samples / 2
}

/** Codificador IMA ADPCM con estado entre bloques. NO es thread-safe (un encoder por stream). */
class ImaAdpcmEncoder {
    private var stepIndex = 0
    private var nextPredictor = 0
    private var nextIndex = 0

    /**
     * Codifica [samples] muestras PCM16 little-endian de [pcm] en [out].
     * [out] debe tener al menos ImaAdpcm.blockBytes(samples) bytes.
     * Devuelve el número de bytes escritos.
     */
    fun encode(pcm: ByteArray, samples: Int, out: ByteArray): Int {
        require(samples >= 2) { "Bloque ADPCM demasiado pequeño" }
        val first = Pcm.readInt16(pcm, 0)
        out[0] = (first and 0xFF).toByte()
        out[1] = ((first shr 8) and 0xFF).toByte()
        out[2] = (stepIndex and 0xFF).toByte()
        out[3] = 0

        var predictor = first
        var index = stepIndex
        val nibbles = samples - 1
        var k = 0
        while (k < nibbles) {
            val nibble = encodeNibble(Pcm.readInt16(pcm, (k + 1) * 2), predictor, index)
            predictor = nextPredictor
            index = nextIndex
            val bytePos = 4 + (k / 2)
            if ((k and 1) == 0) {
                out[bytePos] = (nibble and 0x0F).toByte()
            } else {
                out[bytePos] = ((out[bytePos].toInt() and 0x0F) or ((nibble and 0x0F) shl 4)).toByte()
            }
            k++
        }
        stepIndex = index
        return 4 + (nibbles + 1) / 2
    }

    private fun encodeNibble(sample: Int, predictor: Int, index: Int): Int {
        val step = ImaAdpcm.STEP_TABLE[index]
        var diff = sample - predictor
        var nibble = 0
        if (diff < 0) {
            nibble = 8
            diff = -diff
        }
        var d = diff
        if (d >= step) {
            nibble = nibble or 4
            d -= step
        }
        if (d >= (step shr 1)) {
            nibble = nibble or 2
            d -= (step shr 1)
        }
        if (d >= (step shr 2)) {
            nibble = nibble or 1
        }
        var diffq = step shr 3
        if ((nibble and 4) != 0) diffq += step
        if ((nibble and 2) != 0) diffq += step shr 1
        if ((nibble and 1) != 0) diffq += step shr 2
        var p = if ((nibble and 8) != 0) predictor - diffq else predictor + diffq
        if (p > 32767) p = 32767
        if (p < -32768) p = -32768
        var idx = index + ImaAdpcm.INDEX_TABLE[nibble and 7]
        if (idx < 0) idx = 0
        if (idx > 88) idx = 88
        nextPredictor = p
        nextIndex = idx
        return nibble
    }
}

/** Decodificador IMA ADPCM con estado entre bloques. */
class ImaAdpcmDecoder {
    /**
     * Decodifica un bloque [data] (cabecera + nibbles) en [samples] muestras PCM16 LE en [out].
     * Devuelve el número de muestras escritas.
     */
    fun decode(data: ByteArray, samples: Int, out: ByteArray): Int {
        require(samples >= 2) { "Bloque ADPCM demasiado pequeño" }
        var predictor = Pcm.readInt16(data, 0)
        var index = data[2].toInt() and 0xFF
        if (index > 88) index = 88
        Pcm.writeInt16(out, 0, predictor)
        var k = 1
        while (k < samples) {
            val n = k - 1
            val raw = data[4 + (n / 2)].toInt() and 0xFF
            val nibble = if ((n and 1) == 0) raw and 0x0F else (raw shr 4) and 0x0F
            val step = ImaAdpcm.STEP_TABLE[index]
            var diffq = step shr 3
            if ((nibble and 4) != 0) diffq += step
            if ((nibble and 2) != 0) diffq += step shr 1
            if ((nibble and 1) != 0) diffq += step shr 2
            var p = if ((nibble and 8) != 0) predictor - diffq else predictor + diffq
            if (p > 32767) p = 32767
            if (p < -32768) p = -32768
            predictor = p
            var idx = index + ImaAdpcm.INDEX_TABLE[nibble and 7]
            if (idx < 0) idx = 0
            if (idx > 88) idx = 88
            index = idx
            Pcm.writeInt16(out, k * 2, predictor)
            k++
        }
        return samples
    }
}

/** Conversiones PCM y métricas de nivel. */
object Pcm {
    fun readInt16(buf: ByteArray, offset: Int): Int =
        (buf[offset].toInt() and 0xFF) or (buf[offset + 1].toInt() shl 8)

    fun writeInt16(buf: ByteArray, offset: Int, v: Int) {
        buf[offset] = (v and 0xFF).toByte()
        buf[offset + 1] = ((v shr 8) and 0xFF).toByte()
    }

    /** Lee una muestra PCM24 empaquetada (3 bytes LE, con signo) como Int en rango [-8388608, 8388607]. */
    fun readInt24(buf: ByteArray, offset: Int): Int {
        val v = (buf[offset].toInt() and 0xFF) or
            ((buf[offset + 1].toInt() and 0xFF) shl 8) or
            (buf[offset + 2].toInt() shl 16)
        return (v shl 8) shr 8
    }

    fun writeInt24(buf: ByteArray, offset: Int, v: Int) {
        buf[offset] = (v and 0xFF).toByte()
        buf[offset + 1] = ((v shr 8) and 0xFF).toByte()
        buf[offset + 2] = ((v shr 16) and 0xFF).toByte()
    }

    /** dBFS a partir de un valor lineal normalizado (1.0 = fondo de escala). */
    fun toDbfs(linear: Double): Float {
        if (linear <= 1e-6) return -120f
        val db = 20.0 * kotlin.math.log10(linear)
        return db.toFloat().coerceIn(-120f, 0f)
    }

    /** Nivel RMS en dBFS de un frame PCM16 LE. */
    fun rmsDbfs16(buf: ByteArray, bytes: Int): Float {
        val n = bytes / 2
        if (n == 0) return -120f
        var sum = 0.0
        var i = 0
        while (i < n) {
            val s = readInt16(buf, i * 2).toDouble() / 32768.0
            sum += s * s
            i++
        }
        return toDbfs(kotlin.math.sqrt(sum / n))
    }

    fun peakDbfs16(buf: ByteArray, bytes: Int): Float {
        val n = bytes / 2
        var peak = 0
        var i = 0
        while (i < n) {
            val s = kotlin.math.abs(readInt16(buf, i * 2))
            if (s > peak) peak = s
            i++
        }
        return toDbfs(peak.toDouble() / 32768.0)
    }

    fun rmsDbfs24(buf: ByteArray, bytes: Int): Float {
        val n = bytes / 3
        if (n == 0) return -120f
        var sum = 0.0
        var i = 0
        while (i < n) {
            val s = readInt24(buf, i * 3).toDouble() / 8388608.0
            sum += s * s
            i++
        }
        return toDbfs(kotlin.math.sqrt(sum / n))
    }

    fun peakDbfs24(buf: ByteArray, bytes: Int): Float {
        val n = bytes / 3
        var peak = 0
        var i = 0
        while (i < n) {
            val s = kotlin.math.abs(readInt24(buf, i * 3))
            if (s > peak) peak = s
            i++
        }
        return toDbfs(peak.toDouble() / 8388608.0)
    }
}
