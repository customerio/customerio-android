package io.customer.messagingpush.livenotification

import android.content.Context
import androidx.core.content.edit
import java.util.concurrent.TimeUnit

/**
 * Persistent live-notification state (dedicated SharedPreferences file):
 * per-`activity_type` registration signatures, per-`activity_id` last-seen
 * timestamps for the out-of-order guard, activity types and server-sent expiries.
 */
internal class LiveNotificationStore(context: Context) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /**
     * One-time cleanup for the namespace rename: drops registration signatures
     * keyed under the old `io.customer.liveactivities.*` namespace. Idempotent.
     *
     * @return the number of stale registration signatures cleared.
     */
    fun migrate(): Int {
        val stale = prefs.all.keys.filter {
            it.startsWith(REG_PREFIX) && it.contains(LEGACY_ACTIVITY_TYPE_PREFIX)
        }
        if (stale.isNotEmpty()) {
            prefs.edit { stale.forEach { remove(it) } }
        }
        return stale.size
    }

    // --- Registration dedup (per activity_type) ---

    fun registrationSignature(activityType: String): String? =
        prefs.getString(REG_PREFIX + activityType, null)

    fun setRegistrationSignature(activityType: String, signature: String) {
        prefs.edit { putString(REG_PREFIX + activityType, signature) }
    }

    /** Clears all registration signatures, forcing re-registration (e.g. on reset / token deletion). */
    fun clearRegistrations() {
        prefs.edit {
            prefs.all.keys.filter { it.startsWith(REG_PREFIX) }.forEach { remove(it) }
        }
    }

    // --- Out-of-order / dedup guard (per activity_id) ---

    /** The last `timestamp` seen for [activityId], or null if none recorded. */
    fun lastTimestamp(activityId: String): Long? =
        prefs.getString(TS_PREFIX + activityId, null)?.substringBefore('|')?.toLongOrNull()

    fun setLastTimestamp(activityId: String, timestamp: Long, now: Long = System.currentTimeMillis()) {
        prefs.edit { putString(TS_PREFIX + activityId, "$timestamp|$now") }
    }

    /**
     * Reclaims every per-activity entry (timestamp + activity type + ended marker + expiry) whose most
     * recent write is older than [ttlMs]. Intended to run on app launch.
     *
     * Every family is swept, not just `ts:`: a push that arrives without a `timestamp`
     * records an activity type and possibly an ended marker but no timestamp entry, so keying
     * reclamation off `ts:` alone would leak those entries forever and keep inflating
     * [trackedActivityIds]. An id is only dropped once *all* of its present entries have aged
     * out, so a fresh write in one family always keeps the whole id alive.
     */
    fun trimStaleTimestamps(ttlMs: Long = DEFAULT_TS_TTL_MS, now: Long = System.currentTimeMillis()) {
        // activity id -> most recent write time across its entries; null once any entry's write
        // time is unknown but a newer one may still be found (unknown is treated as oldest).
        val lastWriteByActivityId = mutableMapOf<String, Long?>()

        fun record(activityId: String, writtenAt: Long?) {
            if (!lastWriteByActivityId.containsKey(activityId)) {
                lastWriteByActivityId[activityId] = writtenAt
                return
            }
            val known = lastWriteByActivityId[activityId]
            if (known == null || (writtenAt != null && writtenAt > known)) {
                lastWriteByActivityId[activityId] = writtenAt ?: known
            }
        }

        for ((key, value) in prefs.all) {
            val raw = value as? String
            when {
                key.startsWith(TS_PREFIX) ->
                    record(key.removePrefix(TS_PREFIX), raw?.substringAfterLast('|')?.toLongOrNull())
                key.startsWith(TYPE_PREFIX) ->
                    record(key.removePrefix(TYPE_PREFIX), raw?.writeTimeOrNull())
                key.startsWith(EXPIRY_PREFIX) ->
                    record(key.removePrefix(EXPIRY_PREFIX), raw?.writeTimeOrNull())
                key.startsWith(END_PREFIX) ->
                    record(key.removePrefix(END_PREFIX), raw?.toLongOrNull())
            }
        }

        val staleActivityIds = lastWriteByActivityId
            .filterValues { lastWrite -> lastWrite == null || now - lastWrite > ttlMs }
            .keys
        if (staleActivityIds.isNotEmpty()) {
            prefs.edit {
                for (id in staleActivityIds) ACTIVITY_PREFIXES.forEach { remove(it + id) }
            }
        }
    }

    // --- Terminal state (per activity_id) ---

    /**
     * True once [activityId] has reached a terminal state (local end, remote end,
     * or user dismissal). `activity_id`s are unique per activity and `end` is
     * terminal, so any later event for an ended id is stale and must be dropped.
     */
    fun isEnded(activityId: String): Boolean =
        prefs.contains(END_PREFIX + activityId)

    /**
     * Marks [activityId] terminal, returning `true` only if this call set it (i.e.
     * it was not already ended). Callers use the return value to report `end` at
     * most once per id. The marker is never cleared per-id; it is reclaimed by
     * [trimStaleTimestamps] (TTL) and [clearAllActivities] (logout). Synchronized so two
     * threads can't both claim it.
     */
    @Synchronized
    fun markEnded(activityId: String, now: Long = System.currentTimeMillis()): Boolean {
        if (prefs.contains(END_PREFIX + activityId)) return false
        prefs.edit { putString(END_PREFIX + activityId, now.toString()) }
        return true
    }

    // --- Activity type (per activity_id) ---

    /** The activity type last rendered for [activityId], or null if unknown. */
    fun activityType(activityId: String): String? =
        prefs.getString(TYPE_PREFIX + activityId, null)?.let { stored ->
            // Values are stamped `type|writeTimeMillis` so [trimStaleTimestamps] can age them
            // out. Split from the right so a customer-defined type containing '|' round-trips,
            // and fall back to the raw value for entries written before stamping existed.
            if (stored.writeTimeOrNull() != null) stored.substringBeforeLast('|') else stored
        }

    fun setActivityType(activityId: String, activityType: String, now: Long = System.currentTimeMillis()) {
        prefs.edit { putString(TYPE_PREFIX + activityId, "$activityType|$now") }
    }

    fun clearActivityType(activityId: String) {
        prefs.edit { remove(TYPE_PREFIX + activityId) }
    }

    // --- Expiry (per activity_id) ---

    /** The expiry (Unix seconds) the server last sent for [activityId], or null if it sent none. */
    fun expiresAt(activityId: String): Long? =
        prefs.getString(EXPIRY_PREFIX + activityId, null)?.substringBefore('|')?.toLongOrNull()

    /** Ignored once [activityId] has ended, as nothing would clear it. */
    @Synchronized
    fun setExpiresAt(activityId: String, expiresAt: Long, now: Long = System.currentTimeMillis()) {
        if (isEnded(activityId)) return
        prefs.edit { putString(EXPIRY_PREFIX + activityId, "$expiresAt|$now") }
    }

    fun clearExpiresAt(activityId: String) {
        prefs.edit { remove(EXPIRY_PREFIX + activityId) }
    }

    /** Every activity id the SDK currently tracks (rendered and not yet ended). */
    fun trackedActivityIds(): Set<String> =
        prefs.all.keys
            .filter { it.startsWith(TYPE_PREFIX) }
            .map { it.removePrefix(TYPE_PREFIX) }
            .toSet()

    /** Clears all per-activity state (timestamps + types + ended markers + expiries). Used on logout/reset. */
    fun clearAllActivities() {
        prefs.edit {
            prefs.all.keys
                .filter { key -> ACTIVITY_PREFIXES.any { key.startsWith(it) } }
                .forEach { remove(it) }
        }
    }

    /**
     * The trailing `|writeTimeMillis` stamp on a stored value, or null when the value carries
     * no stamp (written by a build predating stamping, so treated as arbitrarily old).
     */
    private fun String.writeTimeOrNull(): Long? =
        if (contains('|')) substringAfterLast('|').toLongOrNull() else null

    companion object {
        private const val PREFS_NAME = "io.customer.messagingpush.live_notifications"
        private const val REG_PREFIX = "reg:"
        private const val TS_PREFIX = "ts:"
        private const val TYPE_PREFIX = "type:"
        private const val END_PREFIX = "end:"
        private const val EXPIRY_PREFIX = "exp:"
        private val ACTIVITY_PREFIXES = listOf(TS_PREFIX, TYPE_PREFIX, END_PREFIX, EXPIRY_PREFIX)

        // Old built-in namespace, replaced by `io.customer.livenotifications.` — used only by migrate().
        private const val LEGACY_ACTIVITY_TYPE_PREFIX = "io.customer.liveactivities."
        private val DEFAULT_TS_TTL_MS = TimeUnit.DAYS.toMillis(7)
    }
}
