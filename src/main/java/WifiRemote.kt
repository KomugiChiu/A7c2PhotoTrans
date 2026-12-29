package tw.komugi.alphawifi

import com.letter.alphapro.core.ptp.PtpObjectInfoParser
import java.nio.ByteBuffer
import java.nio.ByteOrder.LITTLE_ENDIAN
import kotlinx.coroutines.*

internal data class CameraSetting(
    val current: Long, val width: Int, val writable: Boolean,
    val values: List<Long>, val range: List<Long>, val text: String
) {
    fun next(direction: Int): ByteArray {
        require(direction == 1 || direction == -1)
        check(writable && width in 1..8) { "目前拍攝模式無法調整此參數" }
        val target = if (values.isNotEmpty()) {
            val index = values.indexOf(current)
            check(index >= 0 && index + direction in values.indices) { "已達可調整範圍邊界" }
            values[index + direction]
        } else {
            check(range.size == 3 && range[2] > 0) { "相機未提供可調整範圍" }
            Math.addExact(current, direction * range[2]).also {
                check(it in range[0]..range[1]) { "已達可調整範圍邊界" }
            }
        }
        return little(8).putLong(target).array().copyOf(width)
    }
}

internal fun settingsOf(bytes: ByteArray): Map<Int, CameraSetting> {
    val b = ByteBuffer.wrap(bytes).order(LITTLE_ENDIAN)
    val count = b.long.also { require(it in 0..4096L) }
    val result = mutableMapOf<Int, CameraSetting>()
    repeat(count.toInt()) {
        val code = b.u16()
        val type = b.u16()
        val writable = b.u8() == 1
        val enabled = b.u8() == 1
        var text = ""
        val scalar = type and 0x3fff
        require(type == 0xffff || scalar in 1..8)
        val width = if (type in 1..8) 1 shl ((type - 1) / 2) else 0
        fun value(): Long = when (type) {
            1 -> b.get().toLong()
            2 -> b.u8().toLong()
            3 -> b.short.toLong()
            4 -> b.u16().toLong()
            5 -> b.int.toLong()
            6 -> b.int.toLong() and 0xffffffffL
            7, 8 -> b.long
            0xffff -> {
                text = ByteArray(2 * b.u8()).also { b.get(it) }.toString(Charsets.UTF_16LE).trimEnd('\u0000')
                0L
            }
            else -> {
                val size = Math.multiplyExact(b.int, 1 shl ((scalar - 1) / 2))
                require(size in 0..b.remaining())
                b.position(b.position() + size)
                0L
            }
        }
        value()
        val current = value()
        val stringValue = text
        var values = emptyList<Long>()
        var range = emptyList<Long>()
        when (b.u8()) {
            0 -> Unit
            1 -> range = List(3) { value() }
            2 -> {
                values = List(b.u16()) { value() }
                repeat(b.u16()) { value() }
            }
            else -> error("無法解讀相機參數")
        }
        result[code] = CameraSetting(current, width, writable && enabled, values, range, stringValue)
    }
    return result
}

internal class WifiRemote(private val ptp: WifiPtp) : RemoteCamera() {
    private var snapshot = emptyMap<Int, CameraSetting>()
    fun refresh(): Map<Int, CameraSetting> = settingsOf(ptp.command(0x9209, 0)).also { snapshot = it }
    fun liveUrl() = snapshot[0xd278]?.text.orEmpty()

    fun display(control: Exposure): String {
        val value = snapshot[control.property]?.current ?: return "—"
        return when (control) {
            Exposure.ISO -> (value and 0xffffffL).let { if (it == 0xffffffL) "AUTO" else it.toString() }
            Exposure.APERTURE -> if (value == 0L || value == 65535L) "—" else "F" + value / 100.0
            Exposure.SPEED -> {
                val n = value ushr 16
                val d = value and 65535L
                when {
                    value == 0L -> "BULB"
                    d == 0L -> "—"
                    d == 1L -> "$n s"
                    else -> "$n/$d"
                }
            }
        }
    }

    override fun step(control: Exposure, direction: Int) {
        val prop = checkNotNull(refresh()[control.property]) { "相機沒有提供此參數" }
        val target = prop.next(direction)
        ptp.command(0x9205, control.property, payload = target)
        val actual = refresh()[control.property]?.current
        check(actual != null && little(8).putLong(actual).array().copyOf(target.size).contentEquals(target)) {
            "相機尚未確認參數變更，請查看機身"
        }
    }

    override fun press(property: Int, down: Boolean) {
        check(property in ptp.controls)
        ptp.command(0x9207, property, payload = byteArrayOf(if (down) 2 else 1, 0))
    }

    override suspend fun shoot(auto: Boolean): Photo? {
        if (auto) {
            val props = refresh()
            check(props[0xd222]?.current == 0x11L) { "請先設定 PC＋相機儲存" }
            check(props[0xd268]?.current == 1L) { "請先將傳輸影像尺寸設為原始尺寸" }
            check(props[0xd215]?.current == 0L) { "無法確認傳輸佇列為空，已暫停拍攝" }
        }
        currentCoroutineContext().ensureActive()
        gesture(true)
        if (!auto) return null
        val handle = 0xffffc001.toInt()
        repeat(30) {
            delay(400)
            val queue = checkNotNull(refresh()[0xd215]).current.toInt()
            if (queue and 0x8000 == 0) return@repeat
            check(queue and 0x7fff <= 1) { "有多個待傳檔案，請使用選片功能" }
            val info = PtpObjectInfoParser.parse(ptp.command(0x1008, handle))
            val format = checkNotNull(Format.of(info.filename)) { "不支援的影像格式" }
            return Photo(info.filename, info.fileSize, format, { null }) { file, _ ->
                file.outputStream().use { ptp.command(0x1009, handle, stream = it, expected = info.fileSize) }
            }
        }
        error("已送出快門，但相機沒有回報可下載的檔案")
    }
}
