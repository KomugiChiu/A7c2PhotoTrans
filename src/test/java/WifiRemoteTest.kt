package tw.komugi.alphawifi

import com.jcraft.jsch.HostKeyRepository
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.*
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID

class WifiRemoteTest {
    private val replies = ByteArrayOutputStream()
    private val sent = ByteArrayOutputStream()
    private val eventSent = ByteArrayOutputStream()
    private fun packet(type: Int, body: ByteArray) =
        little(8 + body.size).putInt(8 + body.size).putInt(type).put(body).array()
    private fun reply(id: Int, bytes: ByteArray? = null) {
        if (bytes != null) {
            replies.write(packet(9, little(12).putInt(id).putLong(bytes.size.toLong()).array()))
            replies.write(packet(12, little(4 + bytes.size).putInt(id).put(bytes).array()))
        }
        replies.write(packet(7, little(6).putShort(0x2001).putInt(id).array()))
    }
    private fun client(): WifiPtp = WifiPtp(Link(replies.toByteArray().inputStream(), sent, {})) {
        Link(packet(4, byteArrayOf()).inputStream(), eventSent, {})
    }
    private fun handshake(model: String = "ILCE-7CM2") {
        replies.write(packet(2, little(4).putInt(64).array()))
        val name = (model + "\u0000").toByteArray(Charsets.UTF_16LE)
        reply(1, ByteArray(32) + (name.size / 2).toByte() + name)
        reply(0)
        reply(1)
        reply(2)
        reply(3, little(14).putShort(300).putInt(0).putInt(2)
            .putShort(0xd2c1.toShort()).putShort(0xd2c2.toShort()).array())
        reply(4)
    }

    @Test fun remoteHandshakeValidatesCameraAndCapabilities() {
        handshake()
        val ptp = client()
        ptp.open(UUID.randomUUID())
        assertEquals(setOf(0xd2c1, 0xd2c2), ptp.controls)
        assertArrayEquals(packet(3, little(4).putInt(64).array()), eventSent.toByteArray())
        val wire = Link(sent.toByteArray().inputStream(), ByteArrayOutputStream(), {})
        wire.expect(1)
        val commands = List(6) { wire.expect(6).apply { int }.u16() }
        assertEquals(listOf(0x1001, 0x1002, 0x9201, 0x9201, 0x9202, 0x9201), commands)
    }

    @Test fun wrongCameraIsRejectedBeforeControl() {
        handshake("ILCE-7C")
        val error = assertThrows(IllegalStateException::class.java) { client().open(UUID.randomUUID()) }
        assertTrue(error.message!!.contains("ILCE-7CM2"))
    }

    @Test fun staleResponseBreaksSessionWithoutRetry() {
        reply(50)
        val ptp = client()
        assertThrows(IllegalStateException::class.java) { ptp.command(0x9209, 0) }
        val size = sent.size()
        assertThrows(IllegalStateException::class.java) { ptp.command(0x9209, 0) }
        assertEquals(size, sent.size())
    }

    @Test fun fingerprintMustMatch() {
        val key = "key".toByteArray()
        val fingerprint = Base64.getEncoder().withoutPadding().encodeToString(
            MessageDigest.getInstance("SHA-256").digest(key))
        val verifier = CameraKey("SHA256:$fingerprint")
        assertEquals(HostKeyRepository.OK, verifier.check("camera", key))
        assertEquals(HostKeyRepository.CHANGED, verifier.check("camera", byteArrayOf(1)))
    }

    @Test fun propertyEnumerationAndLiveUrl() {
        val url = "http://localhost:60152/liveviewstream?x=1"
        val bytes = little(8).putLong(2).array() +
            little(21).putShort(0x5007).putShort(4).put(1).put(1)
                .putShort(280).putShort(400).put(2).putShort(3).putShort(280).putShort(400)
                .putShort(560).putShort(0).array() +
            little(8).putShort(0xd278.toShort()).putShort(-1).put(0).put(1).put(0)
                .put(url.length.toByte()).array() + url.toByteArray(Charsets.UTF_16LE) + 0.toByte()
        val props = settingsOf(bytes)
        assertEquals(url, props.getValue(0xd278).text)
        assertArrayEquals(little(2).putShort(560).array(), props.getValue(0x5007).next(1))
        assertThrows(IllegalStateException::class.java) { props.getValue(0xd278).next(1) }
    }

    @Test fun splitHttpChunksAndMultipleFrames() {
        val jpeg = byteArrayOf(-1, -40, 42, -1, -39)
        val frame = little(16).putInt(16).putInt(5).putInt(21).putInt(2).array() + jpeg + byteArrayOf(1,2)
        val http = ByteArrayOutputStream()
        http.write("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n".toByteArray())
        (frame + frame).asList().chunked(7).forEach {
            http.write("${it.size}\r\n".toByteArray() + it.toByteArray() + "\r\n".toByteArray())
        }
        val link = Link(http.toByteArray().inputStream(), sent, {})
        val stream = LiveStream(link, liveEndpoint("http://localhost:60152/liveviewstream?a=b"))
        repeat(2) { assertArrayEquals(jpeg, stream.frame()) }
        assertTrue(sent.toString().startsWith("GET /liveviewstream?a=b HTTP/1.1"))
    }

    private fun queue(value: Int) = little(8).putLong(3).array() +
        listOf(0xd222 to 17, 0xd268 to 1, 0xd215 to value).map { (code, v) ->
            little(11).putShort(code.toShort()).putShort(4).put(0).put(1)
                .putShort(0).putShort(v.toShort()).put(0).array()
        }.reduce { a, b -> a + b }

    @Test fun staleQueuePreventsShutter() {
        handshake()
        reply(5, queue(0x8001))
        val camera = WifiRemote(client().also { it.open(UUID.randomUUID()) })
        val error = assertThrows(IllegalStateException::class.java) { runBlocking { camera.shoot(true) } }
        assertTrue(error.message!!.contains("佇列"))
    }

    @Test fun shotTransfersExactFile() = runBlocking {
        handshake()
        reply(5, queue(0))
        for (i in 6..9) reply(i)
        reply(10, queue(0x8001))
        val source = ByteArray(102400) { it.toByte() }
        val name = "A.ARW\u0000".toByteArray(Charsets.UTF_16LE)
        reply(11, little(53).putInt(8, source.size).put(52, 6).array() + name)
        reply(12, source)
        val camera = WifiRemote(client().also { it.open(UUID.randomUUID()) })
        val shot = checkNotNull(camera.shoot(true))
        val file = File.createTempFile("test", ".part")
        try {
            shot.stage(file) {}
            assertArrayEquals(source, file.readBytes())
        } finally { file.delete() }
    }
}
