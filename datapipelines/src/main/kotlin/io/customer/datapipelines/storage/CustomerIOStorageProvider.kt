package io.customer.datapipelines.storage

import android.content.Context
import com.segment.analytics.kotlin.android.AndroidStorageImpl
import com.segment.analytics.kotlin.android.utilities.AndroidKVS
import com.segment.analytics.kotlin.core.Analytics
import com.segment.analytics.kotlin.core.Storage
import com.segment.analytics.kotlin.core.StorageProvider
import com.segment.analytics.kotlin.core.utilities.FileEventStream

/**
 * Segment's `AndroidStorageProvider` with the queued batches in a folder only this SDK uses.
 *
 * Segment keeps every write key's batches in one `segment-disk-queue` folder and uploads every finished
 * batch in it. An app that also runs Segment's own SDK would otherwise have each client upload the
 * other's batches to its own host, where they are dropped. Identity and the batch index stay in the
 * same `analytics-android-<key>` prefs as before.
 */
internal object CustomerIOStorageProvider : StorageProvider {
    const val EVENTS_DIRECTORY = "customerio-disk-queue"

    // Prefs entry with the key's batch index; its open batch is `<writeKey>-<index>.tmp`
    fun fileIndexKey(writeKey: String) = "segment.events.file.index.$writeKey"

    override fun createStorage(vararg params: Any): Storage {
        val analytics = params[0] as Analytics
        val context = params[1] as Context
        val writeKey = analytics.configuration.writeKey
        return AndroidStorageImpl(
            propertiesFile = AndroidKVS(context.getSharedPreferences("analytics-android-$writeKey", Context.MODE_PRIVATE)),
            eventStream = FileEventStream(context.getDir(EVENTS_DIRECTORY, Context.MODE_PRIVATE)),
            store = analytics.store,
            writeKey = writeKey,
            fileIndexKey = fileIndexKey(writeKey),
            ioDispatcher = analytics.fileIODispatcher
        )
    }
}
