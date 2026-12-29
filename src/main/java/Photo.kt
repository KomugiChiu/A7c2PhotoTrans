package tw.komugi.alphawifi

import java.io.File
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

enum class Format(val mime: String) {
    JPG("image/jpeg"), RAW("image/x-sony-arw"), HEIF("image/heif");

    companion object {
        fun of(name: String): Format? {
            if (name.startsWith('.') || name.any { it < ' ' || it in "/\\" }) return null
            return when (name.substringAfterLast('.', "").uppercase()) {
                "JPG", "JPEG" -> JPG
                "ARW" -> RAW
                "HEIF", "HIF", "HEIC" -> HEIF
                else -> null
            }
        }
    }
}

// Identity is local to a single camera listing. Equal filenames can be distinct objects.
class Photo(
    val name: String, val bytes: Long, val format: Format,
    val thumbnail: suspend () -> ByteArray?,
    val download: suspend (File, (Long) -> Unit) -> Unit
)


suspend fun Photo.stage(file: File, progress: (Long) -> Unit) {
    check(bytes > 0) { "無法確認原檔大小" }
    check(file.usableSpace >= bytes) { "暫存空間不足" }
    download(file, progress)
    currentCoroutineContext().ensureActive()
    check(file.length() == bytes) { "原檔不完整，請重新傳輸" }
}
