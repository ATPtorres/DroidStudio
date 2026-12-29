package com.micropcstudio.app

import com.micropcstudio.app.protocol.AuthFail
import com.micropcstudio.app.protocol.AuthOk
import com.micropcstudio.app.protocol.Challenge
import com.micropcstudio.app.protocol.ErrorMsg
import com.micropcstudio.app.protocol.FrameReader
import com.micropcstudio.app.protocol.Frames
import com.micropcstudio.app.protocol.Hello
import com.micropcstudio.app.protocol.Ping
import com.micropcstudio.app.protocol.Pong
import com.micropcstudio.app.protocol.Proto
import com.micropcstudio.app.protocol.ProtocolException
import com.micropcstudio.app.protocol.Stats
import com.micropcstudio.app.protocol.StartRequest
import com.micropcstudio.app.protocol.Stopped
import com.micropcstudio.app.protocol.StreamConfig
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class ProtocolTest {

    @Test
    fun frameHeaderLayoutIsLittleEndianAnd14Bytes() {
        val payload = byteArrayOf(1, 2, 3)
        val p = Frames.build(Proto.T_AUDIO, payload, seq = 0x01020304, flags = 0x0001)
        assertEquals(14 + 3, p.size)
        assertEquals('M'.code.toByte(), p[0])
        assertEquals('P'.code.toByte(), p[1])
        assertEquals(1, p[2].toInt())
        assertEquals(0x10, p[3].toInt())
        assertEquals(1, p[4].toInt())
        assertEquals(0, p[5].toInt())
        assertEquals(0x04, p[6].toInt())
        assertEquals(0x03, p[7].toInt())
        assertEquals(0x02, p[8].toInt())
        assertEquals(0x01, p[9].toInt())
        assertEquals(3, p[10].toInt())
        assertEquals(0, p[11].toInt())
        assertEquals(0, p[12].toInt())
        assertEquals(0, p[13].toInt())
        assertArrayEquals(payload, p.copyOfRange(14, 17))
    }

    @Test
    fun frameReaderReadsSequenceAndDetectsEof() {
        val out = ByteArrayOutputStream()
        out.write(Frames.build(Proto.T_PING, byteArrayOf(9, 9), seq = 7))
        out.write(Frames.build(Proto.T_BYE, ByteArray(0)))
        val reader = FrameReader(ByteArrayInputStream(out.toByteArray()))
        val f1 = reader.readFrame()!!
        assertEquals(Proto.T_PING, f1.type)
        assertEquals(7, f1.seq)
        assertArrayEquals(byteArrayOf(9, 9), f1.payload)
        val f2 = reader.readFrame()!!
        assertEquals(Proto.T_BYE, f2.type)
        assertEquals(0, f2.payload.size)
        assertNull(reader.readFrame())
    }

    @Test
    fun frameReaderRejectsBadMagicVersionAndLength() {
        val badMagic = Frames.build(Proto.T_PING, ByteArray(0)).also { it[0] = 'X'.code.toByte() }
        try {
            FrameReader(ByteArrayInputStream(badMagic)).readFrame()
            fail("Debía fallar")
        } catch (e: ProtocolException) {
            assertEquals(Proto.ERR_BAD_FRAME, e.code)
        }
        val badVer = Frames.build(Proto.T_PING, ByteArray(0)).also { it[2] = 9 }
        try {
            FrameReader(ByteArrayInputStream(badVer)).readFrame()
            fail("Debía fallar")
        } catch (e: ProtocolException) {
            assertEquals(Proto.ERR_BAD_VERSION, e.code)
        }
        val badLen = Frames.build(Proto.T_PING, ByteArray(0)).also { it[10] = 0xFF.toByte(); it[11] = 0xFF.toByte(); it[12] = 1 }
        try {
            FrameReader(ByteArrayInputStream(badLen)).readFrame()
            fail("Debía fallar")
        } catch (e: ProtocolException) {
            assertEquals(Proto.ERR_BAD_FRAME, e.code)
        }
    }

    @Test
    fun messagesRoundTrip() {
        val hello = Hello("Receptor Windows", "1.0.0", 1, 7, 10)
        val hello2 = Hello.decode(hello.encode())
        assertEquals(hello, hello2)

        val ch = Challenge(ByteArray(16) { 1 }, ByteArray(16) { 2 }, 20000, 1, "Infinix Hot 40 Pro", "Android 14 (API 34)", 48000, 24, 7)
        val ch2 = Challenge.decode(ch.encode())
        assertArrayEquals(ch.nonce, ch2.nonce)
        assertArrayEquals(ch.salt, ch2.salt)
        assertEquals(ch.iterations, ch2.iterations)
        assertEquals(ch.transport, ch2.transport)
        assertEquals(ch.deviceName, ch2.deviceName)
        assertEquals(ch.androidVersion, ch2.androidVersion)
        assertEquals(ch.nativeSampleRate, ch2.nativeSampleRate)
        assertEquals(ch.maxPcmBits, ch2.maxPcmBits)
        assertEquals(ch.codecsMask, ch2.codecsMask)

        val ok = AuthOk(ByteArray(32) { 3 }, 123456789)
        val ok2 = AuthOk.decode(ok.encode())
        assertArrayEquals(ok.serverMac, ok2.serverMac)
        assertEquals(ok.sessionId, ok2.sessionId)
        assertEquals(36, ok.encode().size)

        val fail = AuthFail(1, "Código incorrecto")
        assertEquals(fail, AuthFail.decode(fail.encode()))

        val start = StartRequest(Proto.CODEC_IMA_ADPCM, 20, 48000, 1, Proto.START_FLAG_ALLOW_FALLBACK)
        assertEquals(11, start.encode().size)
        assertEquals(start, StartRequest.decode(start.encode()))

        val cfg = StreamConfig(42, Proto.CODEC_PCM16, 48000, 1, 16, 10, 480, 960, 768000, 1, 0)
        assertEquals(25, cfg.encode().size)
        assertEquals(cfg, StreamConfig.decode(cfg.encode()))

        val stats = Stats(42, 1000, 999, 1, 960000, -18.5f, -3.25f, 5, 10, 12345)
        val stats2 = Stats.decode(stats.encode())
        assertEquals(36, stats.encode().size)
        assertEquals(stats, stats2)

        val ping = Ping(7, 987654321L)
        assertEquals(ping, Ping.decode(ping.encode()))
        assertEquals(12, ping.encode().size)
        val pong = Pong(7, 987654321L, 987700000L)
        assertEquals(pong, Pong.decode(pong.encode()))
        assertEquals(20, pong.encode().size)

        val stopped = Stopped(100, 98, 2)
        assertEquals(stopped, Stopped.decode(stopped.encode()))
        val err = ErrorMsg(Proto.ERR_UNSUPPORTED_CODEC, "no soportado")
        assertEquals(err, ErrorMsg.decode(err.encode()))
    }

    @Test
    fun messagesRejectTruncatedPayloads() {
        val truncated = listOf<() -> Any>(
            { Hello.decode(ByteArray(3)) },
            { Challenge.decode(ByteArray(10)) },
            { AuthOk.decode(ByteArray(10)) },
            { StartRequest.decode(ByteArray(5)) },
            { StreamConfig.decode(ByteArray(10)) },
            { Stats.decode(ByteArray(10)) },
            { Ping.decode(ByteArray(3)) },
            { Pong.decode(ByteArray(3)) },
            { Stopped.decode(ByteArray(3)) },
            { ErrorMsg.decode(ByteArray(1)) },
        )
        for (f in truncated) {
            try {
                f()
                fail("Debía lanzar ProtocolException")
            } catch (e: ProtocolException) {
                assertTrue(e.code == Proto.ERR_BAD_FRAME)
            }
        }
    }
}
