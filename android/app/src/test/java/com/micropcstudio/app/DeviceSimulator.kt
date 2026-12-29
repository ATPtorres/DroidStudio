package com.micropcstudio.app

import com.micropcstudio.app.core.SessionHandler
import com.micropcstudio.app.core.StreamPolicy
import com.micropcstudio.app.core.StreamTelemetry
import com.micropcstudio.app.core.TcpConnection
import com.micropcstudio.app.core.TransportKind
import com.micropcstudio.app.protocol.Proto
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Simulador JVM del teléfono para pruebas de integración reales con el receptor Python.
 *
 * Usa exactamente el mismo SessionHandler, protocolo, autenticación y códecs que la app Android,
 * pero con captura sintética (seno 440 Hz) en lugar de AudioRecord, y TCP local en lugar de adb/RFCOMM.
 *
 * Uso: ./gradlew simulator --args="PIN=123456 DURATION=20 DROP_AFTER=0"
 *   PIN        código de emparejamiento (6 dígitos)
 *   PORT       puerto TCP (por defecto 47110)
 *   DURATION   segundos antes de terminar (por defecto 20)
 *   DROP_AFTER si > 0, corta la primera sesión tras enviar N frames (prueba de reconexión)
 */
fun main(args: Array<String>) {
    val opts = HashMap<String, String>()
    for (a in args) {
        val i = a.indexOf('=')
        if (i > 0) opts[a.substring(0, i)] = a.substring(i + 1)
    }
    val pin = opts["PIN"] ?: "123456"
    val port = opts["PORT"]?.toIntOrNull() ?: Proto.DEFAULT_PORT
    val duration = opts["DURATION"]?.toLongOrNull() ?: 20L
    val dropAfter = opts["DROP_AFTER"]?.toIntOrNull() ?: 0

    val server = ServerSocket()
    server.reuseAddress = true
    server.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port))
    server.soTimeout = 500
    val deadline = System.nanoTime() + duration * 1_000_000_000L
    println("[SIM] escuchando en 127.0.0.1:$port · PIN=$pin · duración=${duration}s · dropAfter=$dropAfter")
    System.out.flush()

    val stop = AtomicBoolean(false)
    Runtime.getRuntime().addShutdownHook(Thread { stop.set(true) })

    var sessionNo = 0
    while (!stop.get() && System.nanoTime() < deadline) {
        val sock = try {
            server.accept()
        } catch (e: SocketTimeoutException) {
            continue
        }
        sessionNo++
        val n = sessionNo
        println("[SIM] conexión #$n aceptada")
        System.out.flush()
        val dropped = AtomicBoolean(false)
        val handlerRef = AtomicReference<SessionHandler>()
        val callbacks = object : SessionHandler.SessionCallbacks {
            override fun onAuthenticated(clientName: String, sessionId: Int) {
                println("[SIM] auth OK cliente='$clientName' sessionId=$sessionId")
                System.out.flush()
            }

            override fun onAuthFailed(attemptsLeft: Int) {
                println("[SIM] auth FALLIDA, intentos restantes=$attemptsLeft")
                System.out.flush()
            }

            override fun onTelemetry(t: StreamTelemetry) {
                if (t.active && dropAfter > 0 && !dropped.get() && t.framesSent >= dropAfter) {
                    if (dropped.compareAndSet(false, true)) {
                        println("[SIM] corte simulado tras ${t.framesSent} frames")
                        System.out.flush()
                        handlerRef.get()?.shutdown("Corte simulado de prueba")
                    }
                }
            }
        }
        val handler = SessionHandler(
            conn = TcpConnection(sock), transport = TransportKind.USB, pin = pin,
            deviceName = "Simulador JVM MicroPC", androidVersion = "JVM (pruebas)",
            supportedRates = listOf(48000), maxPcmBits = 16,
            codecsMask = Proto.CODEC_BIT_PCM16 or Proto.CODEC_BIT_ADPCM,
            policy = StreamPolicy(), factory = SyntheticCaptureFactory(), callbacks = callbacks,
            initiallyArmed = false, attemptsLeft = 3,
            log = { msg -> println("[SIM] $msg") },
        )
        handlerRef.set(handler)
        val res = handler.run()
        println("[SIM] sesión #$n terminada: auth=${res.authenticated} motivo='${res.reason}'")
        System.out.flush()
    }
    try {
        server.close()
    } catch (_: Exception) {
    }
    println("[SIM] fin")
    System.out.flush()
}
