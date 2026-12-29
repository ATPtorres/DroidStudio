package com.micropcstudio.app

import com.micropcstudio.app.protocol.ImaAdpcm
import com.micropcstudio.app.protocol.ImaAdpcmDecoder
import com.micropcstudio.app.protocol.ImaAdpcmEncoder
import com.micropcstudio.app.protocol.Pcm
import com.micropcstudio.app.protocol.Proto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

class CodecsTest {

    private fun hex(b: ByteArray): String = b.joinToString("") { "%02x".format(it) }

    private fun sinePcm16(samples: Int, startIndex: Int, freq: Double = 440.0, rate: Int = 48000, amp: Double = 0.5): ByteArray {
        val out = ByteArray(samples * 2)
        for (i in 0 until samples) {
            val v = (amp * 32767.0 * sin(2.0 * PI * freq * (i + startIndex) / rate)).roundToInt()
            Pcm.writeInt16(out, i * 2, v)
        }
        return out
    }

    @Test
    fun payloadSizesMatchSpec() {
        assertEquals(960, Proto.payloadBytes(Proto.CODEC_PCM16, 480))
        assertEquals(1440, Proto.payloadBytes(Proto.CODEC_PCM24, 480))
        assertEquals(244, Proto.payloadBytes(Proto.CODEC_IMA_ADPCM, 480))
        assertEquals(224, Proto.payloadBytes(Proto.CODEC_IMA_ADPCM, 441))
        assertEquals(484, Proto.payloadBytes(Proto.CODEC_IMA_ADPCM, 960))
        assertEquals(964, Proto.payloadBytes(Proto.CODEC_IMA_ADPCM, 1920))
        assertEquals(244, ImaAdpcm.blockBytes(480))
        assertEquals(768000, Proto.bitrateBps(960, 10))
        assertEquals(195200, Proto.bitrateBps(244, 10))
    }

    @Test
    fun pcm16AndPcm24RoundTrip() {
        val buf = ByteArray(6)
        Pcm.writeInt16(buf, 0, -12345)
        Pcm.writeInt16(buf, 2, 32767)
        assertEquals(-12345, Pcm.readInt16(buf, 0))
        assertEquals(32767, Pcm.readInt16(buf, 2))

        val b24 = ByteArray(9)
        Pcm.writeInt24(b24, 0, -8388608)
        Pcm.writeInt24(b24, 3, 8388607)
        Pcm.writeInt24(b24, 6, -1)
        assertEquals(-8388608, Pcm.readInt24(b24, 0))
        assertEquals(8388607, Pcm.readInt24(b24, 3))
        assertEquals(-1, Pcm.readInt24(b24, 6))
        // -8388608 = 00 00 80 ; 8388607 = FF FF 7F ; -1 = FF FF FF
        assertEquals("000080", hex(b24.copyOfRange(0, 3)))
        assertEquals("ffff7f", hex(b24.copyOfRange(3, 6)))
        assertEquals("ffffff", hex(b24.copyOfRange(6, 9)))
    }

    @Test
    fun adpcmFirstBlockMatchesPythonReferenceVector() {
        val pcm = sinePcm16(480, 0)
        val out = ByteArray(244)
        val enc = ImaAdpcmEncoder()
        val n = enc.encode(pcm, 480, out)
        assertEquals(244, n)
        // Vector de referencia generado por el codificador Python (herramientas/vectores.py)
        assertEquals("00000000777777770311101111111001010898a9bbcddbbb", hex(out.copyOfRange(0, 24)))
    }

    @Test
    fun adpcmRoundTripHasGoodSnrAndCarriesStateBetweenBlocks() {
        val enc = ImaAdpcmEncoder()
        val dec = ImaAdpcmDecoder()
        val pcm1 = sinePcm16(480, 0)
        val blk1 = ByteArray(244)
        enc.encode(pcm1, 480, blk1)
        val out1 = ByteArray(960)
        dec.decode(blk1, 480, out1)
        val snr1 = snr(pcm1, out1)
        assertTrue("SNR bloque 1 = $snr1", snr1 > 25.0)
        // Primeras muestras decodificadas coinciden con la referencia Python
        assertEquals(listOf(0, 11, 41, 104, 240, 533, 1164, 2521), (0 until 8).map { Pcm.readInt16(out1, it * 2) })

        val pcm2 = sinePcm16(480, 480)
        val blk2 = ByteArray(244)
        enc.encode(pcm2, 480, blk2)
        // Vector Python del segundo bloque: índice de paso transportado = 0x30 (48)
        assertEquals("9e253000bcbccbaccbbbcbbb", hex(blk2.copyOfRange(0, 12)))
        val out2 = ByteArray(960)
        dec.decode(blk2, 480, out2)
        val snr2 = snr(pcm2, out2)
        assertTrue("SNR bloque 2 = $snr2", snr2 > 35.0)
    }

    @Test
    fun adpcmSilenceAndFullScaleAreStable() {
        val enc = ImaAdpcmEncoder()
        val dec = ImaAdpcmDecoder()
        val pcm = ByteArray(480 * 2) // silencio digital
        val blk = ByteArray(244)
        enc.encode(pcm, 480, blk)
        val out = ByteArray(960)
        dec.decode(blk, 480, out)
        for (i in 0 until 480) assertEquals(0, Pcm.readInt16(out, i * 2))

        val loud = ByteArray(480 * 2)
        for (i in 0 until 480) Pcm.writeInt16(loud, i * 2, if (i % 2 == 0) 32767 else -32768)
        val blkLoud = ByteArray(244)
        enc.encode(loud, 480, blkLoud)
        dec.decode(blkLoud, 480, out)
        var peak = 0
        for (i in 0 until 480) peak = maxOf(peak, abs(Pcm.readInt16(out, i * 2)))
        assertTrue("pico $peak", peak > 30000)
    }

    private fun snr(ref: ByteArray, test: ByteArray): Double {
        val n = ref.size / 2
        var sig = 0.0
        var noise = 0.0
        for (i in 0 until n) {
            val a = Pcm.readInt16(ref, i * 2).toDouble()
            val b = Pcm.readInt16(test, i * 2).toDouble()
            sig += a * a
            noise += (a - b) * (a - b)
        }
        return if (noise == 0.0) 999.0 else 10.0 * log10(sig / noise)
    }
}
