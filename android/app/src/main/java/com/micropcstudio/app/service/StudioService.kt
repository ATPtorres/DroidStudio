package com.micropcstudio.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.micropcstudio.app.R
import com.micropcstudio.app.protocol.Auth
import com.micropcstudio.app.protocol.Proto
import com.micropcstudio.app.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** Instancia única del motor, compartida entre Activity y Service dentro del proceso. */
object Studio {
    @Volatile
    private var instance: StudioEngine? = null

    fun engine(context: Context): StudioEngine {
        val existing = instance
        if (existing != null) return existing
        synchronized(this) {
            val again = instance
            if (again != null) return again
            val created = StudioEngine(context.applicationContext)
            instance = created
            return created
        }
    }
}

/**
 * Servicio en primer plano: mantiene vivo el proceso durante la escucha/captura
 * y muestra una notificación persistente con el estado y la acción DETENER.
 */
class StudioService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var engine: StudioEngine

    override fun onCreate() {
        super.onCreate()
        engine = Studio.engine(applicationContext)
        createChannel()
        scope.launch {
            var lastKey: String? = null
            engine.state.collect { st ->
                // La telemetría llega a 20 Hz; la notificación solo cambia con estado/formato.
                val key = "${st.phase}|${st.transport}|${st.pin}|${st.clientName}|${st.telemetry.config?.codec}|${st.telemetry.config?.sampleRate}"
                if (key == lastKey) return@collect
                lastKey = key
                try {
                    NotificationManagerCompat.from(this@StudioService).notify(NOTIF_ID, buildNotification(st))
                } catch (_: SecurityException) {
                    // Sin permiso POST_NOTIFICATIONS en Android 13+: la notificación no se muestra,
                    // pero el servicio en primer plano sigue activo.
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (action == ACTION_STOP) {
            engine.stopAll()
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            ServiceCompat.startForeground(
                this, NOTIF_ID, buildNotification(engine.state.value),
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0,
            )
        } catch (e: Exception) {
            engine.emitEvent("No se pudo iniciar el servicio en primer plano: ${e.message ?: "error"}")
            stopSelf()
            return START_NOT_STICKY
        }
        when (action) {
            ACTION_USB -> engine.startUsb(false)
            ACTION_ARM -> engine.arm()
            ACTION_BT -> {
                val mac = intent.getStringExtra(EXTRA_MAC)
                val name = intent.getStringExtra(EXTRA_NAME) ?: "PC"
                if (!mac.isNullOrBlank()) engine.startBluetooth(mac, name, false)
            }
            ACTION_SYNC -> Unit
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        engine.shutdown()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(CHANNEL_ID, "Estado de MicroPC Studio", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Muestra si el micrófono está escuchando o transmitiendo y permite detenerlo."
                setShowBadge(false)
                enableVibration(false)
                setSound(null, null)
            }
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(st: UiState): Notification {
        val text = when (st.phase) {
            Phase.IDLE -> "Desconectado"
            Phase.LISTENING -> {
                val via = if (st.transport == com.micropcstudio.app.core.TransportKind.USB) "USB" else "Bluetooth"
                "Esperando receptor ($via) · Código ${Auth.formatPin(st.pin ?: "------")}"
            }
            Phase.CONNECTED -> "Receptor conectado: ${st.clientName ?: "PC"}"
            Phase.STREAMING -> {
                val c = st.telemetry.config
                val fmt = if (c != null) "${Proto.codecShortName(c.codec)} · ${c.sampleRate} Hz" else "audio"
                "Transmitiendo micrófono · $fmt"
            }
        }
        val contentIntent = PendingIntent.getActivity(
            this, 1, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = PendingIntent.getService(
            this, 2, Intent(this, StudioService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_mic)
            .setContentTitle("MicroPC Studio")
            .setContentText(text)
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .addAction(0, "DETENER", stopIntent)
            .build()
    }

    companion object {
        const val CHANNEL_ID = "micropc_studio_state"
        const val NOTIF_ID = 1001

        const val ACTION_USB = "com.micropcstudio.app.action.START_USB"
        const val ACTION_BT = "com.micropcstudio.app.action.START_BT"
        const val ACTION_ARM = "com.micropcstudio.app.action.ARM"
        const val ACTION_STOP = "com.micropcstudio.app.action.STOP"
        const val ACTION_SYNC = "com.micropcstudio.app.action.SYNC"
        const val EXTRA_MAC = "mac"
        const val EXTRA_NAME = "name"

        fun startUsb(context: Context) {
            val i = Intent(context, StudioService::class.java).setAction(ACTION_USB)
            ContextCompat.startForegroundService(context, i)
        }

        fun startBluetooth(context: Context, mac: String, name: String) {
            val i = Intent(context, StudioService::class.java).setAction(ACTION_BT).putExtra(EXTRA_MAC, mac).putExtra(EXTRA_NAME, name)
            ContextCompat.startForegroundService(context, i)
        }

        fun arm(context: Context) {
            val i = Intent(context, StudioService::class.java).setAction(ACTION_ARM)
            ContextCompat.startForegroundService(context, i)
        }

        fun sync(context: Context) {
            val i = Intent(context, StudioService::class.java).setAction(ACTION_SYNC)
            context.startService(i)
        }
    }
}
