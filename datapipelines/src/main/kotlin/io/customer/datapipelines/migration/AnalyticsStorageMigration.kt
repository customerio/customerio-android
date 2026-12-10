package io.customer.datapipelines.migration

import android.content.Context
import android.content.SharedPreferences
import com.segment.analytics.kotlin.core.Storage
import io.customer.datapipelines.plugins.CUSTOMER_IO_DATA_PIPELINES
import io.customer.datapipelines.storage.CustomerIOStorageProvider
import io.customer.sdk.core.util.CioApiKey
import io.customer.sdk.core.util.Logger
import java.io.File
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

/**
 * Segment keeps analytics storage per write key: identity in the `analytics-android-<key>` prefs and
 * queued events in `<key>-<index>` files, which this SDK keeps in its own folder
 * ([CustomerIOStorageProvider]). Earlier versions kept them in Segment's `segment-disk-queue` folder,
 * shared with Segment's own SDK when an app runs it too, so [moveBatchesToOwnFolder] moves them over.
 * When an app switches to a public (`pk_`) key, this also keeps the user's identity and their unsent events.
 *
 * Finished batches need nothing on a key switch: analytics uploads every finished file in the folder,
 * and each one carries the key it was written with. Analytics only ever continues the current key's
 * open batch, so [moveBatchesToOwnFolder] finds the unfinished batches it won't continue and
 * [moveUnfinishedEvents] adds their events to it.
 */
internal class AnalyticsStorageMigration(
    private val context: Context,
    private val logger: Logger
) {
    /**
     * Returns the key the SDK ran with before [newKey]. Uses [savedKey] when there is one. SDK versions
     * before 4.5.3 didn't save their key, so on a switch to a public key this looks through the keys
     * with analytics storage instead. Keys whose saved analytics settings name the Customer.io
     * destination are this SDK's, and the most recently used one is taken. Segment's own SDK, which
     * an app can run too, never names ours there, so its storage is never taken. If
     * none name ours, a single other key is taken, and several are left alone.
     */
    fun previousKey(savedKey: String?, newKey: String): String? {
        if (!savedKey.isNullOrEmpty() || !CioApiKey.isPublicKey(newKey)) return savedKey

        return runCatching {
            val prefsFiles = File(context.applicationInfo.dataDir, PREFS_DIRECTORY).listFiles()
                ?.filter { file -> file.name.startsWith(PREFS_PREFIX) && file.name.endsWith(PREFS_SUFFIX) }
                .orEmpty()
            val keysByLastUse = prefsFiles
                .sortedByDescending { file -> file.lastModified() }
                .map { file -> file.name.removePrefix(PREFS_PREFIX).removeSuffix(PREFS_SUFFIX) }
                .filter { key -> key.isNotEmpty() && key != newKey }
            val keysBySettings = keysByLastUse.groupBy { key -> savedSettingsOwner(key) }
            val ownKeys = keysBySettings[SettingsOwner.CUSTOMER_IO].orEmpty()
            val unknownKeys = keysBySettings[SettingsOwner.UNKNOWN].orEmpty()
            when {
                ownKeys.isNotEmpty() -> ownKeys.first()
                unknownKeys.size == 1 -> unknownKeys.first()
                else -> {
                    if (keysByLastUse.isNotEmpty()) {
                        logger.info("Found ${keysByLastUse.size} earlier analytics storages and none known to be this SDK's, so none were moved to the new public key")
                    }
                    null
                }
            }
        }.onFailure { ex ->
            logger.error("Failed to find previous analytics key: ${ex.message}")
        }.getOrNull()
    }

    // Analytics saves the settings it has for each key, and this SDK always lists its destination there
    private fun savedSettingsOwner(key: String): SettingsOwner {
        val settings = prefs(key).getString(Storage.Constants.Settings.rawVal, null) ?: return SettingsOwner.UNKNOWN
        val integrations = runCatching { Json.parseToJsonElement(settings).jsonObject[INTEGRATIONS]?.jsonObject }
            .getOrNull() ?: return SettingsOwner.UNKNOWN
        return if (integrations.containsKey(CUSTOMER_IO_DATA_PIPELINES)) SettingsOwner.CUSTOMER_IO else SettingsOwner.OTHER
    }

    private enum class SettingsOwner { CUSTOMER_IO, OTHER, UNKNOWN }

    /**
     * Copies the previous key's identity, app version and build, and device id to the new key, keeping
     * them for the previous key too. Analytics compares the saved build to tell "Application Installed"
     * from "Application Updated", so without it every switching user would look newly installed.
     * Must run before the Analytics instance for the new key is created, as it reads these then.
     */
    fun copyIdentity(previousKey: String?, newKey: String) {
        if (!shouldMigrate(previousKey, newKey)) return

        runCatching {
            val newPrefs = prefs(newKey)
            val previousValues = prefs(previousKey).all
            val editor = newPrefs.edit()
            // Identity is all or nothing on purpose: if the new key has any of it, all of it is kept,
            // since one key's anonymousId with another key's userId would be a different user
            if (IDENTITY_KEYS.none { newPrefs.contains(it) }) {
                IDENTITY_KEYS.forEach { key -> editor.putValue(key, previousValues[key]) }
            }
            // App and device values stand alone, so each missing one is filled in
            APP_KEYS.filterNot { newPrefs.contains(it) }.forEach { key -> editor.putValue(key, previousValues[key]) }
            editor.commit()
        }.onFailure { ex ->
            logger.error("Failed to copy analytics identity to new public key: ${ex.message}")
        }
    }

    /**
     * Moves this SDK's finished batches from Segment's shared folder to this SDK's own, under the same
     * names, and returns the unfinished batches analytics won't continue, for [moveUnfinishedEvents].
     * This SDK's batches in the shared folder are those of [newKey], [previousKey] and keys whose saved
     * settings name the Customer.io destination. Other keys' batches, like those of Segment's own SDK,
     * stay. A finished batch whose name is already taken in this SDK's folder stays too, so nothing is
     * overwritten.
     *
     * Analytics only continues [newKey]'s batch at its saved index in this SDK's folder, so every other
     * unfinished batch of ours, in either folder, is left over. Going back to an SDK version that used
     * the shared folder leaves some: it shares the batch index, so it can open a batch with the same
     * name as ours or move the index past ours. [newKey]'s are always returned, earlier keys' only on a
     * switch to a public key.
     *
     * Must run before the Analytics instance is created, while none of these batches is open.
     */
    fun moveBatchesToOwnFolder(previousKey: String?, newKey: String): List<File> = runCatching {
        val sharedFolder = context.getDir(SHARED_EVENTS_DIRECTORY, Context.MODE_PRIVATE)
        val ownFolder = context.getDir(CustomerIOStorageProvider.EVENTS_DIRECTORY, Context.MODE_PRIVATE)
        val (unfinishedShared, finishedShared) = sharedFolder.listFiles().orEmpty()
            .groupBy(::batchKey)
            .filterKeys { key -> key == newKey || key == previousKey || savedSettingsOwner(key) == SettingsOwner.CUSTOMER_IO }
            .values.flatten()
            .partition { file -> file.name.endsWith(TMP_SUFFIX) }
        finishedShared.forEach { file ->
            val target = File(ownFolder, file.name)
            if (target.exists() || !file.renameTo(target)) {
                logger.error("Failed to move queued analytics batch ${file.name} to this SDK's folder")
            }
        }

        val openBatch = "$newKey-${prefs(newKey).getInt(CustomerIOStorageProvider.fileIndexKey(newKey), 0)}$TMP_SUFFIX"
        val unfinishedOwn = ownFolder.listFiles().orEmpty()
            .filter { file -> file.name.endsWith(TMP_SUFFIX) && file.name != openBatch }
        val switchingToPublicKey = shouldMigrate(previousKey, newKey)
        (unfinishedShared + unfinishedOwn).filter { file -> switchingToPublicKey || batchKey(file) == newKey }
    }.onFailure { ex ->
        logger.error("Failed to move queued analytics batches to this SDK's folder: ${ex.message}")
    }.getOrDefault(emptyList())

    /**
     * Adds the events from [batches] to the current key's queue as they are, keeping their messageId,
     * timestamp and userId, then deletes those batches. Runs on [dispatcher].
     */
    fun moveUnfinishedEvents(
        batches: List<File>,
        scope: CoroutineScope,
        dispatcher: CoroutineDispatcher,
        storage: Storage
    ) {
        if (batches.isEmpty()) return

        scope.launch(dispatcher) {
            runCatching {
                batches.forEach { file ->
                    // Unknown formats are kept rather than deleted without moving their events
                    val events = completeEvents(file) ?: return@forEach
                    events.forEach { event -> storage.write(Storage.Constants.Events, event) }
                    file.delete()
                }
            }.onFailure { ex ->
                logger.error("Failed to move queued analytics events to the current batch: ${ex.message}")
            }
        }
    }

    // Batches are named `<writeKey>-<index>`, with `.tmp` while open
    private fun batchKey(file: File): String = file.name.removeSuffix(TMP_SUFFIX).substringBeforeLast('-')

    // Only when switching to a public key, legacy key changes behave as before
    private fun shouldMigrate(previousKey: String?, newKey: String): Boolean =
        CioApiKey.isPublicKey(newKey) && !previousKey.isNullOrEmpty() && previousKey != newKey

    /**
     * An unfinished batch is `{"batch":[` then events split by commas, with no closing yet. Returns
     * each complete event as written, dropping a last event cut off part way, or null for any other format.
     */
    private fun completeEvents(file: File): List<String>? {
        val contents = file.readText()
        if (!contents.startsWith(BATCH_START)) return null

        val events = mutableListOf<String>()
        var depth = 0
        var inString = false
        var escaped = false
        var eventStart = -1
        for (index in BATCH_START.length until contents.length) {
            val char = contents[index]
            when {
                escaped -> escaped = false
                inString && char == '\\' -> escaped = true
                char == '"' -> inString = !inString
                inString -> Unit
                char == '{' -> {
                    if (depth == 0) eventStart = index
                    depth++
                }
                char == '}' -> {
                    depth--
                    if (depth == 0) events.add(contents.substring(eventStart, index + 1))
                }
            }
        }
        return events
    }

    // Kept as the same type, since the legacy build is saved as a number
    private fun SharedPreferences.Editor.putValue(key: String, value: Any?) {
        when (value) {
            is String -> putString(key, value)
            is Int -> putInt(key, value)
            is Long -> putLong(key, value)
        }
    }

    private fun prefs(key: String?): SharedPreferences =
        context.getSharedPreferences("$PREFS_PREFIX$key", Context.MODE_PRIVATE)

    internal companion object {
        // Names used by Segment's AndroidStorageProvider
        const val PREFS_PREFIX = "analytics-android-"
        private const val SHARED_EVENTS_DIRECTORY = "segment-disk-queue"
        private const val PREFS_DIRECTORY = "shared_prefs"
        private const val PREFS_SUFFIX = ".xml"
        private const val INTEGRATIONS = "integrations"
        private const val TMP_SUFFIX = ".tmp"
        private const val BATCH_START = "{\"batch\":["

        private val IDENTITY_KEYS = listOf(
            Storage.Constants.AnonymousId.rawVal,
            Storage.Constants.UserId.rawVal,
            Storage.Constants.Traits.rawVal
        )

        // Read by analytics to tell an install from an update, and to keep the same device id
        private val APP_KEYS = listOf(
            Storage.Constants.AppVersion.rawVal,
            Storage.Constants.AppBuild.rawVal,
            Storage.Constants.LegacyAppBuild.rawVal,
            Storage.Constants.DeviceId.rawVal
        )
    }
}
