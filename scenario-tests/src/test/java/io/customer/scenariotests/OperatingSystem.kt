package io.customer.scenariotests

import android.os.Handler
import android.os.Looper
import io.customer.messagingpush.provider.DeviceToken
import io.customer.messagingpush.provider.DeviceTokenProvider
import io.customer.sdk.core.di.AndroidSDKComponent
import io.customer.sdk.core.di.SDKComponent
import io.customer.sdk.core.network.CustomerIOHttpClient
import io.customer.sdk.core.network.HttpRequestParams
import io.customer.sdk.data.model.DeviceTokenType
import io.customer.sdk.data.store.ApplicationStore
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * The device the app runs on, for one scenario: what the OS holds and answers, behind the seams the
 * SDK reads. Its state outlives a relaunch, as the OS's does.
 */
internal class OperatingSystem(private val capture: HandOffCapture) {
    /** The answer to "are notifications allowed": granted until a scenario says otherwise. */
    @Volatile
    var pushGranted: Boolean = true

    /** The push token the OS holds for the app, null until it gives one. */
    @Volatile
    var pushToken: String? = null

    /** The token fetch never answers, from now on (`os.token_fetch_hung`), as when Play services stops responding. */
    @Volatile
    var tokenFetchHung: Boolean = false

    /** Before the SDK is built in a new process: the OS behind each seam the SDK reads. */
    fun install(component: AndroidSDKComponent) {
        val store = component.applicationStore
        component.overrideDependency<ApplicationStore>(
            object : ApplicationStore by store {
                override val isPushEnabled: Boolean get() = pushGranted
            }
        )
        // A token fetch is answered later on the main thread, as Firebase's listener is, with the
        // token the OS holds by then
        component.overrideDependency<DeviceTokenProvider>(
            object : DeviceTokenProvider {
                override fun getCurrentToken(onComplete: (DeviceToken?) -> Unit) {
                    if (tokenFetchHung) return
                    Handler(Looper.getMainLooper()).post {
                        onComplete(pushToken?.let { DeviceToken(value = it, type = DeviceTokenType.TOKEN) })
                    }
                }
            }
        )
        SDKComponent.overrideDependency<CustomerIOHttpClient>(network)
    }

    /** The network: every request is an output, and every one succeeds. */
    private val network = object : CustomerIOHttpClient {
        override suspend fun request(params: HttpRequestParams): Result<String> {
            capture.request(params.method.name, outputFields(params))
            return Result.success("")
        }
    }

    /** `path` relative to the host, then `event` and each top-level primitive of the body's `properties` as `p.<key>`. */
    private fun outputFields(params: HttpRequestParams): List<Pair<String, String>> {
        val body = params.body?.let { runCatching { Json.parseToJsonElement(it) as? JsonObject }.getOrNull() }
        val event = (body?.get("event") as? JsonPrimitive)?.contentOrNull
        val properties = (body?.get("properties") as? JsonObject).orEmpty()
            .mapNotNull { (key, value) -> (value as? JsonPrimitive)?.let { "p.$key" to if (it is JsonNull) "" else it.content } }
        return listOfNotNull("path" to params.path, event?.let { "event" to it }) + properties
    }
}
