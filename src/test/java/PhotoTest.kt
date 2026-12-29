package tw.komugi.alphawifi

import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class PhotoTest {
    @Test fun classifyCameraFiles() {
        assertEquals(Format.JPG, Format.of("DSC00001.Jpeg"))
        assertEquals(Format.RAW, Format.of("DSC00001.arw"))
        listOf("HIF", "heif", "HEIC").forEach { assertEquals(Format.HEIF, Format.of("A.$it")) }
        listOf("../photo.jpg", ".hidden.jpg", "movie.MP4", "folder\\A.jpg", "A.jpg\u0000").forEach {
            assertNull(Format.of(it))
        }
    }

    @Test fun onlySelectedOriginalsAreFetched() = runBlocking {
        val reads = mutableListOf<Int>()
        val sources = List(10) { index -> ByteArray(65536) { (index + it).toByte() } }
        val catalog = sources.mapIndexed { i, bytes ->
            Photo("Same.jpg", bytes.size.toLong(), Format.JPG, { byteArrayOf(i.toByte()) }) { file, _ ->
                reads.add(i)
                file.writeBytes(bytes)
            }
        }
        catalog.forEach { it.thumbnail() }
        assertTrue(reads.isEmpty())
        val file = File.createTempFile("test", ".part")
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            for (i in listOf(3, 7)) {
                catalog[i].stage(file) {}
                assertArrayEquals(digest.digest(sources[i]), digest.digest(file.readBytes()))
            }
            assertEquals(listOf(3, 7), reads)
        } finally { file.delete() }
    }

    @Test fun rejectTruncationOverrunAndUnknownLength() {
        val file = File.createTempFile("test", ".part")
        try {
            for (expected in listOf(0L, 1L, 3L)) {
                val photo = Photo("A.ARW", expected, Format.RAW, { null }) { f, _ -> f.writeBytes(byteArrayOf(1,2)) }
                assertThrows(IllegalStateException::class.java) { runBlocking { photo.stage(file) {} } }
            }
        } finally { file.delete() }
    }
}
