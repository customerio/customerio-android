package io.customer.messagingpush.carousel

import android.content.Context
import io.customer.messagingpush.util.BitmapDownloader
import io.customer.sdk.core.di.SDKComponent
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * One carousel notification's directory: its card images, the fallback push's image, and the [State] a redraw
 * starts from. A carousel that is no longer showing has no directory, which is how a queued redraw knows to stop.
 */
internal class PushCarouselFiles private constructor(val notificationId: Int, private val dir: File) {

    /** [cards] are the indexes of the carousel's cards that downloaded, and [current] the position showing among them. */
    @Serializable
    data class State(
        val data: Map<String, String>,
        val channelId: String,
        val postedAt: Long,
        val cards: List<Int>,
        val current: Int
    )

    /** [cards] are the indexes of the carousel's cards whose images downloaded. */
    class Downloads(val cards: List<Int>, val fallbackImage: File?)

    fun card(index: Int) = File(dir, "card-$index")

    /**
     * Downloads every card, and the fallback push's image unless it's also a card, in parallel and by one
     * deadline: the time a single rich push image gets today, so a carousel that falls back is no slower.
     * Images stream to disk, so memory stays at a read buffer per download whatever the card count.
     */
    fun download(carousel: PushCarousel, fallbackImageUrl: String?): Downloads {
        dir.mkdirs()
        val deadline = BitmapDownloader.deadline()
        val fallbackCard = carousel.cards.indexOfFirst { it.image == fallbackImageUrl }
        val targets = carousel.cards.mapIndexed { index, card -> card.image to card(index) } +
            listOfNotNull(fallbackImageUrl?.takeIf { fallbackCard < 0 }?.let { it to File(dir, "fallback") })
        val scope = CoroutineScope(SDKComponent.dispatchersProvider.background)
        val downloads = targets.map { (url, file) -> scope.async { BitmapDownloader.downloadToFile(url, file, deadline) } }
        // A read already blocked can outlast the deadline, so stop waiting at it and count a late image as failed.
        val downloaded = runBlocking {
            downloads.map { download ->
                val millisLeft = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()).coerceAtLeast(1)
                withTimeoutOrNull(millisLeft) { download.await() } ?: false
            }
        }
        val fallbackImage = when {
            fallbackImageUrl == null -> null
            fallbackCard >= 0 -> card(fallbackCard).takeIf { downloaded[fallbackCard] }
            else -> targets.last().second.takeIf { downloaded.last() }
        }
        return Downloads(cards = carousel.cards.indices.filter { downloaded[it] }, fallbackImage = fallbackImage)
    }

    fun readState(): State? = runCatching { Json.decodeFromString<State>(stateFile().readText()) }.getOrNull()

    fun writeState(state: State) {
        // Renamed into place so a reader never sees half a file.
        val partial = File(dir, "$STATE_FILE.partial")
        partial.writeText(Json.encodeToString(State.serializer(), state))
        if (!partial.renameTo(stateFile())) throw IOException("Couldn't save the push carousel's state")
    }

    fun delete() {
        dir.deleteRecursively()
    }

    private fun stateFile() = File(dir, STATE_FILE)

    companion object {
        private const val ROOT = "cio_push_carousels"
        private const val STATE_FILE = "state.json"

        fun of(context: Context, notificationId: Int) =
            PushCarouselFiles(notificationId, File(File(context.cacheDir, ROOT), notificationId.toString()))

        /**
         * The files for a carousel arriving now. Clears out carousels no longer [showing]: a tap or swipe deletes its
         * carousel's files, but a reboot or a force stop removes notifications without a delete intent. A carousel that
         * started in the last minute may still be downloading, so it stays.
         */
        fun forNewCarousel(context: Context, notificationId: Int, showing: Set<Int>): PushCarouselFiles {
            val settled = System.currentTimeMillis() - TimeUnit.MINUTES.toMillis(1)
            File(context.cacheDir, ROOT).listFiles()
                ?.filter { it.name.toIntOrNull() !in showing && it.lastModified() < settled }
                ?.forEach { it.deleteRecursively() }
            return of(context, notificationId)
        }
    }
}
