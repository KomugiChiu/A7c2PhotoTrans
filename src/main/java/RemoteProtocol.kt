package tw.komugi.alphawifi

import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder.LITTLE_ENDIAN
import com.letter.alphapro.core.ptp.PtpObjectInfoParser
import kotlinx.coroutines.*

/** USB PTP containers. One owner serializes all calls for the life of the session. */
internal class UsbPtp(
    private val write: (ByteArray) -> Unit,
    private val read: (ByteArray, Int) -> Int
) {
    private val buffer = ByteArray(16384)
    private var next = 0

    fun command(op: Int, vararg params: Int, payload: ByteArray? = null,
                stream: OutputStream? = null, expected: Long? = null): ByteArray {
        val tx = next++
        fun send(type: Short, bytes: ByteArray) {
            val packet = ByteBuffer.allocate(12 + bytes.size).order(LITTLE_ENDIAN)
            packet.putInt(packet.capacity()).putShort(type).putShort(op.toShort()).putInt(tx).put(bytes)
            write(packet.array())
        }
        val args = ByteBuffer.allocate(params.size * 4).order(LITTLE_ENDIAN)
        params.forEach { args.putInt(it) }
        send(1, args.array())
        if (payload != null) send(2, payload)
        val memory = ByteArrayOutputStream()
        val target = stream ?: memory
        var received = false
        while (true) {
            val n = read(buffer, buffer.size)
            check(n in 12..buffer.size) { "USB 回應中斷，請重新連線" }
            val header = ByteBuffer.wrap(buffer).order(LITTLE_ENDIAN)
            val length = header.int
            val type = header.short.toInt()
            val code = header.short.toInt() and 0xffff
            check(header.int == tx && length >= n) { "PTP 交易編號或長度錯誤" }
            if (type == 3) {
                check(length == n)
                if (code != 0x2001) throw CameraRefusal(code)
                check(expected == null || received) { "相機沒有傳回照片" }
                return memory.toByteArray()
            }
            check(!received && type == 2 && code == op && payload == null)
            check(if (expected != null) length - 12L == expected else length <= 8 * 1024 * 1024)
            received = true
            target.write(buffer, 12, n - 12)
            var left = length - n
            while (left > 0) {
                val requested = minOf(left, buffer.size)
                val count = read(buffer, requested)
                check(count in 1..requested) { "USB 照片不完整" }
                target.write(buffer, 0, count)
                left -= count
            }
        }
    }
}

internal class CameraRefusal(val code: Int) : Exception("相機拒絕指令 0x" + code.toString(16))

internal enum class Exposure(val title: String, val property: Int) {
    ISO("ISO", 0xd21e), APERTURE("光圈", 0x5007), SPEED("快門", 0xd20d)
}

internal abstract class RemoteCamera {
    abstract fun step(control: Exposure, direction: Int)
    protected abstract fun press(property: Int, down: Boolean)
    abstract suspend fun shoot(auto: Boolean): Photo?

    suspend fun gesture(shoot: Boolean) {
        try {
            press(0xd2c1, true)
            delay(if (shoot) 500L else 1200L)
            if (shoot) {
                try {
                    currentCoroutineContext().ensureActive()
                    press(0xd2c2, true)
                    delay(200)
                } finally { press(0xd2c2, false) }
            }
        } finally { press(0xd2c1, false) }
    }

}

internal class SonyPc(private val ptp: UsbPtp) : RemoteCamera() {
    private val photoHandle = 0xffffc001.toInt()
    private val liveHandle = 0xffffc002.toInt()
    private var opened = false
    private var priority = false

    fun open() {
        ptp.command(0x1002, 1)
        opened = true
        ptp.command(0x9201, 1, 0, 0)
        ptp.command(0x9201, 2, 0, 0)
        ptp.command(0x9202, 200)
        ptp.command(0x9201, 3, 0, 0)
        ptp.command(0x9209)
        ptp.command(0x9205, 0xd25a, payload = byteArrayOf(1))
        priority = true
    }

    fun close() {
        if (priority) runCatching { ptp.command(0x9205, 0xd25a, payload = byteArrayOf(0)) }
        if (opened) runCatching { ptp.command(0x1003) }
    }

    fun preview(): ByteArray? {
        val bytes = ptp.command(0x1009, liveHandle)
        val start = (0 until bytes.lastIndex).firstOrNull {
            bytes[it] == (-1).toByte() && bytes[it + 1] == 0xd8.toByte()
        } ?: return null
        val end = (bytes.lastIndex downTo start + 2).firstOrNull {
            bytes[it - 1] == (-1).toByte() && bytes[it] == 0xd9.toByte()
        } ?: return null
        return bytes.copyOfRange(start, end + 1)
    }

    override fun step(control: Exposure, direction: Int) {
        require(direction == -1 || direction == 1)
        ptp.command(0x9207, control.property, payload = byteArrayOf(direction.toByte()))
    }

    override fun press(property: Int, down: Boolean) {
        ptp.command(0x9207, property, payload = byteArrayOf(if (down) 2 else 1, 0))
    }

    // The PC transfer queue is independent of the card. Never consume an earlier queued file.
    private fun queued(waiting: Boolean = false) = try {
        PtpObjectInfoParser.parse(ptp.command(0x1008, photoHandle))
    } catch (e: CameraRefusal) {
        if (e.code != 0x2009 && !(waiting && e.code == 0x2019)) throw e
        null
    }

    override suspend fun shoot(auto: Boolean): Photo? {
        if (auto) check(queued() == null) { "已有待傳照片，請先清空傳輸佇列" }
        gesture(true)
        if (!auto) return null
        repeat(24) {
            delay(400)
            val info = queued(true) ?: return@repeat
            val format = checkNotNull(Format.of(info.filename)) { "無法辨識拍攝檔案" }
            return Photo(info.filename, info.fileSize, format, { null }) { file, _ ->
                file.outputStream().use { out ->
                    ptp.command(0x1009, photoHandle, stream = out, expected = info.fileSize)
                }
            }
        }
        error("已送出快門，未收到照片。請確認相機設為 PC＋相機儲存")
    }
}
