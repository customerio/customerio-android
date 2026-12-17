package io.customer.scenariotests

import android.app.Application
import java.io.File

/**
 * What the app's SharedPreferences hold after a run, one entry per file, with the values that
 * differ on every run by design replaced: the run's write key, random ids, timestamps. Two builds
 * that persist the same state give the same snapshot, so a refactor that changes what is stored
 * (or stops storing something) shows up even when no hand-off changes.
 */
internal object StorageSnapshot {
    private val UUID = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")
    private val ISO_TIME = Regex("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(\\.\\d+)?(Z|[+-]\\d{2}:?\\d{2})?")
    private val LONG_NUMBER = Regex("\\b\\d{10,}\\b")

    fun of(application: Application, writeKey: String): Map<String, String> {
        val prefs = File(application.dataDir, "shared_prefs").listFiles { file -> file.extension == "xml" }.orEmpty()
        return prefs.associate { file ->
            normalize(file.name, writeKey) to file.readLines()
                .map { normalize(it.trim(), writeKey) }
                .filter { it.isNotEmpty() }
                .sorted()
                .joinToString("\n")
        }.toSortedMap()
    }

    private fun normalize(text: String, writeKey: String): String = text
        .replace(writeKey, "<writeKey>")
        .replace(UUID, "<uuid>")
        .replace(ISO_TIME, "<time>")
        .replace(LONG_NUMBER, "<n>")
}
