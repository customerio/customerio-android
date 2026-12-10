package io.customer.datapipelines.plugins

import io.customer.commontest.core.RobolectricTest
import org.amshove.kluent.shouldBeEqualTo
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class UploadFailureStoreTest : RobolectricTest() {

    private val store = UploadFailureStoreImpl(contextMock)

    @Test
    fun getFailureCount_givenNothingSaved_expectZero() {
        store.getFailureCount("key-a") shouldBeEqualTo 0
    }

    @Test
    fun setFailureCount_givenCounts_expectSavedPerWriteKey() {
        store.setFailureCount("key-a", 3)
        store.setFailureCount("key-b", 1)

        store.getFailureCount("key-a") shouldBeEqualTo 3
        store.getFailureCount("key-b") shouldBeEqualTo 1
    }

    @Test
    fun setFailureCount_givenZero_expectKeyRemoved() {
        store.setFailureCount("key-a", 3)

        store.setFailureCount("key-a", 0)

        store.getFailureCount("key-a") shouldBeEqualTo 0
        store.prefs().all.isEmpty() shouldBeEqualTo true
    }

    private fun UploadFailureStoreImpl.prefs() =
        contextMock.getSharedPreferences(prefsName, android.content.Context.MODE_PRIVATE)
}
