package tw.komugi.alphawifi

import java.io.*
import java.net.URI
import java.nio.ByteBuffer
import java.nio.ByteOrder.LITTLE_ENDIAN

private fun InputStream.line(): String = buildString {
    while (true) {
        val c = read()
        if (c == -1) throw EOFException()
        if (c == 13) {
            require(read() == 10)
            break
        }
        require(length < 8192)
        append(c.toChar())
    }
}

private class Chunked(private val source: InputStream) : InputStream() {
    private var remaining = 0L
    override fun read(): Int {
        val byte = ByteArray(1)
        return if (read(byte, 0, 1) < 0) -1 else byte[0].toInt() and 255
    }
    override fun read(bytes: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        if (remaining < 0) return -1
        if (remaining == 0L) {
            remaining = source.line().substringBefore(';').trim().toLong(16)
            require(remaining >= 0)
            if (remaining == 0L) {
                remaining = -1
                return -1
            }
        }
        val count = source.read(bytes, off, minOf(remaining, len.toLong()).toInt())
        if (count < 1) throw EOFException()
        remaining -= count
        if (remaining == 0L) require(source.line().isEmpty())
        return count
    }
}

// Never follow redirects or let a camera-supplied URL choose another host.
internal fun liveEndpoint(raw: String): URI {
    val uri = URI(raw)
    require(uri.scheme == "http" && uri.host != null && uri.port in 1024..65535 &&
        uri.userInfo == null && uri.fragment == null && uri.rawPath.startsWith("/"))
    return uri
}

internal class LiveStream(channel: Link, uri: URI) {
    private val body: DataInputStream
    init {
        val path = uri.rawPath + (uri.rawQuery?.let { "?$it" } ?: "")
        channel.output.write("GET $path HTTP/1.1\r\nHost: localhost:${uri.port}\r\nAccept-Encoding: identity\r\n\r\n"
            .toByteArray(Charsets.US_ASCII))
        channel.output.flush()
        val input = channel.input
        check(input.line().split(' ').getOrNull(1) == "200")
        var chunked = false
        var headers = 0
        while (true) {
            val line = input.line()
            if (line.isEmpty()) break
            require(++headers <= 64)
            if (line.substringBefore(':').equals("transfer-encoding", true)) {
                require(line.substringAfter(':').trim().equals("chunked", true))
                chunked = true
            }
        }
        body = if (chunked) DataInputStream(Chunked(input)) else input
    }

    fun frame(): ByteArray {
        val header = ByteBuffer.wrap(ByteArray(16).also(body::readFully)).order(LITTLE_ENDIAN)
        val offset = header.int
        val size = header.int
        val meta = header.int
        val metaSize = header.int
        require(offset >= 16 && size > 0 && metaSize >= 0 && (metaSize == 0 || meta >= 16))
        val total = maxOf(offset.toLong() + size, meta.toLong() + metaSize)
        require(total <= 8L * 1024 * 1024)
        val data = ByteArray(total.toInt() - 16)
        body.readFully(data)
        return data.copyOfRange(offset - 16, offset - 16 + size)
    }
}
