package io.customer.messagingpush.story

import io.customer.messagingpush.testutils.core.JUnitTest
import io.mockk.every
import java.io.File
import java.util.concurrent.TimeUnit
import org.amshove.kluent.shouldBeEqualTo
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class PushStoryFilesTest : JUnitTest() {
    @TempDir lateinit var cacheDir: File

    @Test
    fun forNewStory_givenStoriesNoLongerShowing_expectOnlyThoseStartedOverAMinuteAgoCleared() {
        every { contextMock.cacheDir } returns cacheDir
        val twoMinutesAgo = System.currentTimeMillis() - TimeUnit.MINUTES.toMillis(2)
        val stories = File(cacheDir, "cio_push_stories")
        val dismissed = File(stories, "1").apply { mkdirs(); setLastModified(twoMinutesAgo) }
        val stillDownloading = File(stories, "2").apply { mkdirs() }
        val showing = File(stories, "3").apply { mkdirs(); setLastModified(twoMinutesAgo) }

        PushStoryFiles.forNewStory(contextMock, notificationId = 4, showing = setOf(3))

        listOf(dismissed.exists(), stillDownloading.exists(), showing.exists()) shouldBeEqualTo listOf(false, true, true)
    }
}
