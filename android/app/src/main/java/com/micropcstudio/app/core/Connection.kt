package com.micropcstudio.app.core

import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket

/**
 * Abstracción mínima de un canal bidireccional de bytes con timeout de lectura.
 * Permite que SessionHandler funcione igual sobre TCP (USB/adb) y sobre RFCOMM (Bluetooth),
 * y también en tests JVM con sockets locales.
 */
interface Connection : Closeable {
    fun inputStream(): InputStream
    fun outputStream(): OutputStream
    fun setTimeout(ms: Int)
}

/** Conexión TCP (USB vía adb reverse/forward o tests). */
class TcpConnection(private val socket: Socket) : Connection {
    init {
        try {
            socket.tcpNoDelay = true
            socket.keepAlive = true
        } catch (_: Exception) {
        }
    }

    override fun inputStream(): InputStream = socket.getInputStream()
    override fun outputStream(): OutputStream = socket.getOutputStream()
    override fun setTimeout(ms: Int) {
        socket.soTimeout = ms
    }

    override fun close() {
        try {
            socket.close()
        } catch (_: Exception) {
        }
    }
}
