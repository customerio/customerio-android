package io.customer.datapipelines.storage

import android.content.SharedPreferences
import androidx.core.content.edit
import com.segment.analytics.kotlin.android.AndroidStorageImpl
import com.segment.analytics.kotlin.android.utilities.AndroidKVS
import com.segment.analytics.kotlin.core.Storage
import com.segment.analytics.kotlin.core.System
import com.segment.analytics.kotlin.core.UserInfo
import com.segment.analytics.kotlin.core.utilities.EventStream
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import sovran.kotlin.Store

/**
 * Segment's Android storage, except that the next launch starts with the user last given to [saveUser].
 *
 * Segment applies each identify and reset on a thread pool and saves the result on two more threads. So a sign-out
 * and the sign-in after it could overwrite each other, and the next launch started with nobody or the previous user.
 */
internal class CustomerIOStorage(
    private val prefs: SharedPreferences,
    eventStream: EventStream,
    private val store: Store,
    writeKey: String,
    fileIndexKey: String,
    private val ioDispatcher: CoroutineDispatcher
) : AndroidStorageImpl(AndroidKVS(prefs), eventStream, store, writeKey, fileIndexKey, ioDispatcher) {
    // Null until the first identify or reset. Until then Segment's own user is saved, for a new anonymous id
    @Volatile
    private var latestUser: UserInfo? = null

    // Same as Segment's, which saves every user it reports
    override suspend fun initialize() {
        store.subscribe(this, UserInfo::class, initialState = true, queue = ioDispatcher, handler = ::writeUser)
        store.subscribe(this, System::class, initialState = true, queue = ioDispatcher, handler = ::systemUpdate)
    }

    fun saveUser(user: UserInfo, scope: CoroutineScope) {
        latestUser = user
        // Not apply(): Android holds that back for 100 ms, and a crash before then would bring the previous user back
        scope.launch(ioDispatcher) { writeUser(user) }
    }

    // Whichever write runs last, it writes the latest user
    private fun writeUser(user: UserInfo) = synchronized(this) {
        val latest = latestUser ?: user
        prefs.edit(commit = true) {
            putString(Storage.Constants.AnonymousId.rawVal, latest.anonymousId)
            putString(Storage.Constants.UserId.rawVal, latest.userId)
            putString(Storage.Constants.Traits.rawVal, latest.traits?.toString())
        }
    }
}
