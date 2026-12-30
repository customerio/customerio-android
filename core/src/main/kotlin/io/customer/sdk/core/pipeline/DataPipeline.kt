package io.customer.sdk.core.pipeline

import io.customer.base.internal.InternalCustomerIOApi
import io.customer.sdk.data.model.Region

/**
 * Abstraction for sending track events to the data pipeline.
 *
 * Modules retrieve an implementation via `SDKComponent.getOrNull<DataPipeline>()`
 * to send events directly without going through EventBus.
 *
 * This is an internal SDK contract — not intended for use by host app developers.
 */
@InternalCustomerIOApi
interface DataPipeline {
    /**
     * Whether a user is currently identified. Updated synchronously on the caller's thread
     * during identify()/clearIdentify(), so it is accurate the instant those calls return —
     * a consumer may gate on it immediately after identify() without racing async propagation.
     */
    val isUserIdentified: Boolean

    /**
     * The id of the identified user, or null when no user is identified. Read on the caller's
     * thread, so a module can pin work to the user who was identified when the work started.
     */
    val identifiedUserId: String?

    /** The anonymous id events carry right now, whether or not a user is identified. */
    val anonymousId: String

    // The API key and region the SDK was set up with, so modules use the same ones
    val cdpApiKey: String
    val region: Region

    fun track(name: String, properties: Map<String, Any?>)
}
