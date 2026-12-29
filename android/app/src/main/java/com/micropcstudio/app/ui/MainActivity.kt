package com.micropcstudio.app.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.button.MaterialButton
import com.micropcstudio.app.R
import com.micropcstudio.app.core.StreamTelemetry
import com.micropcstudio.app.core.TransportKind
import com.micropcstudio.app.data.Settings
import com.micropcstudio.app.data.SourceChoice
import com.micropcstudio.app.data.StudioMode
import com.micropcstudio.app.databinding.ActivityMainBinding
import com.micropcstudio.app.protocol.Auth
import com.micropcstudio.app.protocol.Proto
import com.micropcstudio.app.service.Phase
import com.micropcstudio.app.service.Studio
import com.micropcstudio.app.service.StudioEngine
import com.micropcstudio.app.service.StudioService
import com.micropcstudio.app.service.UiState
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var engine: StudioEngine

    private var pendingAction: PendingAction? = null
    private var renderingSettings = false
    private var lastState: UiState = UiState()

    private enum class PendingAction { USB, BT, ARM }

    private val permissionLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        val action = pendingAction
        pendingAction = null
        if (action == null) return@registerForActivityResult
        when (action) {
            PendingAction.USB -> if (hasMicPermission()) performUsb() else toast("Sin permiso de micrófono no se puede transmitir audio.")
            PendingAction.ARM -> if (hasMicPermission()) performArm() else toast("Sin permiso de micrófono no se puede transmitir audio.")
            PendingAction.BT -> if (hasMicPermission() && hasBtPermissions()) launchBtPicker() else toast("Se necesitan los permisos de micrófono y Bluetooth.")
        }
    }

    private val btPickerLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK) {
            val data = result.data
            val mac = data?.getStringExtra(BluetoothActivity.EXTRA_MAC)
            val name = data?.getStringExtra(BluetoothActivity.EXTRA_NAME) ?: "PC"
            if (!mac.isNullOrBlank()) {
                StudioService.startBluetooth(this, mac, name)
            }
        }
    }

    private val enableBtLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK) launchBtPicker()
        else toast("Activa Bluetooth para conectar por Bluetooth.")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        engine = Studio.engine(applicationContext)

        setupListeners()
        collectState()
    }

    override fun onResume() {
        super.onResume()
        engine.refreshUsbInfo()
    }

    // ------------------------------------------------------------------
    // Eventos de UI
    // ------------------------------------------------------------------

    private fun setupListeners() {
        binding.btnUsb.setOnClickListener { requestPermissionsFor(PendingAction.USB) }
        binding.btnBt.setOnClickListener { requestPermissionsFor(PendingAction.BT) }
        binding.btnArm.setOnClickListener { requestPermissionsFor(PendingAction.ARM) }
        binding.btnStop.setOnClickListener { engine.stopAll() }

        binding.toggleMode.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked || renderingSettings) return@addOnButtonCheckedListener
            val mode = if (checkedId == R.id.btnModeStudio) StudioMode.STUDIO else StudioMode.NORMAL
            engine.updateSettings { it.copy(mode = mode) }
        }

        binding.btnSource.setOnClickListener {
            val cur = engine.settingsStore.current.studioSource
            val next = SourceChoice.entries[(cur.ordinal + 1) % SourceChoice.entries.size]
            engine.updateSettings { it.copy(studioSource = next) }
        }
        binding.btnFrame.setOnClickListener {
            val options = intArrayOf(10, 20, 40)
            val cur = engine.settingsStore.current.studioFrameMs
            val idx = options.indexOf(cur).let { if (it < 0) 0 else it }
            engine.updateSettings { it.copy(studioFrameMs = options[(idx + 1) % options.size]) }
        }
        binding.sliderBuffer.addOnChangeListener { _, value, fromUser ->
            if (fromUser) engine.updateSettings { it.copy(studioBufferFrames = value.roundToInt().coerceIn(2, 16)) }
        }
        binding.sliderGain.addOnChangeListener { _, value, fromUser ->
            if (fromUser) engine.updateSettings { it.copy(studioGainDb = value.roundToInt().coerceIn(0, 24)) }
        }
        binding.switchBtPcm.setOnCheckedChangeListener { _, checked ->
            if (!renderingSettings) engine.updateSettings { it.copy(studioBtPcm = checked) }
        }
        binding.switch24bit.setOnCheckedChangeListener { _, checked ->
            if (renderingSettings) return@setOnCheckedChangeListener
            if (checked && lastState.caps?.supports24Bit != true) {
                toast("Este teléfono no expone captura PCM de 24 bits.")
                renderSettings(engine.settingsStore.current, lastState)
            } else {
                engine.updateSettings { it.copy(studioUse24Bit = checked) }
            }
        }
    }

    private fun collectState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    engine.state.collect { st ->
                        lastState = st
                        renderState(st)
                        renderSettings(engine.settingsStore.current, st)
                    }
                }
                launch {
                    engine.settingsStore.flow.collect { s ->
                        renderSettings(s, lastState)
                    }
                }
                launch {
                    engine.events.collect { msg -> toast(msg) }
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // Permisos
    // ------------------------------------------------------------------

    private fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun granted(p: String): Boolean =
        ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    private fun btPermissions(): List<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            listOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
        } else {
            listOf(Manifest.permission.BLUETOOTH, Manifest.permission.BLUETOOTH_ADMIN, Manifest.permission.ACCESS_FINE_LOCATION)
        }

    private fun hasBtPermissions(): Boolean = btPermissions().all { granted(it) }

    private fun requiredFor(action: PendingAction): List<String> = when (action) {
        PendingAction.USB, PendingAction.ARM -> listOf(Manifest.permission.RECORD_AUDIO)
        PendingAction.BT -> listOf(Manifest.permission.RECORD_AUDIO) + btPermissions()
    }

    private fun requestPermissionsFor(action: PendingAction) {
        val missing = requiredFor(action).filter { !granted(it) }.toMutableList()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !granted(Manifest.permission.POST_NOTIFICATIONS)) {
            missing.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (missing.isEmpty()) {
            when (action) {
                PendingAction.USB -> performUsb()
                PendingAction.ARM -> performArm()
                PendingAction.BT -> launchBtPicker()
            }
        } else {
            pendingAction = action
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    private fun performUsb() {
        engine.refreshUsbInfo()
        if (!engine.isAdbEnabled()) {
            showAdbDialog()
        } else {
            StudioService.startUsb(this)
        }
    }

    private fun performArm() {
        StudioService.arm(this)
    }

    private fun launchBtPicker() {
        try {
            btPickerLauncher.launch(Intent(this, BluetoothActivity::class.java))
        } catch (e: Exception) {
            toast("No se pudo abrir el selector de Bluetooth: ${e.message ?: "error"}")
        }
    }

    private fun showAdbDialog() {
        AlertDialog.Builder(this)
            .setTitle(R.string.usb_help_title)
            .setMessage(R.string.usb_help_body)
            .setPositiveButton(R.string.usb_help_open) { _, _ ->
                try {
                    startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))
                } catch (e: Exception) {
                    try {
                        startActivity(Intent(android.provider.Settings.ACTION_SETTINGS))
                    } catch (_: Exception) {
                    }
                }
            }
            .setNeutralButton(R.string.usb_help_continue) { _, _ -> StudioService.startUsb(this) }
            .setNegativeButton(R.string.usb_help_cancel, null)
            .show()
    }

    // ------------------------------------------------------------------
    // Render
    // ------------------------------------------------------------------

    private fun color(id: Int): Int = ContextCompat.getColor(this, id)

    private fun renderState(st: UiState) {
        binding.tvStatus.text = st.status
        binding.tvDetail.text = st.detail

        val dotColor = when (st.phase) {
            Phase.IDLE -> R.color.text_dim
            Phase.LISTENING -> R.color.warning
            Phase.CONNECTED -> R.color.accent
            Phase.STREAMING -> R.color.primary
        }
        binding.viewStatusDot.backgroundTintList = ColorStateList.valueOf(color(dotColor))

        if (st.transport != null) {
            binding.tvTransportBadge.visibility = View.VISIBLE
            binding.tvTransportBadge.text = if (st.transport == TransportKind.USB) "USB" else "BLUETOOTH"
        } else {
            binding.tvTransportBadge.visibility = View.GONE
        }

        if (!st.pin.isNullOrBlank()) {
            binding.layoutPin.visibility = View.VISIBLE
            binding.tvPin.text = Auth.formatPin(st.pin)
        } else {
            binding.layoutPin.visibility = View.GONE
        }

        binding.btnStop.isEnabled = st.phase != Phase.IDLE
        binding.btnArm.isEnabled = st.phase != Phase.STREAMING
        styleTransport(binding.btnUsb, st.transport == TransportKind.USB && st.phase != Phase.IDLE)
        styleTransport(binding.btnBt, st.transport == TransportKind.BLUETOOTH && st.phase != Phase.IDLE)

        renderTelemetry(st)
        renderUsbNotice(st)
    }

    private fun styleTransport(btn: MaterialButton, active: Boolean) {
        if (active) {
            btn.setBackgroundTintList(ColorStateList.valueOf(color(R.color.primary_dim)))
            btn.setStrokeColor(ColorStateList.valueOf(color(R.color.primary)))
            btn.setTextColor(color(R.color.primary))
            btn.iconTint = ColorStateList.valueOf(color(R.color.primary))
        } else {
            btn.setBackgroundTintList(ColorStateList.valueOf(color(R.color.surface)))
            btn.setStrokeColor(ColorStateList.valueOf(color(R.color.stroke)))
            btn.setTextColor(color(R.color.text))
            btn.iconTint = ColorStateList.valueOf(color(R.color.accent))
        }
    }

    private fun renderTelemetry(st: UiState) {
        val t: StreamTelemetry = st.telemetry
        val active = t.active && st.phase == Phase.STREAMING
        binding.levelMeter.update(t.levelDbfs, t.peakDbfs, t.clipping, active)
        binding.tvLevel.text = if (active) String.format(Locale.US, "%.1f dBFS", t.levelDbfs) else "−120.0 dBFS"

        // Chips
        when {
            !active -> {
                binding.chipClip.text = getString(R.string.chip_ok)
                binding.chipClip.setTextColor(color(R.color.text_dim))
                binding.chipVoice.text = "SIN SEÑAL"
                binding.chipVoice.setTextColor(color(R.color.text_dim))
            }
            t.clipping -> {
                binding.chipClip.text = getString(R.string.chip_clip)
                binding.chipClip.setTextColor(color(R.color.danger))
                binding.chipVoice.text = if (t.silence) getString(R.string.chip_silence) else getString(R.string.chip_voice)
                binding.chipVoice.setTextColor(if (t.silence) color(R.color.warning) else color(R.color.primary))
            }
            else -> {
                binding.chipClip.text = getString(R.string.chip_ok)
                binding.chipClip.setTextColor(color(R.color.primary))
                binding.chipVoice.text = if (t.silence) getString(R.string.chip_silence) else getString(R.string.chip_voice)
                binding.chipVoice.setTextColor(if (t.silence) color(R.color.warning) else color(R.color.primary))
            }
        }
        if (active && t.gainActive) {
            binding.chipGain.text = String.format(Locale.US, "GANANCIA +%.0f dB", t.gainDb)
            binding.chipGain.setTextColor(color(R.color.accent))
        } else {
            binding.chipGain.text = getString(R.string.chip_gain_off)
            binding.chipGain.setTextColor(color(R.color.text_muted))
        }

        // Información
        binding.tvInfoConnection.text = when {
            st.phase == Phase.IDLE || st.transport == null -> getString(R.string.value_disconnected)
            else -> {
                val via = if (st.transport == TransportKind.USB) "USB" else "Bluetooth"
                val suffix = if (st.reconnectCount > 0 && st.phase == Phase.LISTENING) " · reconexiones: ${st.reconnectCount}" else ""
                "$via · ${st.status}$suffix"
            }
        }
        val cfg = t.config
        if (cfg != null) {
            binding.tvInfoQuality.text = Proto.codecName(cfg.codec)
            binding.tvInfoRate.text = "${formatInt(cfg.sampleRate)} Hz"
            binding.tvInfoBuffer.text = "${cfg.frameMs} ms · ${engine.settingsStore.current.effectiveBufferFrames} tramas"
            binding.tvInfoBitrate.text = "${formatInt(cfg.bitrateBps / 1000)} kbps"
        } else {
            binding.tvInfoQuality.text = getString(R.string.value_none)
            binding.tvInfoRate.text = getString(R.string.value_none)
            binding.tvInfoBuffer.text = getString(R.string.value_none)
            binding.tvInfoBitrate.text = getString(R.string.value_none)
        }
        binding.tvInfoLatency.text = when {
            t.latencyMs != null && active -> "≈ ${t.latencyMs} ms"
            active -> "midiendo…"
            else -> getString(R.string.value_none)
        }
        if (cfg != null && t.framesCaptured > 0) {
            val pct = t.framesDropped * 100.0 / t.framesCaptured
            binding.tvInfoLoss.text = String.format(Locale.US, "%d (%.1f %%)", t.framesDropped, pct)
        } else {
            binding.tvInfoLoss.text = if (cfg != null) "0 (0.0 %)" else getString(R.string.value_none)
        }
    }

    private fun renderUsbNotice(st: UiState) {
        val notice: String? = when {
            st.transport == TransportKind.USB && st.phase == Phase.LISTENING && st.adbEnabled == false ->
                "Depuración USB desactivada. Actívala en Opciones de desarrollador para que el receptor del PC pueda conectarse."
            st.transport == TransportKind.USB && st.phase == Phase.LISTENING && st.adbEnabled == true && !st.usbPowered ->
                "Conecta el teléfono al PC con un cable de datos USB (no un cargador)."
            st.transport == TransportKind.USB && st.phase == Phase.LISTENING && st.adbEnabled == true ->
                "USB listo · ADB activo · escuchando en 127.0.0.1:${Proto.DEFAULT_PORT}"
            st.transport == TransportKind.USB && st.phase == Phase.STREAMING && !st.usbPowered ->
                "El cable USB parece desconectado. Vuelve a conectarlo: el receptor se reconectará solo."
            else -> null
        }
        if (notice != null) {
            binding.tvUsbNotice.visibility = View.VISIBLE
            binding.tvUsbNotice.text = notice
        } else {
            binding.tvUsbNotice.visibility = View.GONE
        }
    }

    private fun renderSettings(s: Settings, st: UiState) {
        renderingSettings = true
        val targetId = if (s.mode == StudioMode.STUDIO) R.id.btnModeStudio else R.id.btnModeNormal
        if (binding.toggleMode.checkedButtonId != targetId) {
            binding.toggleMode.check(targetId)
        }
        binding.cardStudio.visibility = if (s.mode == StudioMode.STUDIO) View.VISIBLE else View.GONE
        binding.tvModeDesc.text = getString(if (s.mode == StudioMode.STUDIO) R.string.mode_studio_desc else R.string.mode_normal_desc)

        binding.btnSource.text = s.studioSource.shortLabel
        binding.btnFrame.text = "${s.studioFrameMs} ms"
        binding.tvBufferValue.text = "${s.studioBufferFrames} tramas (${s.studioFrameMs * s.studioBufferFrames} ms)"
        if (binding.sliderBuffer.value != s.studioBufferFrames.toFloat()) binding.sliderBuffer.value = s.studioBufferFrames.toFloat()
        if (binding.sliderGain.value != s.studioGainDb.toFloat()) binding.sliderGain.value = s.studioGainDb.toFloat()
        binding.tvGainValue.text = if (s.studioGainDb <= 0) "0 dB · desactivada" else "+${s.studioGainDb} dB"
        binding.switchBtPcm.isChecked = s.studioBtPcm
        val supports24 = st.caps?.supports24Bit == true
        binding.switch24bit.isEnabled = supports24
        binding.switch24bit.isChecked = s.studioUse24Bit && supports24
        binding.switch24bit.alpha = if (supports24) 1f else 0.5f
        val caps = st.caps
        binding.tvCaps.text = if (caps != null) {
            "Capacidades detectadas: ${caps.probeSummary}\nPCM 24 bits: ${if (caps.supports24Bit) "expuesto por el dispositivo (experimental)" else "no disponible en este dispositivo"}"
        } else {
            "Capacidades detectadas: analizando micrófono…"
        }
        renderingSettings = false
    }

    private fun formatInt(v: Int): String = String.format(Locale.US, "%,d", v).replace(',', ' ')

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }
}
