package io.customer.datapipelines.storage

import android.app.Application
import android.content.Context
import android.os.Build
import com.segment.analytics.kotlin.android.AndroidStorageImpl
import com.segment.analytics.kotlin.android.utilities.AndroidKVS
import com.segment.analytics.kotlin.core.Analytics
import com.segment.analytics.kotlin.core.Storage
import com.segment.analytics.kotlin.core.StorageProvider
import com.segment.analytics.kotlin.core.utilities.FileEventStream
import java.io.File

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
        val prefs = context.getSharedPreferences("analytics-android-$writeKey", Context.MODE_PRIVATE)
        val eventStream = FileEventStream(context.getDir(EVENTS_DIRECTORY, Context.MODE_PRIVATE))
        // Segment only finishes a batch this process has written to, so an earlier process's open batch would
        // wait for the next event. Opened here, the background job's flush sends it.
        if (isProcessThatRunsJobs(context)) {
            val openBatch = "$writeKey-${prefs.getInt(fileIndexKey(writeKey), 0)}.tmp"
            runCatching { if (File(eventStream.directory, openBatch).exists()) eventStream.openOrCreate(openBatch) }
        }
        return AndroidStorageImpl(
            propertiesFile = AndroidKVS(prefs),
            eventStream = eventStream,
            store = analytics.store,
            writeKey = writeKey,
            fileIndexKey = fileIndexKey(writeKey),
            ioDispatcher = analytics.fileIODispatcher
        )
    }

    /**
     * The background job needs Android 15 and runs in the app's main process. Another process of the app must not
     * open the batch: it can be the main one's current batch, and events either of them adds after the other sent
     * it would be lost.
     */
    private fun isProcessThatRunsJobs(context: Context): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM &&
            Application.getProcessName() == context.applicationInfo.processName
}
