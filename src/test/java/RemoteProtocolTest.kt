package tw.komugi.alphawifi

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder.LITTLE_ENDIAN
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class RemoteProtocolTest {
    private fun buffer(n: Int) = ByteBuffer.allocate(n).order(LITTLE_ENDIAN)
    private val replies = ArrayDeque<ByteArray>()
    private val sent = mutableListOf<ByteArray>()
    private val camera = SonyPc(UsbPtp({ sent.add(it) }, { bytes, limit ->
        val part = replies.removeFirst()
        require(part.size <= limit)
        part.copyInto(bytes)
        part.size
    }))

    private fun ok(tx: Int, code: Int = 0x2001) {
        replies.add(buffer(12).putInt(12).putShort(3).putShort(code.toShort()).putInt(tx).array())
    }

    private fun data(tx: Int, op: Int, payload: ByteArray) {
        replies.add(buffer(12).putInt(12 + payload.size).putShort(2).putShort(op.toShort()).putInt(tx).array())
        replies.addAll(payload.asList().chunked(4096).map { it.toByteArray() })
        ok(tx)
    }

    private fun objectInfo(size: Int): ByteArray {
        val name = "TEST.ARW\u0000"
        val b = buffer(53 + name.length * 2)
        b.putInt(8, size)
        b.position(52)
        b.put(name.length.toByte()).put(name.toByteArray(Charsets.UTF_16LE))
        return b.array()
    }

    @Test fun previewStripsEnvelopeAndChecksTransaction() {
        data(0, 0x1009, byteArrayOf(4, 5, -1, -40, 42, -1, -39, 0))
        assertArrayEquals(byteArrayOf(-1, -40, 42, -1, -39), camera.preview())
        ok(99)
        assertThrows(IllegalStateException::class.java) { camera.preview() }
    }

    @Test fun adjustSendsOneSignedStep() {
        ok(0)
        camera.step(Exposure.APERTURE, -1)
        assertEquals(0x5007, ByteBuffer.wrap(sent.first()).order(LITTLE_ENDIAN).getInt(12))
        assertEquals(-1, sent.last().last().toInt())
        assertThrows(IllegalArgumentException::class.java) { camera.step(Exposure.ISO, 2) }
    }

    @Test fun cancellationDuringFocusReleasesWithoutFiring() = runBlocking {
        ok(0)
        ok(1)
        val job = launch(start = CoroutineStart.UNDISPATCHED) { camera.gesture(true) }
        job.cancelAndJoin()
        assertEquals(4, sent.size)
        assertEquals(0xd2c1, ByteBuffer.wrap(sent[2]).order(LITTLE_ENDIAN).getInt(12))
        assertArrayEquals(byteArrayOf(1, 0), sent.last().copyOfRange(12, 14))
    }

    @Test fun refusedFullPressStillReleasesBothButtons() {
        ok(0)
        ok(1, 0x2019)
        ok(2)
        ok(3)
        assertThrows(CameraRefusal::class.java) { runBlocking { camera.gesture(true) } }
        assertEquals(listOf(2, 2, 1, 1), sent.chunked(2).map { it[1][12].toInt() })
    }

    @Test fun stalePhotoPreventsAutoCapture() {
        data(0, 0x1008, objectInfo(3))
        assertThrows(IllegalStateException::class.java) { runBlocking { camera.shoot(true) } }
        assertEquals(1, sent.size)
    }

    @Test fun autoCapturePreservesRawBytes() = runBlocking {
        val source = ByteArray(33001) { (it * 13).toByte() }
        ok(0, 0x2009)
        for (tx in 1..4) ok(tx)
        data(5, 0x1008, objectInfo(source.size))
        data(6, 0x1009, source)
        val photo = checkNotNull(camera.shoot(true))
        assertEquals("TEST.ARW", photo.name)
        val temp = File.createTempFile("capture", ".arw")
        try {
            photo.stage(temp) {}
            assertArrayEquals(source, temp.readBytes())
            assertTrue(replies.isEmpty())
        } finally { temp.delete() }
    }
}
