package io.customer.datapipelines.testutils.utils

import com.segment.analytics.kotlin.core.Analytics
import com.segment.analytics.kotlin.core.Configuration
import com.segment.analytics.kotlin.core.Connection
import com.segment.analytics.kotlin.core.ErrorHandler
import com.segment.analytics.kotlin.core.HTTPClient
import com.segment.analytics.kotlin.core.System
import io.customer.datapipelines.config.DataPipelinesModuleConfig
import io.customer.datapipelines.extensions.updateAnalyticsConfig
import io.customer.datapipelines.plugins.replaceStartupQueue
import io.customer.datapipelines.testutils.stubs.TestCoroutineConfiguration
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import java.io.ByteArrayInputStream
import java.io.File
import java.net.HttpURLConnection
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import sovran.kotlin.Store

val settingsDefault = """
    {
      "integrations": {
        "Customer.io Data Pipelines": {
          "apiKey": "N7mB9sK3pC5qL1xZ2fH8vT6wJkG4dY0r"
        }
      },
      "plan": {},
      "edgeFunction": {}
    }
""".trimIndent()

fun mockHTTPClient(settings: String = settingsDefault) {
    mockkConstructor(HTTPClient::class)
    val httpConnection: HttpURLConnection = mockk()

    // A new response for each request, as a stream that was read once is empty for the next analytics instance
    fun connection() = object : Connection(httpConnection, ByteArrayInputStream(settings.toByteArray()), null) {}
    every { anyConstructed<HTTPClient>().settings("cdp.customer.io/v1") } answers { connection() }
    every { anyConstructed<HTTPClient>().settings("cdp-eu.customer.io/v1") } answers { connection() }
}

/**
 * A store that works on the test's threads. Its private fields are set directly: mocked ones would share a class loader
 * with the Robolectric tests' mocks, where MockK can pick the same class name twice.
 */
fun createTestStore(scope: TestScope, dispatcher: TestDispatcher): Store = Store().also { store ->
    listOf("sovranScope" to scope, "syncQueue" to dispatcher, "updateQueue" to dispatcher).forEach { (name, value) ->
        Store::class.java.getDeclaredField(name).apply { isAccessible = true }.set(store, value)
    }
}

fun createAnalyticsConfig(
    moduleConfig: DataPipelinesModuleConfig,
    errorHandler: ErrorHandler? = null,
    application: Any? = null
): Configuration {
    val configuration = Configuration(writeKey = moduleConfig.cdpApiKey, application = application)
    return configuration.let { config ->
        updateAnalyticsConfig(moduleConfig = moduleConfig).invoke(config)
        config
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
fun createTestAnalyticsInstance(
    moduleConfig: DataPipelinesModuleConfig,
    application: Any = "Test",
    testDispatcher: TestDispatcher = UnconfinedTestDispatcher(),
    testCoroutineConfiguration: TestCoroutineConfiguration = TestCoroutineConfiguration(testDispatcher)
): Analytics {
    val configuration = createAnalyticsConfig(moduleConfig = moduleConfig, application = application)
    return object : Analytics(configuration, testCoroutineConfiguration) {}.apply {
        replaceStartupQueue()
    }
}

fun Analytics.clearPersistentStorage() {
    val writeKey = configuration.writeKey
    File("/tmp/analytics-kotlin/$writeKey").deleteRecursively()
}

/** Sets the store's "running" state, as Segment does around its settings requests. */
fun Analytics.setRunning(running: Boolean) {
    analyticsScope.launch(analyticsDispatcher) {
        store.dispatch(System.ToggleRunningAction(running), System::class)
    }
}
