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
import io.mockk.spyk
import java.io.ByteArrayInputStream
import java.io.File
import java.net.HttpURLConnection
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import sovran.kotlin.Action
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

fun spyStore(scope: TestScope, dispatcher: TestDispatcher): Store {
    val store = spyk(Store())
    every { store getProperty "sovranScope" } propertyType CoroutineScope::class returns scope
    every { store getProperty "syncQueue" } propertyType CoroutineContext::class returns dispatcher
    every { store getProperty "updateQueue" } propertyType CoroutineContext::class returns dispatcher
    return store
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

/** Pauses event processing, as Segment does while its settings request is pending, or resumes it. */
fun Analytics.setRunning(running: Boolean) {
    analyticsScope.launch(analyticsDispatcher) {
        store.dispatch(
            object : Action<System> {
                override fun reduce(state: System) = state.copy(running = running)
            },
            System::class
        )
    }
}
