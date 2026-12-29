package com.micropcstudio.app.audio

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Process
import com.micropcstudio.app.core.CaptureFactory
import com.micropcstudio.app.core.CaptureMetrics
import com.micropcstudio.app.core.CaptureSession
import com.micropcstudio.app.core.CaptureSpec
import com.micropcstudio.app.core.TransportKind
import com.micropcstudio.app.data.SourceChoice
import com.micropcstudio.app.protocol.Pcm
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Captura real con AudioRecord.
 *
 * - Bloqueo (READ_BLOCKING) por frames completos; prioridad de hilo URGENT_AUDIO.
 * - Calcula nivel RMS / pico / saturación / silencio sobre el audio YA con ganancia
 *   (es decir, lo que realmente se transmite).
 * - La ganancia es software puro (0 dB = sin cambios, no se toca el buffer).
 * - No aplica cancelación de ruido ni AGC propios; la fuente elegida por el usuario
 *   (p. ej. VOICE_COMMUNICATION) es la única que puede activar procesamiento del sistema.
 */
class AudioRecordCapture(
    private val record: AudioRecord,
    private val spec: CaptureSpec,
    gainDb: Float,
) : CaptureSession {

    @Volatile private var running = false
    private var thread: Thread? = null
    @Volatile private var gainDbValue: Float = gainDb
    @Volatile private var gainLinear: Float = dbToLinear(gainDb)

    @Volatile private var framesCaptured = 0L
    @Volatile private var framesDropped = 0L
    @Volatile private var levelDbfs = -120f
    @Volatile private var peakDbfs = -120f
    @Volatile private var clipping = false
    @Volatile private var silence = true

    override fun start(onFrame: (pcm: ByteArray, captureTimeNanos: Long) -> Unit) {
        if (running) return
        record.startRecording()
        if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            throw IllegalStateException("AudioRecord no entró en estado de grabación")
        }
        running = true
        val t = Thread({ loop(onFrame) }, "mps-audiorecord")
        t.priority = Thread.MAX_PRIORITY
        t.isDaemon = true
        thread = t
        t.start()
    }

    override fun stop() {
        running = false
        try {
            record.stop()
        } catch (_: Exception) {
        }
        val t = thread
        if (t != null && t !== Thread.currentThread()) {
            try {
                t.join(1200)
            } catch (_: InterruptedException) {
            }
        }
        thread = null
        try {
            record.release()
        } catch (_: Exception) {
        }
    }

    override fun updateGain(db: Float) {
        gainDbValue = db
        gainLinear = dbToLinear(db)
    }

    override fun snapshot(): CaptureMetrics = CaptureMetrics(
        framesCaptured = framesCaptured,
        framesDropped = framesDropped,
        levelDbfs = levelDbfs,
        peakDbfs = peakDbfs,
        clipping = clipping,
        silence = silence,
        gainActive = gainDbValue >= 0.5f,
        gainDb = gainDbValue,
    )

    private fun loop(onFrame: (pcm: ByteArray, captureTimeNanos: Long) -> Unit) {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        } catch (_: Exception) {
        }
        val is24 = spec.bits == 24
        val samples = spec.samplesPerFrame
        val fullScale = if (is24) 8388608.0 else 32768.0
        val buf = ByteArray(spec.rawFrameBytes)
        var clippedUntil = 0L
        var silentSince = 0L
        var cap = 0L

        while (running) {
            val frameTime = System.nanoTime()
            var filled = 0
            while (filled < buf.size && running) {
                val n = try {
                    record.read(buf, filled, buf.size - filled, AudioRecord.READ_BLOCKING)
                } catch (e: Exception) {
                    -1
                }
                if (n < 0) {
                    running = false
                    break
                }
                if (n == 0) continue
                filled += n
            }
            if (!running || filled < buf.size) break

            val g = gainLinear
            val applyGain = g != 1f
            var peak = 0
            var sumSq = 0.0
            if (is24) {
                var i = 0
                while (i < samples) {
                    val off = i * 3
                    var s = Pcm.readInt24(buf, off)
                    if (applyGain) {
                        s = (s * g).roundToInt().coerceIn(-8388608, 8388607)
                        Pcm.writeInt24(buf, off, s)
                    }
                    val a = abs(s)
                    if (a > peak) peak = a
                    val f = s / 8388608.0
                    sumSq += f * f
                    i++
                }
            } else {
                var i = 0
                while (i < samples) {
                    val off = i * 2
                    var s = Pcm.readInt16(buf, off)
                    if (applyGain) {
                        s = (s * g).roundToInt().coerceIn(-32768, 32767)
                        Pcm.writeInt16(buf, off, s)
                    }
                    val a = abs(s)
                    if (a > peak) peak = a
                    val f = s / 32768.0
                    sumSq += f * f
                    i++
                }
            }

            val now = System.nanoTime()
            val peakDb = Pcm.toDbfs(peak / fullScale)
            val levelDb = Pcm.toDbfs(sqrt(sumSq / samples))
            peakDbfs = peakDb
            levelDbfs = levelDb

            // Saturación: pico a fondo de escala (o recortado por la ganancia). Se mantiene 1 s.
            if (peak >= fullScale.toInt() - 1) clippedUntil = now + 1_000_000_000L
            clipping = now < clippedUntil

            // Silencio: RMS <= -60 dBFS durante >= 500 ms.
            if (levelDb <= -60f) {
                if (silentSince == 0L) silentSince = now
                silence = now - silentSince >= 500_000_000L
            } else {
                silentSince = 0L
                silence = false
            }

            cap++
            framesCaptured = cap
            onFrame(buf, frameTime)
        }
    }

    companion object {
        fun dbToLinear(db: Float): Float = if (db <= 0.01f) 1f else Math.pow(10.0, (db / 20.0)).toFloat()
    }
}

/** Fábrica Android: abre AudioRecord con la fuente preferida y los parámetros del spec. */
class AndroidCaptureFactory(
    private val sourceChoice: SourceChoice,
    private val bufferFrames: Int,
    private val gainDb: Float,
) : CaptureFactory {

    @SuppressLint("MissingPermission")
    override fun create(spec: CaptureSpec, transport: TransportKind): CaptureSession? {
        val encoding = if (spec.bits == 24) AudioFormat.ENCODING_PCM_24BIT_PACKED else AudioFormat.ENCODING_PCM_16BIT
        val min = try {
            AudioRecord.getMinBufferSize(spec.sampleRate, AudioFormat.CHANNEL_IN_MONO, encoding)
        } catch (e: Exception) {
            AudioRecord.ERROR
        }
        if (min <= 0) return null
        val bufferBytes = maxOf(min, spec.rawFrameBytes * bufferFrames.coerceIn(1, 32))
        for (source in candidates(sourceChoice)) {
            val rec = open(source, spec.sampleRate, encoding, bufferBytes)
            if (rec != null) {
                return AudioRecordCapture(rec, spec, gainDb)
            }
        }
        return null
    }

    private fun candidates(choice: SourceChoice): List<Int> = when (choice) {
        SourceChoice.AUTO -> listOf(
            MediaRecorder.AudioSource.UNPROCESSED,
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC,
        )
        SourceChoice.UNPROCESSED -> listOf(
            MediaRecorder.AudioSource.UNPROCESSED,
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC,
        )
        SourceChoice.VOICE_RECOGNITION -> listOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC,
        )
        SourceChoice.MIC -> listOf(MediaRecorder.AudioSource.MIC)
        SourceChoice.VOICE_COMMUNICATION -> listOf(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            MediaRecorder.AudioSource.MIC,
        )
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
}
