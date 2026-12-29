package tw.komugi.alphawifi

import java.io.*
import java.nio.ByteBuffer
import java.nio.ByteOrder.LITTLE_ENDIAN
import java.util.UUID

internal fun little(size: Int) = ByteBuffer.allocate(size).order(LITTLE_ENDIAN)
internal fun ByteBuffer.u16() = short.toInt() and 65535
internal fun ByteBuffer.u8() = get().toInt() and 255

internal fun deviceModel(info: ByteArray): String {
    val b = ByteBuffer.wrap(info).order(LITTLE_ENDIAN)
    fun string() = ByteArray(b.u8() * 2).also { b.get(it) }.toString(Charsets.UTF_16LE).trimEnd('\u0000')
    b.position(8)
    string() // vendor extension
    b.u16()
    repeat(5) {
        val count = b.int
        require(count in 0..b.remaining() / 2)
        b.position(b.position() + 2 * count)
    }
    string() // manufacturer
    return string()
}

internal class Link(input: InputStream, val output: OutputStream, private val release: () -> Unit, val initialized: () -> Unit = {}) : Closeable {
    val input = DataInputStream(BufferedInputStream(input, 65536))
    override fun close() = release()

    fun send(type: Int, payload: ByteArray = byteArrayOf()) {
        output.write(little(8 + payload.size).putInt(8 + payload.size).putInt(type).put(payload).array())
        output.flush()
    }

    fun header(): Pair<Int,Int> {
        val size = Integer.reverseBytes(input.readInt())
        require(size >= 8) { "無效的 PTP/IP 封包" }
        return Integer.reverseBytes(input.readInt()) to (size - 8)
    }

    fun take(size: Int, max: Int = 65536): ByteBuffer {
        require(size in 0..max)
        return little(size).also { input.readFully(it.array()) }
    }

    fun expect(type: Int): ByteBuffer {
        val (actual, size) = header()
        check(actual == type) { "PTP/IP 連線遭拒，請確認相機遙控模式及配對" }
        return take(size)
    }
}

// Remote mode uses OpenSession + SDIO v3, distinct from the gallery's extended session.
internal class WifiPtp(private val cmd: Link, private val eventChannel: () -> Link) {
    private val events by lazy(eventChannel)
    private var tx = 1
    private var broken = false
    var controls = emptySet<Int>()
        private set

    fun open(guid: UUID) {
        val name = "AlphaWifi\u0000".toByteArray(Charsets.UTF_16LE)
        cmd.send(1, little(20 + name.size).putLong(guid.mostSignificantBits)
            .putLong(guid.leastSignificantBits).put(name).putInt(0x10000).array())
        val ack = cmd.expect(2)
        events.send(3, little(4).putInt(ack.int).array())
        events.expect(4)
        events.initialized()
        val info = command(0x1001)
        check(deviceModel(info) == "ILCE-7CM2") {
            "相機沒有回報 ILCE-7CM2，已停止連線"
        }
        tx = 0
        command(0x1002, 1)
        for (phase in 1..2) command(0x9201, phase, 0, 0)
        for (attempt in 1..20) {
            val ext = ByteBuffer.wrap(command(0x9202, 300, 1)).order(LITTLE_ENDIAN)
            if (ext.hasRemaining()) {
                check(ext.u16() == 300) { "相機不支援 Sony 遙控協定 3.0" }
                fun codes(): Set<Int> {
                    val count = ext.int
                    require(count in 0..4096)
                    return List(count) { ext.u16() }.toSet()
                }
                codes()
                controls = codes()
                if (controls.isNotEmpty()) break
            }
            Thread.sleep(100)
        }
        check(controls.containsAll(listOf(0xd2c1, 0xd2c2))) { "相機未提供遙控快門" }
        command(0x9201, 3, 0, 0)
    }

    fun receiveEvents() {
        while (true) {
            val (type, length) = events.header()
            events.take(length)
            when (type) {
                13 -> events.send(14)
                8, 14 -> Unit
                else -> error("相機事件連線已中斷")
            }
        }
    }

    // Calls are serialized by the remote screen. A broken transaction must never be replayed.
    fun command(op: Int, vararg params: Int, payload: ByteArray? = null,
                stream: OutputStream? = null, expected: Long? = null): ByteArray {
        check(!broken) { "PTP/IP 已中斷，請重新連線" }
        val id = tx++
        val request = little(10 + params.size * 4).putInt(if (payload == null) 1 else 2)
            .putShort(op.toShort()).putInt(id)
        params.forEach { request.putInt(it) }
        broken = true
        cmd.send(6, request.array())
        if (payload != null) {
            cmd.send(9, little(12).putInt(id).putLong(payload.size.toLong()).array())
            cmd.send(12, little(4 + payload.size).putInt(id).put(payload).array())
        }
        val memory = ByteArrayOutputStream()
        val out = stream ?: memory
        val limit = expected ?: 4L * 1024 * 1024
        val buffer = ByteArray(32768)
        var announced: Long? = null
        var done = false
        var total = 0L
        while (true) {
            val (type, length) = cmd.header()
            when (type) {
                13 -> { check(length == 0); cmd.send(14) }
                9 -> {
                    check(length == 12 && announced == null)
                    val body = cmd.take(length)
                    check(body.int == id)
                    announced = body.long.also { check(it in -1L..limit) }
                }
                10, 12 -> {
                    check(announced != null && !done && length >= 4 && cmd.take(4).int == id)
                    var left = length - 4
                    total += left
                    check(total <= limit)
                    while (left > 0) {
                        val n = minOf(left, buffer.size)
                        cmd.input.readFully(buffer, 0, n)
                        out.write(buffer, 0, n)
                        left -= n
                    }
                    done = type == 12
                }
                7 -> {
                    val response = cmd.take(length, 26)
                    val code = response.u16()
                    check(response.int == id)
                    broken = false
                    if (code != 0x2001) throw CameraRefusal(code)
                    check(announced == null || (done && (announced == -1L || announced == total)))
                    check(expected == null || total == expected) { "原檔不完整" }
                    return memory.toByteArray()
                }
                else -> error("PTP/IP 回應錯誤，請重新連線")
            }
        }
    }
}
