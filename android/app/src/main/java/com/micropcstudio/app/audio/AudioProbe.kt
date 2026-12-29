package com.micropcstudio.app.audio

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build

/** Capacidades reales detectadas en el dispositivo (no se asumen). */
data class DeviceCaps(
    val supportedRates: List<Int>,
    val supports24Bit: Boolean,
    val unprocessedAvailable: Boolean,
    val voiceRecognitionAvailable: Boolean,
    val probeSummary: String,
)

/**
 * Sondeo en tiempo de ejecución de las capacidades de captura.
 * Debe llamarse con el permiso RECORD_AUDIO ya concedido.
 * - Prueba 48 kHz y 44,1 kHz con getMinBufferSize.
 * - Prueba iniciar AudioRecord con fuente UNPROCESSED / VOICE_RECOGNITION / MIC (sin leer audio).
 * - En Android 12+ (API 31) prueba ENCODING_PCM_24BIT_PACKED: crea, inicia y lee muestras;
 *   solo lo marca disponible si obtiene datos con algún byte no nulo. Aun así se presenta
 *   como "experimental": el sistema podría entregar 16 bits reempaquetados y la app no puede
 *   demostrar lo contrario sin instrumentación de audio.
 */
object AudioProbe {

    @SuppressLint("MissingPermission")
    fun probe(): DeviceCaps {
        val rates = ArrayList<Int>()
        for (r in intArrayOf(48000, 44100)) {
            val min = try {
                AudioRecord.getMinBufferSize(r, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            } catch (e: Exception) {
                AudioRecord.ERROR
            }
            if (min > 0) rates.add(r)
        }
        if (rates.isEmpty()) rates.add(48000)

        val rate = rates.first()
        val unprocessed = canStart(MediaRecorder.AudioSource.UNPROCESSED, rate, AudioFormat.ENCODING_PCM_16BIT)
        val voiceRec = canStart(MediaRecorder.AudioSource.VOICE_RECOGNITION, rate, AudioFormat.ENCODING_PCM_16BIT)
        val mic = canStart(MediaRecorder.AudioSource.MIC, rate, AudioFormat.ENCODING_PCM_16BIT)
        val pcm24 = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) probe24Bit(rate) else false

        val summary = buildString {
            append(rates.joinToString("/") { "$it Hz" })
            append(" · PCM16 ")
            append(if (mic) "OK" else "no")
            append(" · UNPROCESSED ")
            append(if (unprocessed) "OK" else "no")
            append(" · PCM24 ")
            append(if (pcm24) "expuesto" else "no")
        }
        return DeviceCaps(rates, pcm24, unprocessed, voiceRec, summary)
    }

    @SuppressLint("MissingPermission")
    private fun open(source: Int, rate: Int, encoding: Int, bufferBytes: Int): AudioRecord? {
        return try {
            val rec = AudioRecord.Builder()
                .setAudioSource(source)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(encoding)
                        .setSampleRate(rate)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .build()
                )
                .setBufferSizeInBytes(bufferBytes)
                .build()
            if (rec.state == AudioRecord.STATE_INITIALIZED) rec else {
                rec.release()
                null
            }
        } catch (e: Exception) {
            null
        }
    }

    @SuppressLint("MissingPermission")
    private fun canStart(source: Int, rate: Int, encoding: Int): Boolean {
        var rec: AudioRecord? = null
        return try {
            val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, encoding)
            if (min <= 0) return false
            rec = open(source, rate, encoding, min * 2) ?: return false
            rec.startRecording()
            val ok = rec.recordingState == AudioRecord.RECORDSTATE_RECORDING
            try {
                rec.stop()
            } catch (_: Exception) {
            }
            ok
        } catch (e: Exception) {
            false
        } finally {
            try {
                rec?.release()
            } catch (_: Exception) {
            }
        }
    }

    /** Prueba real de PCM 24 bits empaquetado (API 31+): crea, inicia y lee datos no nulos. */
    @SuppressLint("MissingPermission")
    private fun probe24Bit(rate: Int): Boolean {
        var rec: AudioRecord? = null
        return try {
            val enc = AudioFormat.ENCODING_PCM_24BIT_PACKED
            val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, enc)
            if (min <= 0) return false
            rec = open(MediaRecorder.AudioSource.UNPROCESSED, rate, enc, min * 2)
                ?: open(MediaRecorder.AudioSource.MIC, rate, enc, min * 2)
                ?: return false
            rec.startRecording()
            if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) return false
            val buf = ByteArray(min.coerceAtLeast(1440))
            var nonzero = false
            val deadline = System.nanoTime() + 500_000_000L
            while (System.nanoTime() < deadline && !nonzero) {
                val n = rec.read(buf, 0, buf.size, AudioRecord.READ_NON_BLOCKING)
                if (n < 0) break
                var i = 0
                while (i < n) {
                    if (buf[i].toInt() != 0) {
                        nonzero = true
                        break
                    }
                    i++
                }
                if (n == 0) Thread.sleep(15)
            }
            try {
                rec.stop()
            } catch (_: Exception) {
            }
            nonzero
        } catch (e: Exception) {
            false
        } finally {
            try {
                rec?.release()
            } catch (_: Exception) {
            }
        }
    }
}
