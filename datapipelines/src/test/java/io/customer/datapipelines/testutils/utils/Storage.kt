package io.customer.datapipelines.testutils.utils

import android.content.Context
import com.segment.analytics.kotlin.core.Analytics
import com.segment.analytics.kotlin.core.Configuration
import com.segment.analytics.kotlin.core.Storage
import com.segment.analytics.kotlin.core.StorageProvider
import com.segment.analytics.kotlin.core.parseFilePaths
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import sovran.kotlin.Store

/** Storage as the provider builds it at runtime for an Analytics instance with [writeKey]. */
fun StorageProvider.storageFor(writeKey: String, context: Context): Storage {
    val analytics = mockk<Analytics> {
        every { configuration } returns Configuration(writeKey)
        every { store } returns Store()
        every { fileIODispatcher } returns Dispatchers.Unconfined
    }
    return createStorage(analytics, context)
}

/** A flush whose uploads all succeed: returns the names of the events it sends, sorted, and removes their batches. */
fun Storage.flush(): List<String> = runBlocking {
    rollover()
    parseFilePaths(read(Storage.Constants.Events)).flatMap { path ->
        val batch = Json.parseToJsonElement(readAsStream(path)!!.bufferedReader().readText())
        removeFile(path)
        batch.jsonObject["batch"]!!.jsonArray.map { event -> event.jsonObject["event"]!!.jsonPrimitive.content }
    }.sorted()
}

fun trackEventJson(name: String) = """{"messageId":"$name","type":"track","event":"$name"}"""
