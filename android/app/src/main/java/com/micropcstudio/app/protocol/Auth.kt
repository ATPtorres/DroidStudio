package com.micropcstudio.app.protocol

import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Autenticación del protocolo v1:
 *   key            = PBKDF2-HMAC-SHA256(PIN, salt, iterations, 32 bytes)
 *   prueba cliente = HMAC-SHA256(key, "MPS1-AUTH-RECEIVER" || nonce)
 *   prueba servidor= HMAC-SHA256(key, "MPS1-AUTH-SERVER"   || nonce)
 * El PIN nunca viaja por el canal.
 */
object Auth {
    private const val RECEIVER_LABEL = "MPS1-AUTH-RECEIVER"
    private const val SERVER_LABEL = "MPS1-AUTH-SERVER"
    private val random = SecureRandom()

    fun randomBytes(n: Int): ByteArray = ByteArray(n).also { random.nextBytes(it) }

    /** PIN de 6 dígitos decimales (000000-999999), generado con SecureRandom. */
    fun generatePin(): String = String.format(java.util.Locale.US, "%06d", random.nextInt(1_000_000))

    fun deriveKey(pin: String, salt: ByteArray, iterations: Int): ByteArray {
        val spec = PBEKeySpec(pin.toCharArray(), salt, iterations, 256)
        return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
    }

    private fun hmac(key: ByteArray, label: String, nonce: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        mac.update(label.toByteArray(Charsets.US_ASCII))
        mac.update(nonce)
        return mac.doFinal()
    }

    fun receiverProof(key: ByteArray, nonce: ByteArray): ByteArray = hmac(key, RECEIVER_LABEL, nonce)

    fun serverProof(key: ByteArray, nonce: ByteArray): ByteArray = hmac(key, SERVER_LABEL, nonce)

    fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean = MessageDigest.isEqual(a, b)

    /** Formatea el PIN en grupos de 3 dígitos para mostrarlo en pantalla. */
    fun formatPin(pin: String): String =
        if (pin.length == 6) pin.substring(0, 3) + " " + pin.substring(3) else pin
}
