package tw.komugi.alphawifi

import android.content.ContentValues
import android.content.Context
import android.provider.MediaStore
import android.provider.MediaStore.MediaColumns.*
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File

// Each insert creates a new row. MediaStore assigns a unique name on collision.
suspend fun Context.importPhoto(photo: Photo, progress: (Long) -> Unit) {
    val file = File.createTempFile("camera-", ".part", cacheDir)
    try {
        photo.stage(file, progress)
        val values = ContentValues().apply {
            put(DISPLAY_NAME, photo.name)
            put(MIME_TYPE, if (photo.name.endsWith(".heic", true)) "image/heic" else photo.format.mime)
            put(RELATIVE_PATH, "Pictures/AlphaWifi")
            put(IS_PENDING, 1)
        }
        val resolver = contentResolver
        val uri = checkNotNull(resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values))
        try {
            checkNotNull(resolver.openOutputStream(uri)).use { output ->
                file.inputStream().use { check(it.copyTo(output, 131072) == photo.bytes) }
            }
            currentCoroutineContext().ensureActive()
            values.clear()
            values.put(IS_PENDING, 0)
            check(resolver.update(uri, values, null, null) == 1)
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw e
        }
    } finally {
        file.delete()
    }
}
