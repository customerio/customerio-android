package io.customer.messagingpush.provider

import android.content.Context
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.google.firebase.installations.FirebaseInstallationsException
import io.customer.base.internal.InternalCustomerIOApi
import io.customer.messagingpush.logger.PushNotificationLogger
import io.customer.sdk.communication.Event
import io.customer.sdk.communication.EventBus
import io.customer.sdk.communication.subscribe
import io.customer.sdk.data.model.DeviceTokenType
import java.util.concurrent.atomic.AtomicInteger

/**
 *  Responsible for token generation and validity
 */
@InternalCustomerIOApi
interface DeviceTokenProvider {
    fun getCurrentToken(onComplete: (DeviceToken?) -> Unit)
}

/** A value fetched from Firebase, with whether it's a legacy token or an installation ID. */
@InternalCustomerIOApi
data class DeviceToken(val value: String, val type: DeviceTokenType)

/**
 * Wrapper around FCM SDK to make the code base more testable. There is no concept of checked-exceptions in Kotlin
 * so we need to handle the exception manually.
 */
internal class FCMTokenProviderImpl(
    private val context: Context,
    private val googleApiAvailabilityProvider: () -> GoogleApiAvailability,
    private val tokenSource: FirebaseTokenSource,
    private val pushLogger: PushNotificationLogger,
    private val eventBus: EventBus,
    private val scheduleRetry: (delayMillis: Long, retry: () -> Unit) -> Unit
) : DeviceTokenProvider {

    // Counts token registrations seen on the bus from any source (e.g. onNewToken), so a fetch can tell a token
    // has registered since it started
    private val tokenRegistrations = AtomicInteger()

    init {
        eventBus.subscribe<Event.RegisterDeviceTokenEvent> { tokenRegistrations.incrementAndGet() }
    }

    /** Null when Play Services is available, otherwise the failure to report. */
    private fun playServicesFailure(): Event.PushTokenUnavailableEvent? {
        return try {
            val googleApiAvailability = googleApiAvailabilityProvider()
            val result = googleApiAvailability.isGooglePlayServicesAvailable(context)

            if (result == ConnectionResult.SUCCESS) {
                pushLogger.logGooglePlayServicesAvailable()
                null
            } else {
                pushLogger.logGooglePlayServicesUnavailable(result)
                // Play Services is mid-update, so it's temporary
                if (result == ConnectionResult.SERVICE_UPDATING) {
                    return Event.PushTokenUnavailableEvent(reason = failureReason(DETAIL_SERVICE_UPDATING), detail = DETAIL_SERVICE_UPDATING)
                }
                // The ConnectionResult code, e.g. service_missing or service_version_update_required
                val detail = runCatching { googleApiAvailability.getErrorString(result) }.getOrNull()
                    ?.takeIf { FCM_ERROR_CODE.matches(it) }?.lowercase().orEmpty()
                Event.PushTokenUnavailableEvent(reason = REASON_PLAY_SERVICES_UNAVAILABLE, detail = detail)
            }
        } catch (exception: Throwable) {
            pushLogger.logGooglePlayServicesAvailabilityCheckFailed(exception)
            // Availability is unknown, not missing
            Event.PushTokenUnavailableEvent(reason = REASON_TOKEN_FETCH_FAILED, detail = DETAIL_PLAY_SERVICES_CHECK_FAILED)
        }
    }

    override fun getCurrentToken(onComplete: (DeviceToken?) -> Unit) =
        fetchToken(attempt = 0, registrationsAtStart = tokenRegistrations.get(), onComplete = onComplete)

    private fun fetchToken(attempt: Int, registrationsAtStart: Int, onComplete: (DeviceToken?) -> Unit) {
        pushLogger.obtainingTokenStarted()
        try {
            val playServicesFailure = playServicesFailure()
            if (playServicesFailure != null) {
                if (playServicesFailure.detail in TRANSIENT_DETAILS) {
                    onFetchFailed(playServicesFailure.detail, attempt, registrationsAtStart, onComplete)
                } else {
                    eventBus.publish(playServicesFailure)
                    onComplete(null)
                }
                return
            }

            tokenSource.fetchToken().addOnCompleteListener { task ->
                if (task.isSuccessful) {
                    val existingDeviceToken = task.result
                    pushLogger.obtainingTokenSuccess(existingDeviceToken.value)

                    onComplete(existingDeviceToken)
                } else {
                    pushLogger.obtainingTokenFailed(task.exception)
                    onFetchFailed(failureDetail(task.exception), attempt, registrationsAtStart, onComplete)
                }
            }
        } catch (exception: Throwable) {
            pushLogger.obtainingTokenFailed(exception)
            onFetchFailed(failureDetail(exception), attempt, registrationsAtStart, onComplete)
        }
    }

    // A transient error (e.g. offline) is retried, and reported only if it outlasts every retry
    private fun onFetchFailed(detail: String, attempt: Int, registrationsAtStart: Int, onComplete: (DeviceToken?) -> Unit) {
        // A token registered meanwhile, so this failure must not retry or report no_token over it
        if (tokenRegisteredSince(registrationsAtStart)) {
            onComplete(null)
            return
        }
        val retryDelay = RETRY_DELAYS_MILLIS.getOrNull(attempt)
        if (detail in TRANSIENT_DETAILS && retryDelay != null) {
            pushLogger.logTokenFetchRetryScheduled(detail, retryDelay)
            scheduleRetry(retryDelay) {
                if (tokenRegisteredSince(registrationsAtStart)) onComplete(null) else fetchToken(attempt + 1, registrationsAtStart, onComplete)
            }
            return
        }
        reportTokenUnavailable(detail)
        onComplete(null)
    }

    private fun tokenRegisteredSince(registrationsAtStart: Int) = tokenRegistrations.get() != registrationsAtStart

    private fun reportTokenUnavailable(detail: String) {
        eventBus.publish(Event.PushTokenUnavailableEvent(reason = failureReason(detail), detail = detail))
    }

    internal companion object {
        private const val REASON_PLAY_SERVICES_UNAVAILABLE = "play_services_unavailable"
        private const val REASON_TOKEN_FETCH_FAILED = "token_fetch_failed"
        private const val DETAIL_PLAY_SERVICES_CHECK_FAILED = "play_services_check_failed"
        const val DETAIL_FIREBASE_NOT_INITIALIZED = "firebase_not_initialized"
        private const val DETAIL_INTERNAL_SERVER_ERROR = "internal_server_error"
        private const val DETAIL_SERVICE_UPDATING = "service_updating"

        // FCM reports failures as code-only messages, e.g. SERVICE_NOT_AVAILABLE. Anything else is free
        // text and must not leave the device.
        private val FCM_ERROR_CODE = Regex("[A-Z][A-Z_]{2,63}")
        private const val MAX_CAUSE_DEPTH = 8

        // Network, server or Play Services update conditions, not setup problems
        private val TRANSIENT_DETAILS = setOf(
            "service_not_available",
            DETAIL_INTERNAL_SERVER_ERROR,
            "timeout",
            "fis_unavailable",
            "fis_too_many_requests",
            DETAIL_SERVICE_UPDATING
        )
        private val RETRY_DELAYS_MILLIS = listOf(30_000L, 60_000L, 120_000L)

        /** The raw FCM or FIS code of a token fetch failure, or empty. Never the error's own text unless it is a code. */
        fun failureDetail(error: Throwable?): String {
            // Bounded, since a cause chain can loop
            generateSequence(error) { it.cause }.take(MAX_CAUSE_DEPTH).forEach { cause ->
                if (cause is FirebaseInstallationsException) return "fis_${cause.status.name.lowercase()}"
                // FirebaseApp.getInstance() throws this when google-services config is missing or init failed
                if (cause is IllegalStateException && cause.message?.contains("FirebaseApp is not initialized") == true) {
                    return DETAIL_FIREBASE_NOT_INITIALIZED
                }
                // FCM's one camel-case code, which it also treats as retryable
                if (cause.message == "InternalServerError") return DETAIL_INTERNAL_SERVER_ERROR
                cause.message?.takeIf { FCM_ERROR_CODE.matches(it) }?.let { return it.lowercase() }
            }
            return ""
        }

        /** Maps a raw failure code to the reason code shared with the iOS SDK. */
        fun failureReason(detail: String): String = when (detail) {
            DETAIL_FIREBASE_NOT_INITIALIZED -> Event.PushTokenUnavailableEvent.REASON_FIREBASE_NOT_CONFIGURED
            "fis_bad_config" -> Event.PushTokenUnavailableEvent.REASON_FIREBASE_BAD_CONFIG
            "authentication_failed" -> "fcm_auth_failed"
            in TRANSIENT_DETAILS -> Event.PushTokenUnavailableEvent.REASON_SERVICE_UNAVAILABLE
            else -> REASON_TOKEN_FETCH_FAILED
        }
    }
}
