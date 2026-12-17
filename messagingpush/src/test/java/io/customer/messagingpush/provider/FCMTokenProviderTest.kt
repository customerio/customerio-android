package io.customer.messagingpush.provider

import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.gms.tasks.OnCompleteListener
import com.google.android.gms.tasks.Task
import com.google.firebase.installations.FirebaseInstallationsException
import io.customer.commontest.core.JUnit5Test
import io.customer.commontest.extensions.assertCalledNever
import io.customer.commontest.extensions.assertCalledOnce
import io.customer.messagingpush.logger.PushNotificationLogger
import io.customer.sdk.communication.Event
import io.customer.sdk.communication.EventBus
import io.customer.sdk.data.model.DeviceTokenType
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import java.io.IOException
import java.util.concurrent.ExecutionException
import kotlinx.coroutines.runBlocking
import org.amshove.kluent.shouldBeEmpty
import org.amshove.kluent.shouldBeEqualTo
import org.amshove.kluent.shouldHaveSize
import org.junit.jupiter.api.Test

class FCMTokenProviderTest : JUnit5Test() {

    private val mockGoogleApiAvailability = mockk<GoogleApiAvailability>()
    private val mockTokenSource = mockk<FirebaseTokenSource>()
    private val mockPushLogger = mockk<PushNotificationLogger>(relaxed = true)
    private val mockEventBus = mockk<EventBus>(relaxed = true)
    private val scheduledRetries = mutableListOf<Pair<Long, () -> Unit>>()

    private val tokenProvider: DeviceTokenProvider = FCMTokenProviderImpl(
        contextMock,
        { mockGoogleApiAvailability },
        mockTokenSource,
        mockPushLogger,
        mockEventBus
    ) { delayMillis, retry -> scheduledRetries += delayMillis to retry }

    private fun publishTokenRegistered() = runBlocking {
        val subscriber = slot<suspend (Event.RegisterDeviceTokenEvent) -> Unit>()
        verify { mockEventBus.subscribe(Event.RegisterDeviceTokenEvent::class, capture(subscriber)) }
        subscriber.captured(Event.RegisterDeviceTokenEvent("new-token", DeviceTokenType.TOKEN))
    }

    private fun runScheduledRetry() {
        scheduledRetries.last().second.invoke()
    }

    private fun failingTask(exception: Exception): Task<DeviceToken> {
        val task = mockk<Task<DeviceToken>>(relaxed = true)
        val taskSlot = slot<OnCompleteListener<DeviceToken>>()
        every { task.isSuccessful } returns false
        every { task.exception } returns exception
        every { task.addOnCompleteListener(capture(taskSlot)) } answers {
            taskSlot.captured.onComplete(task)
            task
        }
        return task
    }

    private fun successfulTask(token: DeviceToken): Task<DeviceToken> {
        val task = mockk<Task<DeviceToken>>(relaxed = true)
        val taskSlot = slot<OnCompleteListener<DeviceToken>>()
        every { task.isSuccessful } returns true
        every { task.result } returns token
        every { task.addOnCompleteListener(capture(taskSlot)) } answers {
            taskSlot.captured.onComplete(task)
            task
        }
        return task
    }

    private fun givenTokenFetchFails(exception: Exception) {
        every { mockGoogleApiAvailability.isGooglePlayServicesAvailable(contextMock) } returns ConnectionResult.SUCCESS
        every { mockTokenSource.fetchToken() } returns failingTask(exception)
    }

    private fun assertReported(reason: String, detail: String) {
        assertCalledOnce { mockEventBus.publish(Event.PushTokenUnavailableEvent(reason = reason, detail = detail)) }
    }

    private fun givenPlayServicesUnavailable(code: Int, errorString: String) {
        every { mockGoogleApiAvailability.isGooglePlayServicesAvailable(contextMock) } returns code
        every { mockGoogleApiAvailability.getErrorString(code) } returns errorString
    }

    @Test
    fun getCurrentToken_givenPlayServicesMissing_expectUnavailableReportedWithCode() {
        givenPlayServicesUnavailable(ConnectionResult.SERVICE_MISSING, "SERVICE_MISSING")

        tokenProvider.getCurrentToken { }

        assertReported(reason = "play_services_unavailable", detail = "service_missing")
    }

    @Test
    fun getCurrentToken_givenPlayServicesNeedsUpdate_expectUnavailableReportedWithCode() {
        givenPlayServicesUnavailable(ConnectionResult.SERVICE_VERSION_UPDATE_REQUIRED, "SERVICE_VERSION_UPDATE_REQUIRED")

        tokenProvider.getCurrentToken { }

        assertReported(reason = "play_services_unavailable", detail = "service_version_update_required")
    }

    @Test
    fun getCurrentToken_givenPlayServicesUpdating_expectRetryScheduledAndNothingReported() {
        givenPlayServicesUnavailable(ConnectionResult.SERVICE_UPDATING, "SERVICE_UPDATING")

        tokenProvider.getCurrentToken { }

        scheduledRetries shouldHaveSize 1
        assertCalledNever { mockEventBus.publish(any()) }
    }

    @Test
    fun getCurrentToken_givenPlayServicesUpdatedBeforeRetry_expectTokenFetchedAndNothingReported() {
        val token = DeviceToken("fcm-token", DeviceTokenType.TOKEN)
        every { mockGoogleApiAvailability.isGooglePlayServicesAvailable(contextMock) } returnsMany listOf(
            ConnectionResult.SERVICE_UPDATING,
            ConnectionResult.SUCCESS
        )
        every { mockTokenSource.fetchToken() } returns successfulTask(token)
        var result: DeviceToken? = null

        tokenProvider.getCurrentToken { result = it }
        runScheduledRetry()

        result shouldBeEqualTo token
        assertCalledNever { mockEventBus.publish(any()) }
    }

    @Test
    fun getCurrentToken_givenPlayServicesUpdatingOutlastsRetries_expectServiceUnavailableReportedOnce() {
        givenPlayServicesUnavailable(ConnectionResult.SERVICE_UPDATING, "SERVICE_UPDATING")

        tokenProvider.getCurrentToken { }
        repeat(3) { runScheduledRetry() }

        scheduledRetries shouldHaveSize 3
        assertReported(reason = "service_unavailable", detail = "service_updating")
        assertCalledNever { mockTokenSource.fetchToken() }
    }

    @Test
    fun getCurrentToken_givenPlayServicesCodeNotACodeName_expectUnavailableReportedWithEmptyDetail() {
        givenPlayServicesUnavailable(99, "UNKNOWN_ERROR_CODE(99)")

        tokenProvider.getCurrentToken { }

        assertReported(reason = "play_services_unavailable", detail = "")
    }

    @Test
    fun getCurrentToken_givenPlayServicesCheckThrows_expectCheckFailedReportedAndNoFetch() {
        every { mockGoogleApiAvailability.isGooglePlayServicesAvailable(contextMock) } throws SecurityException()

        tokenProvider.getCurrentToken { }

        assertReported(reason = "token_fetch_failed", detail = "play_services_check_failed")
        assertCalledNever { mockTokenSource.fetchToken() }
    }

    @Test
    fun getCurrentToken_givenFirebaseNotInitialized_expectFirebaseNotConfiguredReported() {
        every { mockGoogleApiAvailability.isGooglePlayServicesAvailable(contextMock) } returns ConnectionResult.SUCCESS
        every { mockTokenSource.fetchToken() } throws IllegalStateException(
            "Default FirebaseApp is not initialized in this process io.customer.example. Make sure to call FirebaseApp.initializeApp(Context) first."
        )

        tokenProvider.getCurrentToken { }

        assertReported(reason = "firebase_not_configured", detail = "firebase_not_initialized")
    }

    @Test
    fun getCurrentToken_givenFcmAuthError_expectAuthFailedReportedWithLowercaseCode() {
        givenTokenFetchFails(ExecutionException(IOException("AUTHENTICATION_FAILED")))

        tokenProvider.getCurrentToken { }

        assertReported(reason = "fcm_auth_failed", detail = "authentication_failed")
        scheduledRetries.shouldBeEmpty()
    }

    @Test
    fun getCurrentToken_givenUnmappedFcmCode_expectGenericReasonWithCodeAsDetail() {
        givenTokenFetchFails(IOException("PHONE_REGISTRATION_ERROR"))

        tokenProvider.getCurrentToken { }

        assertReported(reason = "token_fetch_failed", detail = "phone_registration_error")
    }

    @Test
    fun getCurrentToken_givenTransientError_expectRetryScheduledAndNothingReported() {
        givenTokenFetchFails(IOException("SERVICE_NOT_AVAILABLE"))
        var completions = 0

        tokenProvider.getCurrentToken { completions++ }

        scheduledRetries.map { it.first } shouldBeEqualTo listOf(30_000L)
        assertCalledNever { mockEventBus.publish(any()) }
        completions shouldBeEqualTo 0
    }

    @Test
    fun getCurrentToken_givenTransientErrorOutlastsRetries_expectReportedOnce() {
        givenTokenFetchFails(IOException("SERVICE_NOT_AVAILABLE"))
        var result: DeviceToken? = DeviceToken("unset", DeviceTokenType.TOKEN)

        tokenProvider.getCurrentToken { result = it }
        repeat(3) { runScheduledRetry() }

        scheduledRetries.map { it.first } shouldBeEqualTo listOf(30_000L, 60_000L, 120_000L)
        assertReported(reason = "service_unavailable", detail = "service_not_available")
        result shouldBeEqualTo null
    }

    @Test
    fun getCurrentToken_givenFcmServerErrorWrappedByRegister_expectRetriedAsTransient() {
        // How FirebaseMessaging.blockingRegister wraps a GmsRpc server error, in token and FID mode
        givenTokenFetchFails(IOException("FCM Registration failed!", ExecutionException(IOException("INTERNAL_SERVER_ERROR"))))

        tokenProvider.getCurrentToken { }

        scheduledRetries shouldHaveSize 1
        assertCalledNever { mockEventBus.publish(any()) }
    }

    @Test
    fun getCurrentToken_givenCamelCaseInternalServerError_expectRetriedAsTransient() {
        givenTokenFetchFails(IOException("InternalServerError"))

        tokenProvider.getCurrentToken { }
        repeat(3) { runScheduledRetry() }

        scheduledRetries.map { it.first } shouldBeEqualTo listOf(30_000L, 60_000L, 120_000L)
        assertReported(reason = "service_unavailable", detail = "internal_server_error")
    }

    @Test
    fun getCurrentToken_givenTokenRegisteredDuringRetries_expectPendingRetryDroppedAndNothingReported() {
        givenTokenFetchFails(IOException("SERVICE_NOT_AVAILABLE"))
        var completions = 0

        tokenProvider.getCurrentToken { completions++ }
        publishTokenRegistered()
        runScheduledRetry()

        scheduledRetries shouldHaveSize 1
        verify(exactly = 1) { mockTokenSource.fetchToken() }
        assertCalledNever { mockEventBus.publish(any()) }
        completions shouldBeEqualTo 1
    }

    @Test
    fun getCurrentToken_givenRepeatedInitAndSecondFetchRegisters_expectFirstFetchRetryDroppedAndNothingReported() {
        every { mockGoogleApiAvailability.isGooglePlayServicesAvailable(contextMock) } returns ConnectionResult.SUCCESS
        val token = DeviceToken("fcm-token", DeviceTokenType.TOKEN)
        every { mockTokenSource.fetchToken() } returnsMany listOf(
            failingTask(IOException("SERVICE_NOT_AVAILABLE")),
            successfulTask(token)
        )
        var secondResult: DeviceToken? = null

        tokenProvider.getCurrentToken { }
        tokenProvider.getCurrentToken { secondResult = it }
        // The module registers the second fetch's token
        publishTokenRegistered()
        runScheduledRetry()

        secondResult shouldBeEqualTo token
        scheduledRetries shouldHaveSize 1
        verify(exactly = 2) { mockTokenSource.fetchToken() }
        assertCalledNever { mockEventBus.publish(any()) }
    }

    @Test
    fun getCurrentToken_givenTokenRegisteredBeforeFetchFails_expectNothingReported() {
        every { mockGoogleApiAvailability.isGooglePlayServicesAvailable(contextMock) } returns ConnectionResult.SUCCESS
        val task = failingTask(IOException("AUTHENTICATION_FAILED"))
        val listener = slot<OnCompleteListener<DeviceToken>>()
        // Holds the failure until the token has registered
        every { task.addOnCompleteListener(capture(listener)) } returns task
        every { mockTokenSource.fetchToken() } returns task
        var result: DeviceToken? = DeviceToken("unset", DeviceTokenType.TOKEN)

        tokenProvider.getCurrentToken { result = it }
        publishTokenRegistered()
        listener.captured.onComplete(task)

        assertCalledNever { mockEventBus.publish(any()) }
        result shouldBeEqualTo null
    }

    @Test
    fun getCurrentToken_givenTransientErrorThenToken_expectTokenAndNothingReported() {
        every { mockGoogleApiAvailability.isGooglePlayServicesAvailable(contextMock) } returns ConnectionResult.SUCCESS
        val token = DeviceToken("fcm-token", DeviceTokenType.TOKEN)
        every { mockTokenSource.fetchToken() } returnsMany listOf(
            failingTask(IOException("SERVICE_NOT_AVAILABLE")),
            successfulTask(token)
        )
        var result: DeviceToken? = null

        tokenProvider.getCurrentToken { result = it }
        runScheduledRetry()

        result shouldBeEqualTo token
        assertCalledNever { mockEventBus.publish(any()) }
    }

    @Test
    fun getCurrentToken_givenInstallationsBadConfig_expectFirebaseBadConfigReported() {
        // Mocked: its constructor needs android.text.TextUtils
        val installationsError = mockk<FirebaseInstallationsException>(relaxed = true) {
            every { status } returns FirebaseInstallationsException.Status.BAD_CONFIG
        }
        givenTokenFetchFails(IOException("installations failed", installationsError))

        tokenProvider.getCurrentToken { }

        assertReported(reason = "firebase_bad_config", detail = "fis_bad_config")
    }

    @Test
    fun getCurrentToken_givenFreeTextError_expectGenericReasonWithEmptyDetail() {
        givenTokenFetchFails(IOException("connection reset by peer"))

        tokenProvider.getCurrentToken { }

        assertReported(reason = "token_fetch_failed", detail = "")
    }

    @Test
    fun getCurrentToken_givenTokenFetched_expectNoFailureReported() {
        every { mockGoogleApiAvailability.isGooglePlayServicesAvailable(contextMock) } returns ConnectionResult.SUCCESS
        val task = mockk<Task<DeviceToken>>(relaxed = true)
        val taskSlot = slot<OnCompleteListener<DeviceToken>>()
        every { task.isSuccessful } returns true
        every { task.result } returns DeviceToken("fcm-token", DeviceTokenType.TOKEN)
        every { mockTokenSource.fetchToken() } returns task
        every { task.addOnCompleteListener(capture(taskSlot)) } answers {
            taskSlot.captured.onComplete(task)
            task
        }

        tokenProvider.getCurrentToken { }

        assertCalledNever { mockEventBus.publish(any()) }
    }

    @Test
    fun test_getCurrentToken_givenPlayServicesAvailable_logSuccess() {
        every { mockGoogleApiAvailability.isGooglePlayServicesAvailable(contextMock) } returns ConnectionResult.SUCCESS

        tokenProvider.getCurrentToken { }

        assertCalledOnce {
            mockPushLogger.logGooglePlayServicesAvailable()
        }
    }

    @Test
    fun test_getCurrentToken_givenPlayServicesUnavailable_logUnavailable() {
        every { mockGoogleApiAvailability.isGooglePlayServicesAvailable(contextMock) } returns ConnectionResult.API_UNAVAILABLE

        tokenProvider.getCurrentToken { }

        assertCalledOnce {
            mockPushLogger.logGooglePlayServicesUnavailable(ConnectionResult.API_UNAVAILABLE)
        }
        assertCalledNever { mockTokenSource.fetchToken() }
    }

    @Test
    fun test_getCurrentToken_givenPlayServicesCheckThrows_logUnavailable() {
        val illegalArgumentException = IllegalArgumentException()
        every { mockGoogleApiAvailability.isGooglePlayServicesAvailable(contextMock) } throws illegalArgumentException

        tokenProvider.getCurrentToken { }

        assertCalledOnce {
            mockPushLogger.logGooglePlayServicesAvailabilityCheckFailed(illegalArgumentException)
        }
    }

    @Test
    fun test_getCurrentToken_givenObtainingTokenSuccessful() {
        every { mockGoogleApiAvailability.isGooglePlayServicesAvailable(contextMock) } returns ConnectionResult.SUCCESS

        val token = DeviceToken("fcm-token", DeviceTokenType.TOKEN)
        val task = mockk<Task<DeviceToken>>(relaxed = true)
        val taskSlot = slot<OnCompleteListener<DeviceToken>>()
        every { task.isSuccessful } returns true
        every { task.result } returns token
        every { mockTokenSource.fetchToken() } returns task
        every { task.addOnCompleteListener(capture(taskSlot)) } returns task

        var result: DeviceToken? = null
        tokenProvider.getCurrentToken { result = it }
        taskSlot.captured.onComplete(task)

        assertCalledOnce { mockPushLogger.obtainingTokenStarted() }
        assertCalledOnce { mockPushLogger.obtainingTokenSuccess("fcm-token") }
        result shouldBeEqualTo token
    }

    @Test
    fun test_getCurrentToken_givenObtainingTokenNotSuccessful() {
        every { mockGoogleApiAvailability.isGooglePlayServicesAvailable(contextMock) } returns ConnectionResult.SUCCESS

        val task = mockk<Task<DeviceToken>>(relaxed = true)
        val exception = IllegalStateException()
        val taskSlot = slot<OnCompleteListener<DeviceToken>>()
        every { task.isSuccessful } returns false
        every { task.exception } returns exception
        every { mockTokenSource.fetchToken() } returns task
        every { task.addOnCompleteListener(capture(taskSlot)) } returns task

        var result: DeviceToken? = null
        tokenProvider.getCurrentToken { result = it }
        taskSlot.captured.onComplete(task)

        assertCalledOnce { mockPushLogger.obtainingTokenStarted() }
        assertCalledOnce { mockPushLogger.obtainingTokenFailed(exception) }
        result shouldBeEqualTo null
    }

    @Test
    fun test_getCurrentToken_givenObtainingTokenThrows() {
        every { mockGoogleApiAvailability.isGooglePlayServicesAvailable(contextMock) } returns ConnectionResult.SUCCESS

        val exception = IllegalStateException()
        every { mockTokenSource.fetchToken() } throws exception

        var result: DeviceToken? = null
        tokenProvider.getCurrentToken { result = it }

        assertCalledOnce { mockPushLogger.obtainingTokenStarted() }
        assertCalledOnce { mockPushLogger.obtainingTokenFailed(exception) }
        result shouldBeEqualTo null
    }
}
