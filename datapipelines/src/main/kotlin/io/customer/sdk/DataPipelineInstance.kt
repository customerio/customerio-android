package io.customer.sdk

import com.segment.analytics.kotlin.core.utilities.JsonAnySerializer
import io.customer.base.internal.InternalCustomerIOApi
import io.customer.datapipelines.extensions.sanitizeForJson
import io.customer.datapipelines.handoff.DataPipelinesLogTail
import io.customer.sdk.core.di.SDKComponent
import io.customer.sdk.core.identity.UserJwtProvider
import io.customer.sdk.core.identity.userJwtStore
import io.customer.sdk.data.model.CustomAttributes
import io.customer.sdk.events.TrackMetric
import kotlinx.serialization.SerializationStrategy
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.serializer

/**
 * Extends [CustomerIOInstance] to provide the instance of CustomerIO SDK with
 * Data Pipelines implementation.
 */
abstract class DataPipelineInstance : CustomerIOInstance {

    private inline fun <T> synchronized(block: () -> T): T = synchronized(this) { block() }

    /**
     * Custom profile attributes for the current profile.
     * Note: For setting attributes, use the setProfileAttributes() function.
     */
    @Deprecated("Use setProfileAttributes() function instead")
    abstract val profileAttributes: CustomAttributes

    /**
     * Set custom profile attributes to be added to current profile.
     * @param attributes Map of custom attributes to be added to the profile
     */
    abstract fun setProfileAttributes(attributes: CustomAttributes)

    /**
     * Identify a customer (aka: Add or update a profile).
     * [Learn more](https://customer.io/docs/identifying-people/) about identifying a customer in Customer.io
     * Note: You can only identify 1 profile at a time in your SDK. If you call this function multiple times,
     * the previously identified profile will be removed. Only the latest identified customer is persisted.
     *
     * @param Traits Serializable json object to be added.
     * @param userId Identifier you want to assign to the customer.
     * This value can be an internal ID that your system uses or an email address.
     * [Learn more](https://customer.io/docs/api/#operation/identify)
     * @param traits [Traits] about the user. Needs to be [serializable](https://github.com/Kotlin/kotlinx.serialization/blob/master/docs/serializers.md)
     */
    @Deprecated(
        message = "Use identify(userId: String, traits: Map<String, Any?>) instead",
        level = DeprecationLevel.WARNING
    )
    inline fun <reified Traits> identify(userId: String, traits: Traits) {
        identify(userId = userId, traits = traits, serializationStrategy = JsonAnySerializer.serializersModule.serializer())
    }

    /**
     * Identify a customer (aka: Add or update a profile).
     * [Learn more](https://customer.io/docs/identifying-people/) about identifying a customer in Customer.io
     * Note: You can only identify 1 profile at a time in your SDK. If you call this function multiple times,
     * the previously identified profile will be removed. Only the latest identified customer is persisted.
     *
     * @param userId Identifier you want to assign to the customer.
     * This value can be an internal ID that your system uses or an email address.
     * [Learn more](https://customer.io/docs/api/#operation/identify)
     * @param traits JsonObject about the user.
     */
    @Deprecated(
        message = "Use identify(userId: String, traits: Map<String, Any?>) instead",
        level = DeprecationLevel.WARNING
    )
    fun identify(userId: String, traits: JsonObject) {
        identify(userId = userId, traits = traits, serializationStrategy = JsonAnySerializer.serializersModule.serializer())
    }

    /**
     * Identify a customer (aka: Add or update a profile).
     * [Learn more](https://customer.io/docs/identifying-people/) about identifying a customer in Customer.io
     * Note: You can only identify 1 profile at a time in your SDK. If you call this function multiple times,
     * the previously identified profile will be removed. Only the latest identified customer is persisted.
     *
     * @param userId Identifier you want to assign to the customer.
     * This value can be an internal ID that your system uses or an email address.
     * [Learn more](https://customer.io/docs/api/#operation/identify)
     * @param traits Map of <String, Any> to be added
     */
    @JvmOverloads
    fun identify(userId: String, traits: Map<String, Any?> = emptyMap()) {
        // Method needed for Java interop as inline doesn't work with Java
        identify(userId = userId, traits = traits.sanitizeForJson(), serializationStrategy = JsonAnySerializer.serializersModule.serializer())
    }

    /**
     * Identify a customer (aka: Add or update a profile).
     * [Learn more](https://customer.io/docs/identifying-people/) about identifying a customer in Customer.io
     * Note: You can only identify 1 profile at a time in your SDK. If you call this function multiple times,
     * the previously identified profile will be removed. Only the latest identified customer is persisted.
     *
     * @param Traits Serializable json object to be added.
     * @param userId Identifier you want to assign to the customer.
     * This value can be an internal ID that your system uses or an email address.
     * [Learn more](https://customer.io/docs/api/#operation/identify)
     * @param traits [Traits] about the user. Needs to be [serializable](https://github.com/Kotlin/kotlinx.serialization/blob/master/docs/serializers.md)
     * @param serializationStrategy strategy to serialize [traits]
     */
    @Deprecated(
        message = "Use identify(userId: String, traits: Map<String, Any?>) instead",
        level = DeprecationLevel.WARNING
    )
    fun <Traits> identify(
        userId: String,
        traits: Traits,
        serializationStrategy: SerializationStrategy<Traits>
    ) {
        synchronized {
            DataPipelinesLogTail.input("api.identify", { listOf("user" to userId, "traits" to (traits as? Map<*, *>)?.size?.toString()) }) {
                identifyImpl(userId, traits, serializationStrategy)
            }
        }
    }

    /**
     * Implementation of identify to be overridden by subclasses.
     */
    protected abstract fun <Traits> identifyImpl(
        userId: String,
        traits: Traits,
        serializationStrategy: SerializationStrategy<Traits>
    )

    /**
     * The track method helps you record events: the things your users do on your app.
     * Each track call records a single event. Each event has a name and properties.
     * For example, if you send a track call when someone starts a video on your app,
     * the name of the event might be Video Started,
     * and the properties might include the title of the video, the length of the video, and so on.
     *
     * @param name Name of the action
     * @param properties custom values providing extra information about the event.
     * @see [Learn more](https://customer.io/docs/cdp/sources/source-spec/track-spec/)
     */
    @Deprecated(
        message = "Use track(name: String, properties: Map<String, Any?>) instead",
        level = DeprecationLevel.WARNING
    )
    fun track(name: String, properties: JsonObject) {
        track(name = name, properties = properties, serializationStrategy = JsonAnySerializer.serializersModule.serializer())
    }

    /**
     * The track method helps you record events: the things your users do on your app.
     * Each track call records a single event. Each event has a name and properties.
     * For example, if you send a track call when someone starts a video on your app,
     * the name of the event might be Video Started,
     * and the properties might include the title of the video, the length of the video, and so on.
     *
     * @param name Name of the action
     * @param properties Map of <String, Any> to be added
     * @see [Learn more](https://customer.io/docs/cdp/sources/source-spec/track-spec/)
     */
    @JvmOverloads
    fun track(name: String, properties: Map<String, Any?> = emptyMap()) {
        // Method needed for Java interop as inline doesn't work with Java
        track(name = name, properties = properties.sanitizeForJson(), serializationStrategy = JsonAnySerializer.serializersModule.serializer())
    }

    /**
     * The track method helps you record events: the things your users do on your app.
     * Each track call records a single event. Each event has a name and properties.
     * For example, if you send a track call when someone starts a video on your app,
     * the name of the event might be Video Started,
     * and the properties might include the title of the video, the length of the video, and so on.
     *
     * @param name Name of the action
     * @param properties to describe the action. Needs to be [serializable](https://github.com/Kotlin/kotlinx.serialization/blob/master/docs/serializers.md)
     * @param serializationStrategy strategy to serialize [properties]
     * @see [Learn more](https://customer.io/docs/cdp/sources/source-spec/track-spec/)
     */
    @Deprecated(
        message = "Use track(name: String, properties: Map<String, Any?>) instead",
        level = DeprecationLevel.WARNING
    )
    fun <T> track(
        name: String,
        properties: T,
        serializationStrategy: SerializationStrategy<T>
    ) {
        synchronized {
            DataPipelinesLogTail.input("api.track", { listOf("event" to name) }) {
                trackImpl(name, properties, serializationStrategy)
            }
        }
    }

    /**
     * Implementation of track to be overridden by subclasses.
     */
    protected abstract fun <T> trackImpl(
        name: String,
        properties: T,
        serializationStrategy: SerializationStrategy<T>
    )

    /**
     * The track method helps you record events: the things your users do on your app.
     * Each track call records a single event. Each event has a name and properties.
     * For example, if you send a track call when someone starts a video on your app,
     * the name of the event might be Video Started,
     * and the properties might include the title of the video, the length of the video, and so on.
     *
     * @param name Name of the action
     * @param properties to describe the action. Needs to be [serializable](https://github.com/Kotlin/kotlinx.serialization/blob/master/docs/serializers.md)
     * @see [Learn more](https://customer.io/docs/cdp/sources/source-spec/track-spec/)
     */
    @Deprecated(
        message = "Use track(name: String, properties: Map<String, Any?>) instead",
        level = DeprecationLevel.WARNING
    )
    inline fun <reified T> track(
        name: String,
        properties: T
    ) {
        track(name = name, properties = properties, serializationStrategy = JsonAnySerializer.serializersModule.serializer())
    }

    /**
     * The screen methods represents screen views in your mobile apps
     *
     * @param title A name for the screen.
     * @param properties Additional details about the screen.
     * @see [Learn more](https://customer.io/docs/cdp/sources/source-spec/screen-spec/)
     */
    @Deprecated(
        message = "Use screen(title: String, properties: Map<String, Any?>) instead",
        level = DeprecationLevel.WARNING
    )
    fun screen(title: String, properties: JsonObject) {
        screen(title = title, properties = properties, serializationStrategy = JsonAnySerializer.serializersModule.serializer())
    }

    /**
     * The screen methods represents screen views in your mobile apps
     *
     * @param title A name for the screen.
     * @param properties Additional details about the screen in Map <String, Any> format.
     * @see [Learn more](https://customer.io/docs/cdp/sources/source-spec/screen-spec/)
     */
    @JvmOverloads
    fun screen(title: String, properties: Map<String, Any?> = emptyMap()) {
        // Method needed for Java interop as inline doesn't work with Java
        screen(title = title, properties = properties.sanitizeForJson(), serializationStrategy = JsonAnySerializer.serializersModule.serializer())
    }

    /**
     * The screen methods represents screen views in your mobile apps
     *
     * @param title A name for the screen.
     * @param properties Additional details about the screen.
     * @see [Learn more](https://customer.io/docs/cdp/sources/source-spec/screen-spec/)
     */
    @Deprecated(
        message = "Use screen(title: String, properties: Map<String, Any?>) instead",
        level = DeprecationLevel.WARNING
    )
    fun <T> screen(
        title: String,
        properties: T,
        serializationStrategy: SerializationStrategy<T>
    ) {
        synchronized {
            DataPipelinesLogTail.input("api.screen", { listOf("event" to title) }) {
                screenImpl(title, properties, serializationStrategy)
            }
        }
    }

    /**
     * Implementation of screen to be overridden by subclasses.
     */
    protected abstract fun <T> screenImpl(
        title: String,
        properties: T,
        serializationStrategy: SerializationStrategy<T>
    )

    /**
     * The screen methods represents screen views in your mobile apps
     *
     * @param title A name for the screen.
     * @param properties Additional details about the screen.
     * @see [Learn more](https://customer.io/docs/cdp/sources/source-spec/screen-spec/)
     */
    @Deprecated(
        message = "Use screen(title: String, properties: Map<String, Any?>) instead",
        level = DeprecationLevel.WARNING
    )
    inline fun <reified T> screen(
        title: String,
        properties: T
    ) {
        screen(title = title, properties = properties, serializationStrategy = JsonAnySerializer.serializersModule.serializer())
    }

    /**
     * Stop identifying the currently persisted customer. All future calls to the SDK will no longer
     * be associated with the previously identified customer.
     * Note: If you simply want to identify a *new* customer, this function call is optional. Simply
     * call `identify()` again to identify the new customer profile over the existing.
     * If no profile has been identified yet, this function will reset anonymous profile.
     */
    fun clearIdentify() {
        synchronized {
            DataPipelinesLogTail.input("api.clear_identify") { clearIdentifyImpl() }
        }
    }

    /**
     * Implementation of clearIdentify to be overridden by subclasses.
     */
    protected abstract fun clearIdentifyImpl()

    /**
     * Signs the user in, for workspaces that require signed SDK requests. In that mode this
     * replaces `identify` for choosing who the user is.
     *
     * [jwt] is the RS256 JWT your backend signed after creating or identifying the person with a
     * secret key: its `sub` is `cio_<cio_id>`, its `aud` is your workspace's ID as a string, its
     * `exp` is at most 24 hours away, and its optional `uid` is the identifier your app knows them
     * by. The SDK identifies the token's user (`uid`, or `sub` when
     * there is none), registers the device to them, and sends the token with event uploads and
     * in-app requests. While that user is identified, `identify` only updates their traits, and
     * one naming anyone else is ignored.
     *
     * Call it again on every app start: the token is kept in memory only. Register a
     * [UserJwtProvider] with [setUserJwtProvider] so the SDK replaces a token before it expires, or
     * call this again with each fresh token. A blank [jwt] stops sending a token; a token whose
     * `sub` isn't `cio_<hex>` is ignored.
     */
    fun setUserJwt(jwt: String) {
        synchronized {
            DataPipelinesLogTail.input("api.set_user_jwt") { setUserJwtImpl(jwt) }
        }
    }

    /**
     * Implementation of setUserJwt to be overridden by subclasses.
     */
    protected abstract fun setUserJwtImpl(jwt: String)

    /** Stops sending a user JWT. */
    @OptIn(InternalCustomerIOApi::class)
    fun clearUserJwt() {
        SDKComponent.userJwtStore.set(null)
    }

    /**
     * Registers (or, with null, removes) the [UserJwtProvider] the SDK asks for a fresh token from
     * your backend shortly before the one set with [setUserJwt] expires, and after Customer.io
     * rejects it as expired. Without one, events sent with an expired token are dropped.
     */
    @OptIn(InternalCustomerIOApi::class)
    fun setUserJwtProvider(provider: UserJwtProvider?) {
        SDKComponent.userJwtStore.provider = provider
    }

    /**
     * The track method helps manually record metric events for push notifications and
     * in-app messages.
     *
     * @param event [TrackMetric] event to be tracked.
     */
    fun trackMetric(event: TrackMetric) {
        synchronized {
            DataPipelinesLogTail.input("api.track_metric", { listOf("metric" to event.metric.name, "delivery" to event.deliveryId) }) {
                trackMetricImpl(event)
            }
        }
    }

    /**
     * Implementation of trackMetric to be overridden by subclasses.
     */
    protected abstract fun trackMetricImpl(event: TrackMetric)

    /**
     * The device token that is currently registered with the push notification service.
     */
    abstract val registeredDeviceToken: String?

    /**
     * The anonymousId that is currently associated with the user.
     */
    abstract val anonymousId: String

    /**
     * The userId that is currently associated with the user.
     */
    abstract val userId: String?

    /**
     * Use to provide additional and custom device attributes
     * apart from the ones the SDK is programmed to send to customer workspace.
     */
    @Deprecated("Use setDeviceAttributes() function instead")
    abstract val deviceAttributes: CustomAttributes

    /**
     * Use to provide additional and custom device attributes
     * apart from the ones the SDK is programmed to send to customer workspace.
     */
    abstract fun setDeviceAttributes(attributes: CustomAttributes)

    /**
     * Registers a new device token with Customer.io, associated with the current
     * profile. If there is no profile identified yet, this will store the device
     * token and associate it with anonymous profile, and later merge it to
     * identified profile.
     */
    fun registerDeviceToken(deviceToken: String) {
        synchronized {
            DataPipelinesLogTail.input("api.register_token", { listOf("token" to deviceToken) }) { registerDeviceTokenImpl(deviceToken) }
        }
    }

    /**
     * Implementation of registerDeviceToken to be overridden by subclasses.
     */
    protected abstract fun registerDeviceTokenImpl(deviceToken: String)

    /**
     * Delete the currently registered device token
     */
    fun deleteDeviceToken() {
        synchronized {
            DataPipelinesLogTail.input("api.delete_token") { deleteDeviceTokenImpl() }
        }
    }

    /**
     * Implementation of deleteDeviceToken to be overridden by subclasses.
     */
    protected abstract fun deleteDeviceTokenImpl()
}
