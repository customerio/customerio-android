package io.customer.messagingpush.carousel

import io.customer.messagingpush.testutils.core.JUnitTest
import io.mockk.every
import java.io.File
import java.util.concurrent.TimeUnit
import org.amshove.kluent.shouldBeEqualTo
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class PushCarouselFilesTest : JUnitTest() {
    @TempDir lateinit var cacheDir: File

    @Test
    fun forNewCarousel_givenCarouselsNoLongerShowing_expectOnlyThoseStartedOverAMinuteAgoCleared() {
        every { contextMock.cacheDir } returns cacheDir
        val twoMinutesAgo = System.currentTimeMillis() - TimeUnit.MINUTES.toMillis(2)
        val carousels = File(cacheDir, "cio_push_carousels")
        val dismissed = File(carousels, "1").apply { mkdirs(); setLastModified(twoMinutesAgo) }
        val stillDownloading = File(carousels, "2").apply { mkdirs() }
        val showing = File(carousels, "3").apply { mkdirs(); setLastModified(twoMinutesAgo) }

        PushCarouselFiles.forNewCarousel(contextMock, notificationId = 4, showing = setOf(3))

        listOf(dismissed.exists(), stillDownloading.exists(), showing.exists()) shouldBeEqualTo listOf(false, true, true)
    }
}
