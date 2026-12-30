package io.customer.sdk

import androidx.annotation.VisibleForTesting
import androidx.lifecycle.Lifecycle
import com.segment.analytics.kotlin.core.Analytics
import com.segment.analytics.kotlin.core.ErrorHandler
import com.segment.analytics.kotlin.core.emptyJsonObject
import com.segment.analytics.kotlin.core.platform.EnrichmentClosure
import com.segment.analytics.kotlin.core.platform.plugins.logger.LogKind
import com.segment.analytics.kotlin.core.platform.plugins.logger.LogMessage
import com.segment.analytics.kotlin.core.utilities.JsonAnySerializer
import com.segment.analytics.kotlin.core.utilities.putInContextUnderKey
import io.customer.base.internal.InternalCustomerIOApi
import io.customer.datapipelines.config.DataPipelinesModuleConfig
import io.customer.datapipelines.di.analyticsFactory
import io.customer.datapipelines.di.dataPipelinesLogger
import io.customer.datapipelines.extensions.asMap
import io.customer.datapipelines.extensions.createAnalytics
import io.customer.datapipelines.extensions.sanitizeForJson
import io.customer.datapipelines.extensions.type
import io.customer.datapipelines.extensions.updateAnalyticsConfig
import io.customer.datapipelines.extensions.withDeviceTokenType
import io.customer.datapipelines.handoff.DataPipelinesLogTail
import io.customer.datapipelines.handoff.SegmentGateway
import io.customer.datapipelines.handoff.gateway
import io.customer.datapipelines.migration.AnalyticsStorageMigration
import io.customer.datapipelines.migration.TrackingMigrationProcessor
import io.customer.datapipelines.plugins.ApplicationLifecyclePlugin
import io.customer.datapipelines.plugins.AutoTrackDeviceAttributesPlugin
import io.customer.datapipelines.plugins.AutomaticActivityScreenTrackingPlugin
import io.customer.datapipelines.plugins.AutomaticApplicationLifecycleTrackingPlugin
import io.customer.datapipelines.plugins.ContextPlugin
import io.customer.datapipelines.plugins.CustomerIODestination
import io.customer.datapipelines.plugins.IdentifyContextPlugin
import io.customer.datapipelines.plugins.ScreenFilterPlugin
import io.customer.sdk.communication.Event
import io.customer.sdk.communication.subscribe
import io.customer.sdk.core.di.AndroidSDKComponent
import io.customer.sdk.core.di.SDKComponent
import io.customer.sdk.core.module.CustomerIOModule
import io.customer.sdk.core.pipeline.DataPipeline
import io.customer.sdk.core.pipeline.identifyHookRegistry
import io.customer.sdk.core.util.CioApiKey
import io.customer.sdk.core.util.CioLogLevel
import io.customer.sdk.core.util.Iso8601TimestampFormatter
import io.customer.sdk.core.util.Logger
import io.customer.sdk.data.model.CustomAttributes
import io.customer.sdk.data.model.DeviceTokenType
import io.customer.sdk.data.model.Region
import io.customer.sdk.data.model.Settings
import io.customer.sdk.events.Metric
import io.customer.sdk.events.TrackMetric
import io.customer.sdk.util.EventNames
import io.customer.tracking.migration.MigrationProcessor
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.filter
import kotlinx.serialization.SerializationStrategy
import kotlinx.serialization.serializer

/**
 * Welcome to the Customer.io Android SDK!
 * This class is where you begin to use the SDK.
 * You must have an instance of `CustomerIO` to use the features of the SDK.
 * Create your own instance using
 * ```
 * val config = CustomerIOConfigBuilder(appContext, "your-api-key")
 *   .logLevel(CioLogLevel.DEBUG)
 *   .addCustomerIOModule(...)
 *   .build()
 *
 * CustomerIO.initialize(config)
 * val customerIO = CustomerIO.instance()
 * ```
 * It is recommended to initialize the client in the `Application::onCreate()` method.
 * After the instance is created you can access it via singleton instance: `CustomerIO.instance()` anywhere,
 */
class CustomerIO private constructor(
    androidSDKComponent: AndroidSDKComponent,
    override val moduleConfig: DataPipelinesModuleConfig,
    overrideAnalytics: Analytics? = null
) : CustomerIOModule<DataPipelinesModuleConfig>, DataPipelineInstance(), DataPipeline {
    override val moduleName: String = MODULE_NAME

    private val logger: Logger = SDKComponent.logger
    private val dataPipelinesLogger: DataPipelinesLogger = SDKComponent.dataPipelinesLogger
    private val globalPreferenceStore = androidSDKComponent.globalPreferenceStore
    private val secureUserStore = androidSDKComponent.secureUserStore
    private val deviceStore = androidSDKComponent.deviceStore
    private val application = androidSDKComponent.application
    private val eventBus = SDKComponent.eventBus
    internal var migrationProcessor: MigrationProcessor? = null

    // Display logs under the CIO tag for easier filtering in logcat
    private val errorLogger = object : ErrorHandler {
        // Use new logger reference to avoid memory leaks
        private val logger: Logger = SDKComponent.logger

        override fun invoke(error: Throwable) {
            logger.error(error.message ?: error.stackTraceToString())
        }
    }

    // Logger implementation for Segment logger to display logs under CIO tag for easier filtering in logcat
    private val segmentLogger = object : com.segment.analytics.kotlin.core.platform.plugins.logger.Logger {
        // Use new logger reference to avoid memory leaks
        private val logger: Logger = SDKComponent.logger

        override fun parseLog(log: LogMessage) {
            val message = log.message
            when (log.kind) {
                LogKind.ERROR -> logger.error(message)
                LogKind.WARNING -> logger.info(message)
                LogKind.DEBUG -> logger.debug(message)
            }
        }
    }

    internal val analytics: Analytics = overrideAnalytics ?: run {
        // Keep identity and unsent events when the app switches to a public key, and move queued
        // batches out of the folder Segment's own SDK shares with ours.
        // Settings still hold the key from the last launch as they're saved in initialize().
        val newKey = moduleConfig.cdpApiKey
        val storageMigration = AnalyticsStorageMigration(androidSDKComponent.applicationContext, logger)
        val previousKey = storageMigration.previousKey(
            savedKey = globalPreferenceStore.getSettings()?.writeKey,
            newKey = newKey
        )
        storageMigration.copyIdentity(previousKey = previousKey, newKey = newKey)
        // Listed before analytics starts, as it can finish its open batch and open the next one
        val leftoverBatches = storageMigration.moveBatchesToOwnFolder(previousKey = previousKey, newKey = newKey)
        createAnalytics(
            writeKey = newKey,
            context = androidSDKComponent.applicationContext,
            configs = updateAnalyticsConfig(
                moduleConfig = moduleConfig,
                errorHandler = errorLogger
            )
        ).also { analytics ->
            storageMigration.moveUnfinishedEvents(
                batches = leftoverBatches,
                scope = analytics.analyticsScope,
                dispatcher = analytics.fileIODispatcher,
                storage = analytics.storage
            )
        }
    }

    // Numbers this instance in the hand-off log; the gateway below logs under it
    internal val logInstance: Int = DataPipelinesLogTail.newInstance()

    // Every call into Segment goes through here, so each one is logged as a hand-off
    private val segment: SegmentGateway = analytics.gateway()

    // Seeded from storage so a cold start can delete the stored device (token change, profile
    // switch, clearIdentify) before the token is registered again.
    private val contextPlugin: ContextPlugin = ContextPlugin(deviceStore).apply {
        deviceToken = globalPreferenceStore.getDeviceToken()
    }

    // Tracks the last userId successfully identified in this SDK session. Used to dedup
    // back-to-back identify(userId) calls with no traits, which are no-ops server-side, and read
    // before analytics.userId(), which Segment updates asynchronously and so can still hold the
    // previous user right after identify(). Reset on clearIdentify. Volatile because
    // [identifiedUserId] is read from other threads (e.g. an in-app tap on the WebView thread).
    @Volatile
    private var lastIdentifiedUserIdThisSession: String? = null

    // Caller-thread mirror of whether a user is currently identified, backing the synchronous
    // [isUserIdentified]. analytics.userId() is updated asynchronously and lags a synchronous
    // identify(), so a consumer that gates on it right after login (e.g. a live-notification
    // start() on the next line) would otherwise read stale state and drop the event. Set on the
    // caller's thread during identify()/clearIdentify() so it is accurate the instant they return.
    // null = no identify/reset has happened this process yet, so fall back to the (possibly
    // restored-from-persistence) analytics userId; true = identified; false = anonymous.
    @Volatile
    private var syncUserIdentified: Boolean? = null

    // OS push_enabled in the last device update from this process, cleared by a device delete. Resume only
    // sends when the permission differs from it, so it keeps a custom value and never re-creates a device.
    @Volatile
    private var lastSentPushEnabled: Boolean? = null

    // The last device update from this process, so registering the token it sent again sends nothing. In memory only, as
    // each process's first registration refreshes the device. Cleared by a device delete and when the profile changes.
    @Volatile
    private var lastSentDeviceUpdate: SentDeviceUpdate? = null

    init {
        // Set analytics logger and debug logs based on SDK logger configuration
        Analytics.debugLogsEnabled = logger.logLevel == CioLogLevel.DEBUG
        Analytics.setLogger(segmentLogger)

        // Add required plugins to analytics instance
        analytics.add(contextPlugin)

        if (moduleConfig.autoAddCustomerIODestination) {
            analytics.add(CustomerIODestination())
        }

        // Add auto track device attributes plugin only if enabled in config
        if (moduleConfig.autoTrackDeviceAttributes) {
            analytics.add(AutoTrackDeviceAttributesPlugin())
        }

        // Add plugin to filter events based on SDK configuration
        analytics.add(ScreenFilterPlugin(moduleConfig.screenViewUse))
        analytics.add(IdentifyContextPlugin(SDKComponent.identifyHookRegistry, logger))
        // Without lifecycle events there is no Application Backgrounded to flush on, so the process lifecycle's stop is used
        analytics.add(ApplicationLifecyclePlugin(flushOnProcessStop = !moduleConfig.trackApplicationLifecycleEvents))

        // Register this instance as DataPipeline so modules can send track events directly
        SDKComponent.registerDependency<DataPipeline> { this }

        // subscribe to journey events emitted from push/in-app module to send them via data pipelines
        subscribeToJourneyEvents()
        // republish profile/anonymous events for late-added modules
        publishUserChanged()

        if (moduleConfig.autoTrackDeviceAttributes) {
            refreshPushEnabledOnActivityResume()
        }
    }

    /** Stores the userId before publishing so subscribers that read [secureUserStore] don't race the event. */
    private fun publishUserChanged(userId: String? = segment.userId()) {
        val anonymousId = segment.anonymousId()
        secureUserStore.saveUserId(userId)
        eventBus.publish(Event.UserChangedEvent(userId = userId, anonymousId = anonymousId))
    }

    private fun subscribeToJourneyEvents() {
        eventBus.subscribe<Event.TrackPushMetricEvent> {
            DataPipelinesLogTail.input("bus.push_metric", { listOf("metric" to it.event.name, "delivery" to it.deliveryId) }, logInstance) {
                trackMetric(TrackMetric.Push(metric = it.event, deliveryId = it.deliveryId, deviceToken = it.deviceToken))
            }
        }
        eventBus.subscribe<Event.TrackPushCarouselCardOpenedEvent> {
            DataPipelinesLogTail.input("bus.push_carousel_card_opened", { listOf("delivery" to it.deliveryId, "card" to it.cardId) }, logInstance) {
                val opened = TrackMetric.Push(metric = Metric.Opened, deliveryId = it.deliveryId, deviceToken = it.deviceToken)
                track(name = EventNames.METRIC_DELIVERY, properties = opened.asMap() + ("actionName" to it.cardId))
            }
        }
        eventBus.subscribe<Event.TrackInAppMetricEvent> {
            DataPipelinesLogTail.input("bus.inapp_metric", { listOf("metric" to it.event.name, "delivery" to it.deliveryID) }, logInstance) {
                trackMetric(TrackMetric.InApp(metric = it.event, deliveryId = it.deliveryID, metadata = it.params))
            }
        }
        eventBus.subscribe<Event.RegisterDeviceTokenEvent> {
            DataPipelinesLogTail.input("bus.register_token", { listOf("token" to it.token) }, logInstance) {
                registerPushModuleToken(deviceToken = it.token, tokenType = it.tokenType)
            }
        }
        eventBus.subscribe<Event.PushTokenUnavailableEvent> {
            DataPipelinesLogTail.input("bus.push_token_unavailable", { listOf("reason" to it.reason, "detail" to it.detail) }, logInstance) {
                reportPushTokenUnavailable(reason = it.reason, detail = it.detail)
            }
        }
        eventBus.subscribe<Event.InAppTrackEvent> { tap ->
            DataPipelinesLogTail.input("bus.inapp_track", { listOf("event" to tap.name) }, logInstance) { trackInAppTap(tap) }
        }
        eventBus.subscribe<Event.InAppProfileAttributesEvent> { tap ->
            DataPipelinesLogTail.input("bus.inapp_profile_attributes", { listOf("attrs" to tap.attributes.size.toString()) }, logInstance) { setInAppTapAttributes(tap) }
        }
        eventBus.subscribe<Event.GeofenceTransitionEvent> { geofenceEvent ->
            // Snapshotted userId (if any) overrides current SDK identity for this one event so a
            // sign-out + sign-in between queue and flush cannot reattribute. Null snapshot → no
            // override → natural anonymousId path.
            val pinnedUserId = geofenceEvent.userId?.takeIf { it.isNotEmpty() }
            // Transition time, not flush time — a delayed flush still attributes the event to
            // when the transition fired.
            val transitionTimestamp = Iso8601TimestampFormatter.fromDate(geofenceEvent.timestamp)
            val enrichment: EnrichmentClosure = { event ->
                event?.apply {
                    pinnedUserId?.let { userId = it }
                    transitionTimestamp?.let { timestamp = it }
                }
            }
            DataPipelinesLogTail.input("bus.geofence_transition", instance = logInstance) {
                track(
                    name = EventNames.GEOFENCE_TRANSITION,
                    properties = geofenceEvent.properties.sanitizeForJson(),
                    serializationStrategy = JsonAnySerializer.serializersModule.serializer(),
                    enrichment = enrichment
                )
            }
        }
    }

    /** Tracks the event an in-app button asked for, for whoever tapped it. */
    private fun trackInAppTap(tap: Event.InAppTrackEvent) {
        val properties = tap.properties.sanitizeForJson()
        val serializer = JsonAnySerializer.serializersModule.serializer<Map<String, Any?>>()
        val userId = tap.userId
        if (userId == null) {
            // Stays anonymous even if a profile was identified since, so it is never sent as that profile's own event
            track(name = tap.name, properties = properties, serializationStrategy = serializer) { event ->
                event?.apply {
                    this.userId = ""
                    anonymousId = tap.anonymousId
                }
            }
            return
        }
        ifStillIdentified(userId, "in-app track event '${tap.name}'") {
            track(name = tap.name, properties = properties, serializationStrategy = serializer, enrichment = null)
        }
    }

    /** Sets the profile attributes an in-app button asked for, on the profile that tapped it. */
    private fun setInAppTapAttributes(tap: Event.InAppProfileAttributesEvent) =
        ifStillIdentified(tap.userId, "in-app profile attributes ${tap.attributes.keys}") {
            // Straight to Segment: the profile is already the identified one, so none of identify()'s
            // profile-switch work applies, and its log would print the values.
            segment.identify(
                userId = tap.userId,
                traits = tap.attributes.sanitizeForJson(),
                serializationStrategy = JsonAnySerializer.serializersModule.serializer()
            )
        }

    /**
     * Runs [write] if [userId], the profile that tapped, is still the identified one, and logs the dropped [what]
     * otherwise. Holds the lock identify() and clearIdentify() take, so neither can run in between and have the
     * write switch the SDK back to the tapping profile.
     */
    private fun ifStillIdentified(userId: String, what: String, write: () -> Unit) = synchronized(this) {
        if (identifiedUserId == userId) {
            write()
        } else {
            logger.info("Dropping $what: the profile that tapped it is no longer identified")
        }
    }

    // Resume over foreground: the notification permission prompt pauses the activity without stopping it.
    private fun refreshPushEnabledOnActivityResume() {
        SDKComponent.activityLifecycleCallbacks.subscribe { events ->
            events
                .filter { state -> state.event == Lifecycle.Event.ON_RESUME }
                // Keeps the shared lifecycle flow from waiting on this check and collapses quick resumes
                .conflate()
                .collect {
                    // A failed check must not end the subscription, so the next resume tries again
                    runCatching { refreshPushEnabledIfChanged() }.onFailure { error ->
                        logger.error("Failed to refresh push_enabled: $error", throwable = error)
                    }
                }
        }
    }

    private fun refreshPushEnabledIfChanged() {
        // Kept current only for an identified profile, not for anonymous or logged-out devices
        if (!isUserIdentified) return
        // Null until a device update is sent, which needs a token
        val lastSent = lastSentPushEnabled ?: return

        val isPushEnabled = deviceStore.isPushEnabled
        if (lastSent == isPushEnabled) return

        synchronized(this) {
            val current = lastSentPushEnabled
            if (current == null || current == isPushEnabled) return
            trackDeviceAttributes(token = registeredDeviceToken, tokenType = globalPreferenceStore.getDeviceTokenType())
        }
        logger.debug("push_enabled changed to $isPushEnabled, sent device update")
    }

    // Same lock as registration, since it reads and re-sends the stored token.
    private fun reportPushTokenUnavailable(reason: String, detail: String) {
        synchronized(this) {
            if (reason == Event.PushTokenUnavailableEvent.REASON_SERVICE_UNAVAILABLE) {
                // A stored token keeps working through an outage, e.g. an offline launch that must refresh a stale FCM cache
                if (registeredDeviceToken != null) return
                // After a bad config, Firebase Installations refuses requests for 24 h in this process, which reads as unavailable
                if (globalPreferenceStore.getPushSetupStatus() == PUSH_SETUP_NO_TOKEN &&
                    globalPreferenceStore.getPushSetupReason() in CONFIG_FAILURE_REASONS
                ) {
                    return
                }
            }
            // Saved across launches, so each distinct failure is sent once
            if (globalPreferenceStore.getPushSetupStatus() == PUSH_SETUP_NO_TOKEN &&
                globalPreferenceStore.getPushSetupReason() == reason &&
                globalPreferenceStore.getPushSetupDetail() == detail
            ) {
                return
            }
            globalPreferenceStore.savePushSetupStatus(PUSH_SETUP_NO_TOKEN, reason = reason, detail = detail)

            val storedToken = registeredDeviceToken
            if (storedToken == null) {
                // No device to carry the attributes, so report it on the current profile instead
                track(
                    name = PUSH_SETUP_FAILED_EVENT,
                    properties = mapOf(
                        PUSH_SETUP_STATUS_ATTRIBUTE to PUSH_SETUP_NO_TOKEN,
                        PUSH_SETUP_REASON_ATTRIBUTE to reason,
                        PUSH_SETUP_DETAIL_ATTRIBUTE to detail,
                        PLATFORM_PROPERTY to PLATFORM_ANDROID
                    )
                )
            } else if (isUserIdentified) {
                trackDeviceAttributes(token = storedToken, tokenType = globalPreferenceStore.getDeviceTokenType())
            }
            // Anonymous with a token: the next identify's device update carries it, so a device deleted on logout isn't re-created
        }
    }

    // With no token there's no device to carry a failure, so clear it and let the next report (the next
    // launch's token fetch) send the event to the new profile. With a token, its device update carries it.
    private fun resetPushSetupForNewProfile() = synchronized(this) {
        if (registeredDeviceToken == null) globalPreferenceStore.removePushSetupStatus()
    }

    private fun migrateTrackingEvents() {
        val migrationSiteId = moduleConfig.migrationSiteId
        // If migration site id is not provided, skip migration as it is only
        // required when upgrading from previous version with tracking implementation
        if (migrationSiteId.isNullOrBlank()) return

        logger.info("Migration site id found, migrating data from previous version.")
        // Initialize migration processor to perform migration
        migrationProcessor = TrackingMigrationProcessor(
            analytics = analytics,
            migrationSiteId = migrationSiteId
        )
    }

    override fun initialize() {
        logger.debug("CustomerIO SDK initialized with DataPipelines module.")
        // Migrate unsent events from previous version
        migrateTrackingEvents()

        // save settings to storage
        analytics.configuration.let { config ->
            val settings = Settings(writeKey = config.writeKey, apiHost = config.apiHost)
            globalPreferenceStore.saveSettings(settings)
        }

        // add plugins to analytics instance
        // this is done after the initialization to ensure the SDK has been initialized, since these plugins
        // utilize SDK on setup rather than events
        if (moduleConfig.autoTrackActivityScreens) {
            analytics.add(AutomaticActivityScreenTrackingPlugin())
        }

        if (moduleConfig.trackApplicationLifecycleEvents) {
            analytics.add(AutomaticApplicationLifecycleTrackingPlugin(application))
        }
    }

    @Deprecated("Use setProfileAttributes() function instead")
    @set:JvmName("setProfileAttributesDeprecated")
    override var profileAttributes: CustomAttributes
        get() = segment.traits() ?: emptyMap()
        set(value) {
            setProfileAttributes(value)
        }

    override fun setProfileAttributes(attributes: CustomAttributes) = DataPipelinesLogTail.input("api.profile_attributes", { listOf("attrs" to attributes.size.toString()) }) {
        val identifier = lastIdentifiedUserIdThisSession ?: this.userId
        if (identifier != null) {
            identify(userId = identifier, traits = attributes)
        } else {
            logger.debug("No user profile found, updating sanitized traits for anonymous user ${segment.anonymousId()}")
            segment.identify(traits = attributes.sanitizeForJson(), serializationStrategy = JsonAnySerializer.serializersModule.serializer())
        }
    }

    /**
     * Common method to identify a user profile with traits.
     * The method is responsible for identifying the user profile with the given traits
     * and running any necessary hooks.
     * All other identify methods should call this method to ensure consistency.
     */
    override fun <Traits> identifyImpl(
        userId: String,
        traits: Traits,
        serializationStrategy: SerializationStrategy<Traits>
    ) {
        if (userId.isBlank()) {
            logger.debug("Profile cannot be identified: Identifier is blank. Please retry with a valid, non-empty identifier.")
            return
        }

        // Dedup back-to-back identify calls for the same userId when no traits are supplied.
        // Because the public API exposes identify(userId, traits = emptyMap()) as a single method
        // with a defaulted parameter, identify("alice") and identify("alice", emptyMap()) are
        // indistinguishable at runtime — both compile to the same call with traits = emptyMap().
        // We treat any empty Map-shaped traits payload (including JsonObject) as the no-traits case;
        // server-side merge of empty traits is a no-op, so deduping is behaviorally safe.
        val traitsAreEmpty = traits is Map<*, *> && traits.isEmpty()
        if (traitsAreEmpty && userId == lastIdentifiedUserIdThisSession) {
            logger.debug("identify with userId $userId and no traits is a duplicate of the last identify in this session; skipping.")
            return
        }

        // this is the current userId that is identified in the SDK
        val currentlyIdentifiedProfile = (lastIdentifiedUserIdThisSession ?: this.userId).takeUnless { it.isNullOrBlank() }
        val isChangingIdentifiedProfile = currentlyIdentifiedProfile != null && currentlyIdentifiedProfile != userId
        val isFirstTimeIdentifying = currentlyIdentifiedProfile == null

        if (isChangingIdentifiedProfile) {
            logger.info("changing profile from id $currentlyIdentifiedProfile to $userId")
            if (registeredDeviceToken != null) {
                dataPipelinesLogger.logDeletingTokenDueToNewProfileIdentification()
                deleteDeviceToken(contextPlugin.deviceToken) { event ->
                    event?.apply {
                        currentlyIdentifiedProfile?.let { this.userId = it }
                    }
                }
            }
        }

        logger.info("identify profile with identifier $userId and traits $traits")

        segment.identify(
            userId = userId,
            traits = traits,
            serializationStrategy = serializationStrategy
        )
        // Reflect identity synchronously on the caller's thread so isUserIdentified is correct
        // immediately, before analytics.userId() catches up (see syncUserIdentified). Must be set
        // before publishUserChanged: the mirror takes precedence over the analytics fallback, so a
        // subscriber that gates on isUserIdentified would otherwise read a stale `false` left by an
        // earlier clearIdentify() even though analytics.userId() is already correct.
        syncUserIdentified = true
        // Publish for other modules. Must come after analytics.identify() so analytics.userId()
        // returns the new userId for subscribers that gate on it (e.g. location resync).
        publishUserChanged(userId)
        if (isChangingIdentifiedProfile) resetPushSetupForNewProfile()

        if (isFirstTimeIdentifying || isChangingIdentifiedProfile) {
            logger.debug("first time identified or changing identified profile")
            // The device updates sent so far were for the previous profile
            lastSentDeviceUpdate = null
            val existingDeviceToken = registeredDeviceToken
            if (existingDeviceToken != null) {
                dataPipelinesLogger.automaticTokenRegistrationForNewProfile(existingDeviceToken, userId)
                // register device to newly identified profile
                trackDeviceAttributes(token = existingDeviceToken, tokenType = globalPreferenceStore.getDeviceTokenType())
            }
        }

        // Update the per-session marker after a successful identify (with or without traits)
        // so that a subsequent no-traits identify of the same userId can be deduped.
        lastIdentifiedUserIdThisSession = userId
    }

    /**
     * Common method to track an event with traits.
     * All other track methods should call this method to ensure consistency.
     */
    override fun <T> trackImpl(name: String, properties: T, serializationStrategy: SerializationStrategy<T>) = track(name, properties, serializationStrategy, null)

    /**
     * Private method that support enrichment of generated track events.
     */
    private fun <T> track(name: String, properties: T, serializationStrategy: SerializationStrategy<T>, enrichment: EnrichmentClosure?) {
        // Keys only: property values can be personal data
        logger.debug("track an event with name $name and attributes ${(properties as? Map<*, *>)?.keys ?: "(not a map)"}")
        segment.track(name = name, properties = properties, serializationStrategy = serializationStrategy, enrichment = enrichment)
    }

    /**
     * Common method to track an screen with properties.
     * All other screen methods should call this method to ensure consistency.
     */
    override fun <T> screenImpl(title: String, properties: T, serializationStrategy: SerializationStrategy<T>) {
        logger.debug("track a screen with title $title, properties $properties")
        eventBus.publish(Event.ScreenViewedEvent(name = title))
        segment.screen(title = title, properties = properties, serializationStrategy = serializationStrategy)
    }

    override fun clearIdentifyImpl() {
        // Before the marker is cleared: analytics.userId() can still lag a recent identify().
        val existingUserId = lastIdentifiedUserIdThisSession ?: userId
        logger.info("resetting user profile with id $existingUserId")

        // Reset the dedup marker so a subsequent identify of the same userId is not deduped.
        lastIdentifiedUserIdThisSession = null
        // Reflect logout synchronously so isUserIdentified reads false immediately, before
        // analytics.reset() propagates (see syncUserIdentified).
        syncUserIdentified = false

        logger.debug("deleting device token to remove device from user profile")

        // Analytics stamps identity when the event is processed, which can be after the reset below,
        // so pin the identity the device was registered under.
        val existingAnonymousId = anonymousId
        deleteDeviceToken(contextPlugin.deviceToken) { event ->
            event?.apply {
                existingUserId?.let { userId = it }
                anonymousId = existingAnonymousId
            }
        }

        logger.debug("resetting user profile")
        // Clear the stored userId synchronously BEFORE publishing ResetEvent. Subscribers run
        // asynchronously, so a live `secureUserStore` read inside one (e.g. geofence deciding whether
        // to wipe) must observe the signed-out state here, not a stale value or a fast re-identify.
        secureUserStore.clearAll()
        // publish event to EventBus for other modules to consume
        eventBus.publish(Event.ResetEvent)
        segment.reset()
        resetPushSetupForNewProfile()

        val newAnonymousId = segment.anonymousId()
        eventBus.publish(Event.UserChangedEvent(userId = null, anonymousId = newAnonymousId))
    }

    override val registeredDeviceToken: String?
        get() = globalPreferenceStore.getDeviceToken()

    override val anonymousId: String
        get() = segment.anonymousId()

    override val userId: String?
        get() = segment.userId()

    @InternalCustomerIOApi
    override val cdpApiKey: String
        get() = moduleConfig.cdpApiKey

    @InternalCustomerIOApi
    override val region: Region
        get() = moduleConfig.region

    override val isUserIdentified: Boolean
        // Prefer the caller-thread mirror so this is correct synchronously right after
        // identify()/clearIdentify(); fall back to analytics for a session restored from
        // persistence, where neither was called this process. See [syncUserIdentified].
        get() = syncUserIdentified ?: !segment.userId().isNullOrEmpty()

    @InternalCustomerIOApi
    override val identifiedUserId: String?
        get() = if (isUserIdentified) (lastIdentifiedUserIdThisSession ?: segment.userId()).takeUnless { it.isNullOrEmpty() } else null

    @Deprecated("Use setDeviceAttributes() function instead")
    @set:JvmName("setDeviceAttributesDeprecated")
    override var deviceAttributes: CustomAttributes
        get() = emptyMap()
        set(value) {
            setDeviceAttributes(value)
        }

    // Same lock as registration, held through tracking: a token registered in between would
    // otherwise be deleted as a refresh and replaced by the stale one read here.
    override fun setDeviceAttributes(attributes: CustomAttributes) = DataPipelinesLogTail.input("api.device_attributes", { listOf("attrs" to attributes.size.toString()) }) {
        synchronized(this) {
            trackDeviceAttributes(
                token = registeredDeviceToken,
                tokenType = globalPreferenceStore.getDeviceTokenType(),
                customAddedAttributes = attributes
            )
        }
    }

    override fun registerDeviceTokenImpl(deviceToken: String) = saveAndTrackDeviceToken(deviceToken, tokenType = null)

    /** [tokenType] is null when the kind of token is unknown, e.g. one the app registered itself. */
    internal fun registerDeviceToken(deviceToken: String, tokenType: DeviceTokenType?) = synchronized(this) {
        saveAndTrackDeviceToken(deviceToken, tokenType)
    }

    // Only tokens the push module fetched set the check; app-registered and migrated tokens don't
    private fun registerPushModuleToken(deviceToken: String, tokenType: DeviceTokenType?) = synchronized(this) {
        if (deviceToken.isNotBlank()) globalPreferenceStore.savePushSetupStatus(PUSH_SETUP_OK, reason = null, detail = null)
        registerDeviceToken(deviceToken, tokenType)
    }

    private fun saveAndTrackDeviceToken(deviceToken: String, tokenType: DeviceTokenType?) {
        if (deviceToken.isBlank()) {
            dataPipelinesLogger.logStoringBlankPushToken()
            return
        }
        // An untyped registration of the stored token keeps its stored type, as on iOS: the app forwarding its token
        // before the push module's startup fetch returns must neither drop the type nor differ from that fetch.
        val resolvedType = tokenType ?: globalPreferenceStore.getDeviceTokenType().takeIf { registeredDeviceToken == deviceToken }
        val defaultAttributes = defaultDeviceAttributes()
        if (isDeviceUpdateAlreadySent(deviceToken, resolvedType, defaultAttributes)) {
            logger.debug("device token $deviceToken was already sent for this profile with the same attributes, skipping")
            return
        }

        dataPipelinesLogger.logStoringDevicePushToken(deviceToken, this.userId)
        globalPreferenceStore.saveDeviceToken(deviceToken, resolvedType)

        dataPipelinesLogger.logRegisteringPushToken(deviceToken, this.userId)
        trackDeviceAttributes(token = deviceToken, tokenType = resolvedType, defaultAttributes = defaultAttributes)
    }

    private fun defaultDeviceAttributes(): Map<String, Any?> =
        if (moduleConfig.autoTrackDeviceAttributes) deviceStore.buildDeviceAttributes() else emptyMap()

    private fun trackDeviceAttributes(
        token: String?,
        tokenType: DeviceTokenType?,
        customAddedAttributes: CustomAttributes = emptyMap(),
        // Built by the caller when it already has them, so the check and the update read the device once
        defaultAttributes: Map<String, Any?>? = null
    ) {
        if (token.isNullOrBlank()) {
            dataPipelinesLogger.logTrackingDevicesAttributesWithoutValidToken()
            return
        }

        val existingDeviceToken = contextPlugin.deviceToken
        if (existingDeviceToken != null && existingDeviceToken != token) {
            dataPipelinesLogger.logPushTokenRefreshed()
            deleteDeviceToken(existingDeviceToken)
        }

        val defaults = defaultAttributes ?: defaultDeviceAttributes()
        (defaults[PUSH_ENABLED_ATTRIBUTE] as? Boolean)?.let { lastSentPushEnabled = it }
        val attributes = deviceUpdateAttributes(defaults, tokenType, customAddedAttributes)

        // Update plugin with updated device information
        contextPlugin.deviceToken = token
        lastSentDeviceUpdate = SentDeviceUpdate(token = token, tokenType = tokenType, attributes = attributes)

        logger.info("updating device attributes: $attributes")
        // Pin the token so it stays paired with this type: ContextPlugin only adds one when the event
        // is processed, by which time a newer token may have been registered.
        track(
            name = EventNames.DEVICE_UPDATE,
            properties = attributes.sanitizeForJson(),
            serializationStrategy = JsonAnySerializer.serializersModule.serializer(),
            enrichment = { event -> event?.putInContextUnderKey("device", "token", token) }
        )
    }

    private fun deviceUpdateAttributes(
        defaultAttributes: Map<String, Any?>,
        tokenType: DeviceTokenType?,
        customAddedAttributes: CustomAttributes
    ): Map<String, Any?> {
        // order matters! allow customer to override default values if they wish.
        val trackedAttributes = defaultAttributes + customAddedAttributes
        // Always applied, even with autoTrackDeviceAttributes off: the backend needs the type and setup check for every device.
        return (trackedAttributes + pushSetupAttributes()).withDeviceTokenType(tokenType = tokenType, logger = dataPipelinesLogger)
    }

    /**
     * Whether registering [deviceToken] would repeat the last device update this process sent for the current profile:
     * same token, same type (or none given, which keeps the known one), and every attribute it would send unchanged.
     */
    private fun isDeviceUpdateAlreadySent(
        deviceToken: String,
        tokenType: DeviceTokenType?,
        defaultAttributes: Map<String, Any?>
    ): Boolean {
        val sent = lastSentDeviceUpdate ?: return false
        if (sent.token != deviceToken || contextPlugin.deviceToken != deviceToken || registeredDeviceToken != deviceToken) return false
        if (tokenType != null && tokenType != sent.tokenType) return false

        val attributes = deviceUpdateAttributes(defaultAttributes, sent.tokenType, emptyMap())
        return attributes.all { (key, value) -> sent.attributes.containsKey(key) && sent.attributes[key] == value }
    }

    // Missing means unknown. Empty values clear ones left on the device by an earlier no_token.
    private fun pushSetupAttributes(): Map<String, Any?> {
        val status = globalPreferenceStore.getPushSetupStatus() ?: return emptyMap()
        return mapOf(
            PUSH_SETUP_STATUS_ATTRIBUTE to status,
            PUSH_SETUP_REASON_ATTRIBUTE to globalPreferenceStore.getPushSetupReason().orEmpty(),
            PUSH_SETUP_DETAIL_ATTRIBUTE to globalPreferenceStore.getPushSetupDetail().orEmpty()
        )
    }

    override fun deleteDeviceTokenImpl() = deleteDeviceToken(contextPlugin.deviceToken)

    private fun deleteDeviceToken(deviceToken: String?, enrichment: EnrichmentClosure? = null) {
        logger.info("deleting device token")
        // The next registration re-creates the device
        lastSentDeviceUpdate = null

        if (deviceToken.isNullOrBlank()) {
            logger.debug("No device token found to delete.")
            return
        }

        // Pin the token now: ContextPlugin only adds one when the event is processed, by which time
        // a newer token may have been registered.
        val enrichmentWithToken: EnrichmentClosure = { event ->
            enrichment?.invoke(event)
            event?.putInContextUnderKey("device", "token", deviceToken)
        }
        lastSentPushEnabled = null
        track(name = EventNames.DEVICE_DELETE, properties = emptyJsonObject, serializationStrategy = JsonAnySerializer.serializersModule.serializer(), enrichment = enrichmentWithToken)
    }

    override fun trackMetricImpl(event: TrackMetric) {
        logger.info("${event.type} metric received for ${event.metric} event")
        logger.debug("tracking ${event.type} metric event with properties $event")

        track(name = EventNames.METRIC_DELIVERY, properties = event.asMap())
    }

    companion object {

        /**
         * Module identifier for DataPipelines module.
         */
        internal const val MODULE_NAME = "DataPipelines"

        private const val PUSH_ENABLED_ATTRIBUTE = "push_enabled"

        // Push setup check 1: did the app get a push token and hand it to Customer.io.
        private const val PUSH_SETUP_STATUS_ATTRIBUTE = "cio_push_setup_status"
        private const val PUSH_SETUP_REASON_ATTRIBUTE = "cio_push_setup_reason"
        private const val PUSH_SETUP_DETAIL_ATTRIBUTE = "cio_push_setup_detail"
        private const val PUSH_SETUP_FAILED_EVENT = "Push Setup Failed"
        private const val PLATFORM_PROPERTY = "platform"
        private const val PLATFORM_ANDROID = "android"
        private const val PUSH_SETUP_OK = "ok"
        private const val PUSH_SETUP_NO_TOKEN = "no_token"
        private val CONFIG_FAILURE_REASONS = setOf(
            Event.PushTokenUnavailableEvent.REASON_FIREBASE_NOT_CONFIGURED,
            Event.PushTokenUnavailableEvent.REASON_FIREBASE_BAD_CONFIG
        )

        /**
         * Singleton instance of CustomerIO SDK that is created and set using the provided implementation.
         */
        @Volatile
        private var instance: CustomerIO? = null

        // Placeholder used instead of a rejected secret key, so the secret never leaves the app
        private const val DISABLED_CDP_API_KEY = "disabled"

        /**
         * Returns the instance of CustomerIO SDK.
         * If the instance is not initialized, it will throw an exception.
         * Please ensure that the SDK is initialized before calling this method.
         */
        @JvmStatic
        fun instance(): CustomerIO {
            return instance ?: throw IllegalStateException(
                "CustomerIO is not initialized. CustomerIO.initialize() must be called before obtaining SDK instance."
            )
        }

        /**
         * Initialize the CustomerIO SDK with the provided configuration.
         * This method should be called once during the application lifecycle, typically in Application.onCreate().
         * After initialization, use CustomerIO.instance() to get the initialized SDK instance.
         *
         * Example usage:
         * ```
         * val config = CustomerIOConfigBuilder(this, "your-api-key")
         *     .logLevel(CioLogLevel.DEBUG)
         *     .region(Region.EU)
         *     .build()
         *
         * CustomerIO.initialize(config)
         * val customerIO = CustomerIO.instance()
         * ```
         *
         * @param config The configuration for initializing the CustomerIO SDK
         */
        @JvmStatic
        fun initialize(config: CustomerIOConfig) {
            // Update the log level for the SDK. Before the first line is logged: a published SDK starts at
            // the default level, which would drop the `api.initialize` line below
            SDKComponent.logger.logLevel = config.logLevel
            // Whether the hand-off log is on, fixed once for this SDK at the level it is initialized with
            DataPipelinesLogTail.resolve(config.logLevel)
            // Logged as an input, so a replay can tell calls made before init from calls made after
            // Before the instance exists, so it carries none
            DataPipelinesLogTail.input("api.initialize", instance = null) { initializeSdk(config) }
        }

        private fun initializeSdk(config: CustomerIOConfig) {
            val androidSDKComponent = SDKComponent.android()

            val modules = SDKComponent.modules
            val logger = SDKComponent.dataPipelinesLogger

            // Secret keys must not ship in apps, so log and set up a disabled SDK instead of crashing the app
            if (CioApiKey.isSecretKey(config.cdpApiKey)) {
                logger.coreSdkSecretKeyRejected()
                // Never disable an SDK that is already set up
                if (instance == null) initializeDisabled(androidSDKComponent, config)
                return
            }
            releaseDisabledInstance()

            logger.coreSdkInitStart()

            // Initialize DataPipelinesModule with the provided configuration
            val dataPipelinesConfig = DataPipelinesModuleConfig(
                cdpApiKey = config.cdpApiKey,
                region = config.region,
                apiHostOverride = config.apiHost,
                cdnHostOverride = config.cdnHost,
                flushAt = config.flushAt,
                flushInterval = config.flushInterval,
                flushPolicies = config.flushPolicies,
                autoAddCustomerIODestination = config.autoAddCustomerIODestination,
                trackApplicationLifecycleEvents = config.trackApplicationLifecycleEvents,
                autoTrackDeviceAttributes = config.autoTrackDeviceAttributes,
                autoTrackActivityScreens = config.autoTrackActivityScreens,
                migrationSiteId = config.migrationSiteId,
                screenViewUse = config.screenViewUse
            )

            // Initialize CustomerIO instance before initializing the modules
            val customerIO = createInstance(
                androidSDKComponent = androidSDKComponent,
                moduleConfig = dataPipelinesConfig
            )

            // Register DataPipelines module and all other modules with SDKComponent
            modules[MODULE_NAME] = customerIO
            modules.putAll(config.modules.associateBy { module -> module.moduleName })

            modules.forEach { (_, module) ->
                logger.moduleInitStart(module)
                module.initialize()
                logger.moduleInitSuccess(module)
            }

            SDKComponent.eventBus.publish(Event.SdkInitializedEvent)
            logger.coreSdkInitSuccess()
        }

        /**
         * Sets up an instance that never holds the secret key and ignores calls, so a later
         * [instance] call doesn't crash somewhere unrelated. The configured modules are registered
         * so their accessors work too, but none are initialized, so their calls do nothing.
         */
        private fun initializeDisabled(androidSDKComponent: AndroidSDKComponent, config: CustomerIOConfig) {
            val disabledConfig = DataPipelinesModuleConfig(
                cdpApiKey = DISABLED_CDP_API_KEY,
                region = config.region,
                flushAt = config.flushAt,
                flushInterval = config.flushInterval,
                flushPolicies = config.flushPolicies,
                autoAddCustomerIODestination = false,
                trackApplicationLifecycleEvents = false,
                autoTrackDeviceAttributes = false,
                autoTrackActivityScreens = false,
                screenViewUse = config.screenViewUse
            )
            createInstance(androidSDKComponent = androidSDKComponent, moduleConfig = disabledConfig)
                .analytics.enabled = false
            SDKComponent.modules.putAll(config.modules.associateBy { module -> module.moduleName })
        }

        /**
         * Drops the disabled instance left by a refused secret key, so a valid key can still set up the SDK.
         */
        @Synchronized
        private fun releaseDisabledInstance() {
            val disabledInstance = instance?.takeIf { it.moduleConfig.cdpApiKey == DISABLED_CDP_API_KEY } ?: return
            runCatching { disabledInstance.analytics.shutdown() }
            // Drop the modules registered while disabled so only the new config's modules get set up
            SDKComponent.modules.clear()
            instance = null
        }

        /**
         * Creates and sets new instance of CustomerIO SDK using the provided implementation.
         * If the instance is already initialized, it will log an error and skip the initialization.
         * This method should be called only once during the application lifecycle using the provided builder.
         */
        @Synchronized
        @InternalCustomerIOApi
        private fun createInstance(
            androidSDKComponent: AndroidSDKComponent,
            moduleConfig: DataPipelinesModuleConfig
        ): CustomerIO {
            val logger = SDKComponent.dataPipelinesLogger

            val existingInstance = instance
            if (existingInstance != null) {
                logger.coreSdkAlreadyInitialized()
                return existingInstance
            }

            return CustomerIO(
                androidSDKComponent = androidSDKComponent,
                moduleConfig = moduleConfig,
                overrideAnalytics = SDKComponent.analyticsFactory?.invoke(moduleConfig)
            ).apply { instance = this }
        }

        /**
         * Clears the instance of CustomerIO SDK.
         * This method is used for testing purposes only and should not be used in production.
         */
        @InternalCustomerIOApi
        @VisibleForTesting(otherwise = VisibleForTesting.PACKAGE_PRIVATE)
        fun clearInstance() {
            // Stop Segment's threads and storage with the instance, as releaseDisabledInstance does
            instance?.let { runCatching { it.analytics.shutdown() } }
            // Reset SDKComponent to clear static references and avoid memory leaks
            SDKComponent.reset()
            instance = null
        }
    }
}

/** A device update sent from this process: its token, the type it was sent with, and every attribute it carried. */
private data class SentDeviceUpdate(
    val token: String,
    val tokenType: DeviceTokenType?,
    val attributes: Map<String, Any?>
)
