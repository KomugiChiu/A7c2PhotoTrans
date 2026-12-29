package tw.komugi.alphawifi

import kotlinx.coroutines.CompletableDeferred

/** One gallery at a time. Only a fully published batch can return the connection to standby. */
internal class GalleryCycle {
    private val completed = CompletableDeferred<Int>()
    private val browse = CompletableDeferred<Unit>()

    fun published(count: Int) {
        require(count > 0)
        completed.complete(count)
    }

    suspend fun awaitPublished() = completed.await()
    fun browseAgain() = browse.complete(Unit)
    suspend fun awaitBrowse() = browse.await()
}

internal suspend fun smartGallery(
    open: suspend (GalleryCycle) -> Unit,
    standby: suspend (GalleryCycle, Int) -> Unit
) {
    while (true) {
        val cycle = GalleryCycle()
        open(cycle) // PTP and Wi-Fi cleanup finishes before standby becomes visible.
        standby(cycle, cycle.awaitPublished())
    }
}
