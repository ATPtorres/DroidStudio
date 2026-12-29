package com.micropcstudio.app.data

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class StudioMode { NORMAL, STUDIO }

/** Fuente de captura (MediaRecorder.AudioSource). */
enum class SourceChoice(val label: String, val shortLabel: String) {
    AUTO("Automática (sin procesar)", "Automática"),
    UNPROCESSED("Sin procesar (UNPROCESSED)", "Sin procesar"),
    VOICE_RECOGNITION("Reconocimiento de voz", "Reconoc. voz"),
    MIC("Micrófono (MIC)", "Micrófono"),
    VOICE_COMMUNICATION("Comunicación de voz (NS/AGC del sistema)", "Comunicación"),
}

/**
 * Ajustes persistentes.
 * - MODO NORMAL: solo se usan valores fijos seguros (10 ms, 4 tramas, ganancia 0 dB, fuente automática
 *   sin procesar, ADPCM por Bluetooth, PCM16 por USB). Los campos "studio*" se ignoran.
 * - MODO STUDIO: se usan los valores ajustables por el usuario.
 */
data class Settings(
    val mode: StudioMode = StudioMode.NORMAL,
    // --- Ajustes de MODO STUDIO ---
    val studioFrameMs: Int = 10,          // 10, 20 o 40 ms
    val studioBufferFrames: Int = 4,      // 2..16 tramas
    val studioGainDb: Int = 0,            // 0..24 dB (0 = sin ganancia)
    val studioSource: SourceChoice = SourceChoice.AUTO,
    val studioBtPcm: Boolean = false,     // PCM16 por Bluetooth (experimental)
    val studioUse24Bit: Boolean = false,  // PCM 24 bits (experimental, solo si el hardware lo expone)
    // --- Último transporte usado ---
    val lastTransport: String = "usb",    // "usb" | "bt"
    val btMac: String? = null,
    val btName: String? = null,
) {
    // Valores efectivos según el modo activo.
    val effectiveFrameMs: Int get() = if (mode == StudioMode.STUDIO) studioFrameMs else 10
    val effectiveBufferFrames: Int get() = if (mode == StudioMode.STUDIO) studioBufferFrames else 4
    val effectiveGainDb: Int get() = if (mode == StudioMode.STUDIO) studioGainDb else 0
    val effectiveSource: SourceChoice get() = if (mode == StudioMode.STUDIO) studioSource else SourceChoice.AUTO
    val effectiveBtPcm: Boolean get() = mode == StudioMode.STUDIO && studioBtPcm
    val effectiveUse24Bit: Boolean get() = mode == StudioMode.STUDIO && studioUse24Bit
}

class SettingsStore(context: Context) {
    private val prefs: SharedPreferences = context.getSharedPreferences("micropc_settings", Context.MODE_PRIVATE)
    private val _flow = MutableStateFlow(load())
    val flow: StateFlow<Settings> = _flow.asStateFlow()

    val current: Settings get() = _flow.value

    fun update(transform: (Settings) -> Settings) {
        synchronized(this) {
            val next = transform(_flow.value)
            if (next == _flow.value) return
            save(next)
            _flow.value = next
        }
    }

    private fun load(): Settings {
        val d = Settings()
        val mode = if (prefs.getString("mode", "NORMAL") == "STUDIO") StudioMode.STUDIO else StudioMode.NORMAL
        val frame = prefs.getInt("studioFrameMs", d.studioFrameMs).let { if (it == 10 || it == 20 || it == 40) it else 10 }
        val buf = prefs.getInt("studioBufferFrames", d.studioBufferFrames).coerceIn(2, 16)
        val gain = prefs.getInt("studioGainDb", d.studioGainDb).coerceIn(0, 24)
        val source = try {
            SourceChoice.valueOf(prefs.getString("studioSource", d.studioSource.name) ?: d.studioSource.name)
        } catch (e: Exception) {
            d.studioSource
        }
        return Settings(
            mode = mode,
            studioFrameMs = frame,
            studioBufferFrames = buf,
            studioGainDb = gain,
            studioSource = source,
            studioBtPcm = prefs.getBoolean("studioBtPcm", false),
            studioUse24Bit = prefs.getBoolean("studioUse24Bit", false),
            lastTransport = prefs.getString("lastTransport", "usb") ?: "usb",
            btMac = prefs.getString("btMac", null),
            btName = prefs.getString("btName", null),
        )
    }

    private fun save(s: Settings) {
        prefs.edit()
            .putString("mode", s.mode.name)
            .putInt("studioFrameMs", s.studioFrameMs)
            .putInt("studioBufferFrames", s.studioBufferFrames)
            .putInt("studioGainDb", s.studioGainDb)
            .putString("studioSource", s.studioSource.name)
            .putBoolean("studioBtPcm", s.studioBtPcm)
            .putBoolean("studioUse24Bit", s.studioUse24Bit)
            .putString("lastTransport", s.lastTransport)
            .putString("btMac", s.btMac)
            .putString("btName", s.btName)
            .apply()
    }
}
