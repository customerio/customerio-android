package io.customer.datapipelines.handoff

import com.segment.analytics.kotlin.core.Analytics
import com.segment.analytics.kotlin.core.BaseEvent
import com.segment.analytics.kotlin.core.IdentifyEvent
import com.segment.analytics.kotlin.core.ScreenEvent
import com.segment.analytics.kotlin.core.TrackEvent
import com.segment.analytics.kotlin.core.UserInfo
import com.segment.analytics.kotlin.core.emptyJsonObject
import com.segment.analytics.kotlin.core.platform.EnrichmentClosure
import io.customer.datapipelines.di.segmentGatewayFactory
import io.customer.datapipelines.storage.CustomerIOStorage
import io.customer.sdk.core.di.SDKComponent
import java.lang.ref.WeakReference
import java.util.UUID
import java.util.WeakHashMap
import kotlinx.serialization.SerializationStrategy
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/**
 * Every call the SDK makes into Segment, and the identity reads behind its getters. Going through
 * one gateway means each hand-off is logged ([DataPipelinesLogTail]) and a test can wrap it. Plugin
 * registration, configuration and storage stay on [Analytics] itself.
 *
 * The members mirror the [Analytics] overloads the SDK calls, so a call site keeps the exact
 * overload and serializer it used before.
 */
internal interface SegmentGateway {
    fun <T> identify(userId: String, traits: T, serializationStrategy: SerializationStrategy<T>)

    /** Sets traits on the user of this moment, or on the anonymous id when nobody is identified. */
    fun <T> identify(traits: T, serializationStrategy: SerializationStrategy<T>)

    fun <T> track(name: String, properties: T, serializationStrategy: SerializationStrategy<T>, enrichment: EnrichmentClosure? = null)

    fun track(name: String, properties: JsonObject = emptyJsonObject)

    fun <T> screen(title: String, properties: T, serializationStrategy: SerializationStrategy<T>)

    fun screen(title: String)

    fun process(event: BaseEvent, enrichment: EnrichmentClosure? = null)

    fun reset()

    fun userId(): String?

    fun anonymousId(): String

    fun traits(): JsonObject?
}

// One gateway per Analytics instance, released with it
private val gateways = WeakHashMap<Analytics, SegmentGateway>()

/** The gateway for [this] instance, made on first use; tests can register a factory that wraps it. */
internal fun Analytics.gateway(): SegmentGateway = synchronized(gateways) {
    gateways.getOrPut(this) { SDKComponent.segmentGatewayFactory?.invoke(this) ?: LoggingSegmentGateway(AnalyticsSegmentGateway(this)) }
}

/** Logs each hand-off as SDK [instance]'s, then makes the call on [delegate] unchanged. */
internal class LoggingSegmentGateway(
    private val delegate: SegmentGateway,
    private val instance: Int? = DataPipelinesLogTail.currentInstance
) : SegmentGateway {

    override fun <T> identify(userId: String, traits: T, serializationStrategy: SerializationStrategy<T>) {
        DataPipelinesLogTail.handOff(instance, "segment.identify", userId = userId, properties = { DataPipelinesLogTail.encode(serializationStrategy, traits) })
        delegate.identify(userId = userId, traits = traits, serializationStrategy = serializationStrategy)
    }

    override fun <T> identify(traits: T, serializationStrategy: SerializationStrategy<T>) {
        DataPipelinesLogTail.handOff(instance, "segment.identify", properties = { DataPipelinesLogTail.encode(serializationStrategy, traits) })
        delegate.identify(traits = traits, serializationStrategy = serializationStrategy)
    }

    override fun <T> track(name: String, properties: T, serializationStrategy: SerializationStrategy<T>, enrichment: EnrichmentClosure?) {
        DataPipelinesLogTail.handOff(instance, "segment.track", event = name, properties = { DataPipelinesLogTail.encode(serializationStrategy, properties) }, enrichment = enrichment)
        delegate.track(name = name, properties = properties, serializationStrategy = serializationStrategy, enrichment = enrichment)
    }

    override fun track(name: String, properties: JsonObject) {
        DataPipelinesLogTail.handOff(instance, "segment.track", event = name, properties = { properties })
        delegate.track(name, properties)
    }

    override fun <T> screen(title: String, properties: T, serializationStrategy: SerializationStrategy<T>) {
        DataPipelinesLogTail.handOff(instance, "segment.screen", event = title, properties = { DataPipelinesLogTail.encode(serializationStrategy, properties) })
        delegate.screen(title = title, properties = properties, serializationStrategy = serializationStrategy)
    }

    override fun screen(title: String) {
        DataPipelinesLogTail.handOff(instance, "segment.screen", event = title)
        delegate.screen(title)
    }

    override fun process(event: BaseEvent, enrichment: EnrichmentClosure?) {
        if (DataPipelinesLogTail.isEnabled) {
            // Segment keeps a userId the event already holds, so it is carried
            val userId = runCatching { event.userId }.getOrNull()?.takeIf { it.isNotBlank() }
            when (event) {
                is TrackEvent -> DataPipelinesLogTail.handOff(instance, "segment.track", event = event.event, userId = userId, properties = { event.properties }, enrichment = enrichment)
                is ScreenEvent -> DataPipelinesLogTail.handOff(instance, "segment.screen", event = event.name, userId = userId, properties = { event.properties }, enrichment = enrichment)
                is IdentifyEvent -> DataPipelinesLogTail.handOff(instance, "segment.identify", userId = userId, properties = { event.traits }, enrichment = enrichment)
                else -> DataPipelinesLogTail.handOff(instance, "segment.${event.type.name.lowercase()}", userId = userId, enrichment = enrichment)
            }
        }
        delegate.process(event, enrichment)
    }

    override fun reset() {
        DataPipelinesLogTail.reset(instance)
        delegate.reset()
    }

    override fun userId(): String? = delegate.userId()

    override fun anonymousId(): String = delegate.anonymousId()

    override fun traits(): JsonObject? = delegate.traits()
}

/**
 * Makes each call on the instance, with the event's user fixed to the one at the time of the call.
 *
 * The instance is held weakly: [gateways] is keyed by the same instance, so a strong reference here
 * would keep every instance, including shut-down ones, alive for the life of the process. Callers
 * hold the instance themselves, so it is only gone when nothing can reach this gateway either; a
 * call made after that is dropped and the getters return empty values.
 */
internal class AnalyticsSegmentGateway(analytics: Analytics) : SegmentGateway {
    private val analyticsRef = WeakReference(analytics)

    private inline fun <R> onAnalytics(whenReleased: R, block: Analytics.() -> R): R {
        val analytics = analyticsRef.get() ?: return whenReleased
        return analytics.block()
    }

    /** Who events belong to. One value, so an event on another thread during a reset can't mix two sessions. */
    private data class Session(val userId: String?, val anonymousId: String, val traits: JsonObject? = null)

    // Null until the first identify or reset. Until then Segment holds what an earlier launch saved
    @Volatile
    private var session: Session? = null

    // The lock keeps a reset from landing between the two reads
    private fun currentSession(): Session = session ?: synchronized(this) {
        session ?: Session(
            userId = onAnalytics(null) { userId() }?.ifEmpty { null },
            anonymousId = onAnalytics("") { anonymousId() },
            traits = onAnalytics(null) { traits() }
        )
    }

    // Called under the lock, so the user saved last is the one of the last call
    private fun Analytics.saveUser(traits: JsonObject?) {
        val user = currentSession().copy(traits = traits)
        session = user
        (storage as? CustomerIOStorage)?.saveUser(UserInfo(anonymousId = user.anonymousId, userId = user.userId, traits = user.traits), analyticsScope)
    }

    /**
     * Segment fills in an event's user on a background thread, by which time a later identify or reset may
     * have run, or an earlier one may still be waiting. This sets the user of this moment instead.
     * [enrichment] runs last, so a user it sets wins.
     */
    private fun withCurrentUser(enrichment: EnrichmentClosure? = null): EnrichmentClosure {
        val eventSession = currentSession()
        return { event ->
            event?.anonymousId = eventSession.anonymousId
            // Empty when nobody was identified, as on iOS, so the event doesn't go to whoever logs in next
            event?.userId = eventSession.userId.orEmpty()
            if (enrichment == null) event else enrichment(event)
        }
    }

    // Locked like reset, so neither it nor another identify can change the session halfway
    override fun <T> identify(userId: String, traits: T, serializationStrategy: SerializationStrategy<T>) = synchronized(this) {
        val previous = currentSession()
        // Until the new traits are encoded, the old ones stay only if they are this user's
        session = Session(userId = userId, anonymousId = previous.anonymousId, traits = previous.traits.takeIf { previous.userId == userId })
        onAnalytics(Unit) {
            val encodedTraits = Json.encodeToJsonElement(serializationStrategy, traits).jsonObject
            identify(userId = userId, traits = encodedTraits, enrichment = withCurrentUser())
            saveUser(encodedTraits)
        }
    }

    override fun <T> identify(traits: T, serializationStrategy: SerializationStrategy<T>) = synchronized(this) {
        // Set first, so events on other threads don't wait for the lock
        session = currentSession()
        onAnalytics(Unit) {
            val encodedTraits = Json.encodeToJsonElement(serializationStrategy, traits).jsonObject
            identify(traits = encodedTraits, enrichment = withCurrentUser())
            saveUser(encodedTraits)
        }
    }

    override fun <T> track(name: String, properties: T, serializationStrategy: SerializationStrategy<T>, enrichment: EnrichmentClosure?) =
        onAnalytics(Unit) { track(name = name, properties = properties, serializationStrategy = serializationStrategy, enrichment = withCurrentUser(enrichment)) }

    override fun track(name: String, properties: JsonObject) =
        onAnalytics(Unit) { track(name, properties, withCurrentUser()) }

    override fun <T> screen(title: String, properties: T, serializationStrategy: SerializationStrategy<T>) =
        onAnalytics(Unit) { screen(title = title, properties = properties, serializationStrategy = serializationStrategy, enrichment = withCurrentUser()) }

    override fun screen(title: String) = onAnalytics(Unit) { screen(title, enrichment = withCurrentUser()) }

    override fun process(event: BaseEvent, enrichment: EnrichmentClosure?) =
        onAnalytics(Unit) { process(event, withCurrentUser(enrichment)) }

    override fun reset() = synchronized(this) {
        onAnalytics(Unit) {
            reset()
            // Not Segment's new one: an earlier identify it still works on can put the old one back before it's read here
            session = Session(userId = null, anonymousId = UUID.randomUUID().toString())
            saveUser(traits = null)
        }
    }

    // Segment's own answers can still be the previous user's after an identify or reset
    override fun userId(): String? = currentSession().userId

    override fun anonymousId(): String = currentSession().anonymousId

    override fun traits(): JsonObject? = currentSession().traits
}
