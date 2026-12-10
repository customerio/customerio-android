package io.customer.datapipelines.plugins

import android.content.Context
import androidx.core.content.edit
import io.customer.sdk.data.store.PreferenceStore
import io.customer.sdk.data.store.read

/**
 * How many flushes in a row uploaded nothing, per CDP write key (each key has its own queue).
 * Kept across app restarts so a cold start keeps backing off instead of retrying the whole queue.
 */
internal interface UploadFailureStore {
    fun getFailureCount(writeKey: String): Int

    /** 0 removes the saved count. */
    fun setFailureCount(writeKey: String, count: Int)
}

internal class UploadFailureStoreImpl(context: Context) : PreferenceStore(context), UploadFailureStore {
    override val prefsName: String by lazy {
        "io.customer.sdk.datapipelines_uploads.${context.packageName}"
    }

    override fun getFailureCount(writeKey: String): Int = prefs.read { getInt(key(writeKey), 0) } ?: 0

    override fun setFailureCount(writeKey: String, count: Int) = prefs.edit {
        if (count > 0) putInt(key(writeKey), count) else remove(key(writeKey))
    }

    private fun key(writeKey: String) = "failed_flushes_$writeKey"
}
