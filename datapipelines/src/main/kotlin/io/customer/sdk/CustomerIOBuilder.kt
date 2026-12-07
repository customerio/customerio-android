package io.customer.sdk

import android.app.Application
import com.segment.analytics.kotlin.core.platform.policies.FlushPolicy
import io.customer.datapipelines.config.ScreenView
import io.customer.sdk.core.module.CustomerIOModule
import io.customer.sdk.core.module.CustomerIOModuleConfig
import io.customer.sdk.core.util.CioLogLevel
import io.customer.sdk.data.model.Region

/**
 * Creates a new instance of builder for CustomerIO SDK.
 * The class uses builder pattern to simplify the setup and configuration of CustomerIO SDK,
 * including its core components and additional modules.
 * It automatically includes implementations of [DataPipelineInstance] to ensure all events are routed to it.
 *
 * @deprecated Use [CustomerIOConfigBuilder] and [CustomerIO.initialize] instead.
 *
 * Migration example:
 * Old way:
 * ```
 * with(CustomerIOBuilder(appContext: Application context, cdpApiKey = "XXX")) {
 *   setLogLevel(...)
 *   addCustomerIOModule(...)
 *   build()
 * }
 * ```
 *
 * New way:
 * ```
 * val config = CustomerIOConfigBuilder(appContext, "your-api-key")
 *   .logLevel(...)
 *   .addCustomerIOModule(...)
 *   .build()
 *
 * CustomerIO.initialize(config)
 * ```
 */
@Deprecated(
    message = "Use CustomerIOConfigBuilder and CustomerIO.initialize() instead",
    replaceWith = ReplaceWith(
        "CustomerIOConfigBuilder(applicationContext, cdpApiKey).build().let { CustomerIO.initialize(it) }",
        "io.customer.sdk.CustomerIOConfigBuilder",
        "io.customer.sdk.CustomerIO"
    )
)
class CustomerIOBuilder(
    applicationContext: Application,
    cdpApiKey: String
) {
    // Holds every setting, applies the defaults and sets up the Android component, so both builders
    // produce the same config.
    private val configBuilder = CustomerIOConfigBuilder(applicationContext, cdpApiKey)

    /**
     * Specifies the log level for the SDK.
     * Default value is [CioLogLevel.ERROR].
     */
    fun logLevel(level: CioLogLevel): CustomerIOBuilder = apply {
        configBuilder.logLevel(level)
    }

    /**
     * Specifies the workspace region to ensure CDP requests are routed to the correct regional endpoint.
     * Default values for apiHost and cdnHost are determined by the region.
     * However, if apiHost or cdnHost are manually specified, those values override region-based defaults.
     */
    fun region(region: Region): CustomerIOBuilder = apply {
        configBuilder.region(region)
    }

    fun apiHost(apiHost: String): CustomerIOBuilder = apply {
        configBuilder.apiHost(apiHost)
    }

    fun cdnHost(cdnHost: String): CustomerIOBuilder = apply {
        configBuilder.cdnHost(cdnHost)
    }

    /**
     * Specifies the number of events that should be queued before they are flushed to the server.
     * Default value is 20.
     */
    fun flushAt(flushAt: Int): CustomerIOBuilder = apply {
        configBuilder.flushAt(flushAt)
    }

    /**
     * Specifies the interval in seconds at which events should be flushed to the server.
     * Default value is 30 seconds.
     */
    fun flushInterval(flushInterval: Int): CustomerIOBuilder = apply {
        configBuilder.flushInterval(flushInterval)
    }

    /**
     * Specifies the list of flush policies that should be applied to the event queue.
     * Default value is an empty list.
     */
    fun flushPolicies(flushPolicies: List<FlushPolicy>): CustomerIOBuilder = apply {
        configBuilder.flushPolicies(flushPolicies)
    }

    /**
     * Automatically add Customer.io destination plugin, defaults to `true`
     */
    fun autoAddCustomerIODestination(autoAdd: Boolean): CustomerIOBuilder = apply {
        configBuilder.autoAddCustomerIODestination(autoAdd)
    }

    /**
     * Automatically send track for Lifecycle events (eg: Application Opened, Application Backgrounded, etc.), defaults to `true`
     */
    fun trackApplicationLifecycleEvents(track: Boolean): CustomerIOBuilder = apply {
        configBuilder.trackApplicationLifecycleEvents(track)
    }

    /**
     * Enable this property if you want SDK to automatic track device attributes such as
     * operating system, device locale, device model, app version etc.
     */
    fun autoTrackDeviceAttributes(track: Boolean): CustomerIOBuilder = apply {
        configBuilder.autoTrackDeviceAttributes(track)
    }

    /**
     * Enable this property if you want SDK to automatic track screen views for Activities.
     * Note: This feature is not useful for UI toolkit like Jetpack Compose as it consist of only one Activity and multiple Composable.
     */
    fun autoTrackActivityScreens(track: Boolean): CustomerIOBuilder = apply {
        configBuilder.autoTrackActivityScreens(track)
    }

    /**
     * Set the migration site id to migrate the events from the tracking SDK version.
     */
    fun migrationSiteId(migrationSiteId: String?): CustomerIOBuilder = apply {
        configBuilder.migrationSiteId(migrationSiteId)
    }

    /**
     * Set the screen view configuration for the SDK.
     *
     * @see ScreenView for more details.
     */
    fun screenViewUse(screenView: ScreenView): CustomerIOBuilder = apply {
        configBuilder.screenViewUse(screenView)
    }

    fun <Config : CustomerIOModuleConfig> addCustomerIOModule(module: CustomerIOModule<Config>): CustomerIOBuilder = apply {
        configBuilder.addCustomerIOModule(module)
    }

    fun build(): CustomerIO {
        CustomerIO.initialize(configBuilder.build())
        return CustomerIO.instance()
    }
}
