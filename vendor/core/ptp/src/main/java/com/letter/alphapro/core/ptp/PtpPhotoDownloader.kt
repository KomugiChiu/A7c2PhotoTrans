package com.letter.alphapro.core.ptp
// AlphaWifi modification: retain only the original chunked download routine.
import java.io.OutputStream
import kotlinx.coroutines.ensureActive

object PtpPhotoDownloader {
    const val CHUNK_SIZE = 512 * 1024 // 512 KB chunks

    /** Shared by both destinations; no Android storage is needed to test wire recovery. */
    internal suspend fun downloadStream(
        client: PtpIpClient,
        metadata: PtpImageMetadata,
        outputStream: OutputStream,
        sessionEpoch: Long,
        onProgress: suspend (Long) -> Unit
    ) {
        client.reconnectIfNeeded(sessionEpoch)
        var offset = 0L
        val total = metadata.fileSize
        while (offset < total) {
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            val length = minOf(CHUNK_SIZE.toLong(), total - offset).toInt()
            val chunk = client.readPartialObjectWithRecovery(metadata, offset, length, sessionEpoch)
            if (chunk.isEmpty() || chunk.size > length) {
                throw java.io.IOException("Invalid PTP chunk (${chunk.size} bytes, requested=$length, offset=$offset, total=$total)")
            }
            // A failed attempt has written nothing. Only a complete successful chunk advances
            // the local offset, so retrying the same remote range cannot duplicate local data.
            outputStream.write(chunk)
            offset += chunk.size
            onProgress(offset)
        }
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        outputStream.flush()
    }
}
