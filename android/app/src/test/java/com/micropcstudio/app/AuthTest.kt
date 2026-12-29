package com.micropcstudio.app

import com.micropcstudio.app.protocol.Auth
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AuthTest {

    private fun hex(b: ByteArray): String = b.joinToString("") { "%02x".format(it) }

    private fun unhex(s: String): ByteArray = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    // Vectores calculados con hashlib.pbkdf2_hmac / hmac de Python (ver herramientas/vectores.py)
    @Test
    fun pbkdf2AndProofsMatchPythonReference() {
        val salt = ByteArray(16) { it.toByte() }
        val nonce = ByteArray(16) { (0xa0 + it).toByte() }
        val key = Auth.deriveKey("123456", salt, 20000)
        assertEquals("437dbb1231a338815f7e94db9542b7c5eb954b190b236a5e185740e4f267329d", hex(key))
        assertEquals("a0e55dd26dbe214c1668301630e14a0e54c335f5e41764fbfc7d99a0ccb4808b", hex(Auth.receiverProof(key, nonce)))
        assertEquals("c81c412fc2e54402b78da3a12c4f1a34b3c844c7f161552c32fe310d51290560", hex(Auth.serverProof(key, nonce)))
        assertTrue(Auth.constantTimeEquals(Auth.receiverProof(key, nonce), unhex("a0e55dd26dbe214c1668301630e14a0e54c335f5e41764fbfc7d99a0ccb4808b")))
        assertNotEquals(hex(Auth.receiverProof(key, nonce)), hex(Auth.serverProof(key, nonce)))
    }

    @Test
    fun wrongPinProducesDifferentProof() {
        val salt = ByteArray(16) { 7 }
        val nonce = ByteArray(16) { 9 }
        val k1 = Auth.deriveKey("123456", salt, 20000)
        val k2 = Auth.deriveKey("123457", salt, 20000)
        assertNotEquals(hex(Auth.receiverProof(k1, nonce)), hex(Auth.receiverProof(k2, nonce)))
    }

    @Test
    fun pinIsSixDigitsAndFormattedInTwoGroups() {
        repeat(200) {
            val pin = Auth.generatePin()
            assertTrue(Regex("\\d{6}").matches(pin))
            assertEquals(7, Auth.formatPin(pin).length)
            assertEquals(' ', Auth.formatPin(pin)[3])
        }
    }
}
