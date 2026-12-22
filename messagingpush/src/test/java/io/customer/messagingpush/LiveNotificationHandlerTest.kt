@file:OptIn(InternalCustomerIOApi::class)

package io.customer.messagingpush

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.os.Bundle
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import io.customer.base.internal.InternalCustomerIOApi
import io.customer.commontest.config.TestConfig
import io.customer.commontest.extensions.assertCalledNever
import io.customer.commontest.extensions.attachToSDKComponent
import io.customer.messagingpush.data.communication.CustomerIOLiveNotificationsCallback
import io.customer.messagingpush.di.liveNotificationStore
import io.customer.messagingpush.livenotification.LiveNotificationAsset
import io.customer.messagingpush.livenotification.LiveNotificationBranding
import io.customer.messagingpush.livenotification.LiveNotificationDismissReceiver
import io.customer.messagingpush.livenotification.LiveNotificationType
import io.customer.messagingpush.livenotification.template.TemplateRegistry
import io.customer.messagingpush.testutils.core.IntegrationTest
import io.customer.sdk.core.di.SDKComponent
import io.customer.sdk.core.util.Clock
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import org.amshove.kluent.shouldBeEqualTo
import org.amshove.kluent.shouldBeNull
import org.amshove.kluent.shouldNotBeNull
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

/**
 * Tests for [LiveNotificationHandler] focused on envelope parsing and dispatch:
 *
 * - top-level wire keys (`cioInstanceId`, `event`, `notification_type`, `timestamp`)
 *   are read from the [Bundle];
 * - template fields arrive flattened at the envelope top level or nested under
 *   a `payload` object;
 * - missing `cioInstanceId`, `event`, or unknown `notification_type` are dropped
 *   without posting a notification;
 * - `event = "end"` posts the final state and leaves it visible for the user to dismiss.
 *
 * The actual rendered notification is opaque to these tests — that's covered by
 * the per-template render tests. Here we only assert the dispatch contract.
 */
@RunWith(RobolectricTestRunner::class)
internal class LiveNotificationHandlerTest : IntegrationTest() {

    private val notificationManager: NotificationManager = mockk(relaxed = true)
    private val channelId = "live-notifications"

    override fun setup(testConfig: TestConfig) {
        super.setup(testConfig)
        // Live notifications are opt-in; enable all built-in types so the dispatch tests run.
        ModuleMessagingPushFCM(
            MessagingPushModuleConfig.Builder().enableLiveNotificationTypes(
                LiveNotificationType.SEGMENTS,
                LiveNotificationType.COUNTDOWN_TIMER
            ).build()
        ).attachToSDKComponent()
    }

    private fun newBundle(
        activityId: String? = "live-act-1",
        event: String? = "start",
        activityType: String? = TemplateRegistry.SEGMENTS,
        // Minimal renderable content: Segments treats `status` as required and CountdownTimer
        // treats `title` as required, so supplying both means envelope/ordering tests post a
        // notification for either template rather than being dropped by the "no usable content"
        // guard (which is exercised separately).
        data: JSONObject = JSONObject().apply {
            put("status", "Status")
            put("title", "Status")
        },
        timestamp: Long? = null,
        expiresAt: Long? = null
    ): Bundle {
        val bundle = Bundle()
        if (activityId != null) bundle.putString(LiveNotificationHandler.CIO_INSTANCE_ID_KEY, activityId)
        if (event != null) bundle.putString(LiveNotificationHandler.EVENT_KEY, event)
        if (activityType != null) bundle.putString(LiveNotificationHandler.NOTIFICATION_TYPE_KEY, activityType)
        if (timestamp != null) bundle.putString(LiveNotificationHandler.TIMESTAMP_KEY, timestamp.toString())
        if (expiresAt != null) bundle.putString(LiveNotificationHandler.CIO_EXPIRES_AT_KEY, expiresAt.toString())
        // Template fields ride flattened at the top level, as the backend delivers them.
        for (key in data.keys()) bundle.putString(key, data.get(key).toString())
        return bundle
    }

    private fun handlerFor(bundle: Bundle): LiveNotificationHandler = LiveNotificationHandler(bundle)

    private fun invoke(
        handler: LiveNotificationHandler,
        bypassOrderGuard: Boolean = false,
        isSuperseded: () -> Boolean = { false },
        manager: NotificationManager = notificationManager
    ) {
        // As CustomerIOPushNotificationHandler does when a push arrives.
        if (!bypassOrderGuard) handler.recordServerExpiry()
        handler.handle(
            context = contextMock,
            deliveryId = "delivery-id-1",
            deliveryToken = "delivery-token-1",
            smallIcon = 0,
            tintColor = null,
            channelId = channelId,
            notificationManager = manager,
            bypassOrderGuard = bypassOrderGuard,
            isSuperseded = isSuperseded
        )
    }

    // --- Envelope keys are exactly as documented ---

    @Test
    fun envelopeKeys_areTheCrossPlatformSpecKeys() {
        // Lock the wire-format constants so any future rename surfaces here.
        // Failure to update both the SDK and CIO backend would silently break live notifications.
        LiveNotificationHandler.CIO_INSTANCE_ID_KEY shouldBeEqualTo "cioInstanceId"
        LiveNotificationHandler.EVENT_KEY shouldBeEqualTo "event"
        LiveNotificationHandler.NOTIFICATION_TYPE_KEY shouldBeEqualTo "notification_type"
        LiveNotificationHandler.TIMESTAMP_KEY shouldBeEqualTo "timestamp"
        LiveNotificationHandler.CIO_EXPIRES_AT_KEY shouldBeEqualTo "cioExpiresAt"
    }

    // --- Happy-path dispatch ---

    @Test
    fun handle_givenBothTemplates_postsNotificationForEach() {
        val templates = listOf(
            TemplateRegistry.SEGMENTS,
            TemplateRegistry.COUNTDOWN_TIMER
        )
        for (activityType in templates) {
            invoke(handlerFor(newBundle(activityType = activityType)))
        }

        verify(exactly = templates.size) {
            notificationManager.notify(any<String>(), any<Int>(), any<Notification>())
        }
    }

    @Test
    fun handle_postsNotificationKeyedByActivityIdHash() {
        val activityId = "live-activity-id-xyz"
        val expectedNotifId = activityId.hashCode() and 0x7FFFFFFF
        val data = JSONObject().apply {
            put("status", "Out for delivery")
            put("substatus", "For User")
            put("segmentsTotal", 4)
            put("segmentsComplete", 2)
        }
        val bundle = newBundle(activityId = activityId, data = data)

        invoke(handlerFor(bundle))

        verify(exactly = 1) {
            notificationManager.notify(activityId, expectedNotifId, any<Notification>())
        }
    }

    @Test
    fun handle_givenUpdateEvent_postsNotificationInPlace() {
        // A server-pushed `update` re-renders the activity (same id) rather than being dropped.
        // It is NOT reported as a lifecycle event — the backend initiated it, so it already knows.
        val activityId = "live-activity-update"
        val expectedNotifId = activityId.hashCode() and 0x7FFFFFFF
        val bundle = newBundle(activityId = activityId, event = "update")

        invoke(handlerFor(bundle))

        verify(exactly = 1) {
            notificationManager.notify(activityId, expectedNotifId, any<Notification>())
        }
    }

    @Test
    fun handle_givenTemplateFieldsNestedUnderPayload_unwrapsAndPosts() {
        // Backend delivers template fields nested under a `payload` object (JSON string),
        // not flattened. The handler must unwrap them so the template renders.
        val activityId = "payload-nested"
        val expectedNotifId = activityId.hashCode() and 0x7FFFFFFF
        val bundle = newBundle(activityId = activityId, data = JSONObject()).apply {
            putString(
                LiveNotificationHandler.PAYLOAD_KEY,
                JSONObject().apply {
                    put("status", "preparing")
                    put("substatus", "order abc-123")
                    put("segmentsTotal", 4)
                    put("segmentsComplete", 1)
                }.toString()
            )
        }

        invoke(handlerFor(bundle))

        verify(exactly = 1) {
            notificationManager.notify(activityId, expectedNotifId, any<Notification>())
        }
    }

    @Test
    fun handle_givenTemplateFieldNamedTitle_isNotStrippedAsReservedKey() {
        // Regression: "title" is a CountdownTimer template field and must reach the
        // template, not be treated as the standard-push reserved key and dropped.
        val posted = slot<Notification>()
        every { notificationManager.notify(any<String>(), any<Int>(), capture(posted)) } returns Unit

        val data = JSONObject().apply {
            put("title", "Flash Sale")
            // Epoch SECONDS on the wire (60s ahead), not millis.
            put("endTime", System.currentTimeMillis() / 1000 + 60L)
            put("statusMessage", "Sale starts in")
        }
        invoke(handlerFor(newBundle(activityType = TemplateRegistry.COUNTDOWN_TIMER, data = data)))

        posted.captured.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() shouldBeEqualTo "Flash Sale"
    }

    @Test
    fun handle_givenNestedJsonFieldAsString_parsesAndPosts() {
        // Nested objects can arrive as JSON strings in FCM data; the handler parses them into
        // JSON containers. The 2 built-in templates read only flat fields, so a stray nested
        // object is simply ignored — but parsing it must not break rendering.
        val data = JSONObject().apply {
            put("status", "On the way")
            put("segmentsTotal", 3)
            put("segmentsComplete", 1)
            put("extra", JSONObject().put("ignored", "value"))
        }
        val bundle = newBundle(activityType = TemplateRegistry.SEGMENTS, data = data)

        invoke(handlerFor(bundle))

        verify(exactly = 1) {
            notificationManager.notify(any<String>(), any<Int>(), any<Notification>())
        }
    }

    // --- Branding (small icon + large-icon logo) ---

    @Test
    fun handle_givenBrandingLogo_rendersLogoAsLargeIcon() {
        // Segments is branding-only (sets no largeIcon of its own), so the handler fills the
        // color large-icon slot from branding.logo — a strongly-typed LiveNotificationAsset.
        attachBranding(
            LiveNotificationBranding(
                companyName = "Acme",
                accentColor = 0xFF00FF00.toInt(),
                logo = LiveNotificationAsset.Bytes(byteArrayOf(1, 2, 3, 4))
            )
        )
        val posted = slot<Notification>()
        every { notificationManager.notify(any<String>(), any<Int>(), capture(posted)) } returns Unit

        invoke(handlerFor(newBundle()))

        posted.captured.getLargeIcon().shouldNotBeNull()
    }

    @Test
    fun handle_givenBrandingSmallIcon_overridesFallback() {
        // invoke() passes fallback smallIcon = 0; branding.smallIcon must override it.
        val brandedSmallIcon = android.R.drawable.ic_dialog_info
        attachBranding(
            LiveNotificationBranding(
                companyName = "Acme",
                accentColor = 0xFF00FF00.toInt(),
                smallIcon = brandedSmallIcon
            )
        )
        val posted = slot<Notification>()
        every { notificationManager.notify(any<String>(), any<Int>(), capture(posted)) } returns Unit

        invoke(handlerFor(newBundle()))

        // The legacy int `icon` field mirrors the resId passed to setSmallIcon.
        @Suppress("DEPRECATION")
        posted.captured.icon shouldBeEqualTo brandedSmallIcon
    }

    private fun attachBranding(branding: LiveNotificationBranding) {
        ModuleMessagingPushFCM(
            MessagingPushModuleConfig.Builder()
                .enableLiveNotificationTypes(
                    LiveNotificationType.SEGMENTS,
                    LiveNotificationType.COUNTDOWN_TIMER
                )
                .setLiveNotificationBranding(branding)
                .build()
        ).attachToSDKComponent()
    }

    // --- Missing required fields short-circuit ---

    // --- Superseded-by-reset guard (logout during a slow render) ---

    @Test
    fun handle_givenSupersededByReset_dropsRenderWithoutNotifyingOrStoring() {
        // A logout can land while the branding logo downloads or the app renderer runs. When it
        // does, the render must be dropped after that work completes: it must not post the
        // notification, nor write the activity type OR the timestamp high-water mark back into
        // the store the reset just cleared.
        val activityId = "live-act-1"

        invoke(
            handlerFor(newBundle(activityId = activityId, timestamp = 100L)),
            bypassOrderGuard = true,
            isSuperseded = { true }
        )

        assertCalledNever {
            notificationManager.notify(any<String>(), any<Int>(), any<Notification>())
        }
        SDKComponent.liveNotificationStore.activityType(activityId).shouldBeNull()
        SDKComponent.liveNotificationStore.lastTimestamp(activityId).shouldBeNull()
    }

    @Test
    fun handle_givenResetWhileBuildingTheNotification_dropsRenderWithoutNotifyingOrStoring() {
        // The logout lands after the check that follows the render work, while the notification
        // is being built. Posting would bring back the previous user's notification.
        val activityId = "live-act-1"
        var resetLanded = false

        invoke(
            handlerFor(newBundle(activityId = activityId, timestamp = 100L)),
            isSuperseded = { resetLanded.also { resetLanded = true } }
        )

        assertCalledNever {
            notificationManager.notify(any<String>(), any<Int>(), any<Notification>())
        }
        SDKComponent.liveNotificationStore.activityType(activityId).shouldBeNull()
        SDKComponent.liveNotificationStore.lastTimestamp(activityId).shouldBeNull()
    }

    @Test
    fun handle_givenNotSuperseded_postsAndStoresActivityType() {
        // The complement of the guard above: a render that is still current posts and writes back.
        val activityId = "live-act-1"

        invoke(
            handlerFor(newBundle(activityId = activityId, timestamp = 100L)),
            bypassOrderGuard = true,
            isSuperseded = { false }
        )

        verify {
            notificationManager.notify(activityId, any<Int>(), any<Notification>())
        }
        SDKComponent.liveNotificationStore.activityType(activityId).shouldNotBeNull()
        SDKComponent.liveNotificationStore.lastTimestamp(activityId) shouldBeEqualTo 100L
    }

    @Test
    fun handle_givenMissingActivityId_returnsEarlyWithoutNotifying() {
        invoke(handlerFor(newBundle(activityId = null)))

        assertCalledNever {
            notificationManager.notify(any<String>(), any<Int>(), any<Notification>())
        }
    }

    @Test
    fun handle_givenMissingEvent_dropsAndDoesNotNotify() {
        // event is required — there is no implicit "update" default.
        invoke(handlerFor(newBundle(event = null)))

        assertCalledNever {
            notificationManager.notify(any<String>(), any<Int>(), any<Notification>())
        }
    }

    @Test
    fun handle_givenStartWithNoContentFields_doesNotPostEmptyNotification() {
        // Enabled type + valid envelope, but the template fields never arrived (e.g. content
        // wasn't flattened). The template can't render anything meaningful, so we must NOT post
        // a blank notification.
        val bundle = newBundle(
            activityId = "no-content",
            event = "start",
            activityType = TemplateRegistry.SEGMENTS,
            data = JSONObject()
        )

        invoke(handlerFor(bundle))

        assertCalledNever {
            notificationManager.notify(any<String>(), any<Int>(), any<Notification>())
        }
    }

    @Test
    fun handle_givenMissingActivityType_dropsAndDoesNotNotify() {
        invoke(handlerFor(newBundle(activityType = null)))

        assertCalledNever {
            notificationManager.notify(any<String>(), any<Int>(), any<Notification>())
        }
    }

    @Test
    fun handle_givenUnknownActivityType_dropsAndDoesNotNotify() {
        invoke(handlerFor(newBundle(activityType = "io.customer.livenotifications.bogus")))

        assertCalledNever {
            notificationManager.notify(any<String>(), any<Int>(), any<Notification>())
        }
    }

    @Test
    fun handle_givenBareTemplateNameWithoutSpecPrefix_dropsAndDoesNotNotify() {
        // The cross-platform spec requires the `io.customer.livenotifications.` prefix.
        // Bare names like "segments" must be rejected to stay aligned with iOS.
        invoke(handlerFor(newBundle(activityType = "segments")))

        assertCalledNever {
            notificationManager.notify(any<String>(), any<Int>(), any<Notification>())
        }
    }

    // --- End event: final state stays posted and dismissible ---

    @Test
    fun handle_givenEventEnd_postsEndStateAndLeavesVisible() {
        val activityId = "ending-activity"
        val expectedNotifId = activityId.hashCode() and 0x7FFFFFFF
        invoke(handlerFor(newBundle(activityId = activityId, event = "start")))
        val bundle = newBundle(activityId = activityId, event = "end")

        invoke(handlerFor(bundle))

        // The start and the end-state are posted, and the end-state must REMAIN visible for the user to swipe away — the SDK
        // never auto-removes an ended activity (matching iOS, which leaves it on screen).
        verify(exactly = 2) {
            notificationManager.notify(activityId, expectedNotifId, any<Notification>())
        }
        assertCalledNever {
            notificationManager.cancel(activityId, expectedNotifId)
        }
    }

    @Test
    fun handle_givenEventEnd_postsUserDismissibleNotification() {
        val activityId = "ending-dismissible"
        val posted = slot<Notification>()
        every { notificationManager.notify(any<String>(), any<Int>(), capture(posted)) } returns Unit
        invoke(handlerFor(newBundle(activityId = activityId, event = "start")))
        val bundle = newBundle(activityId = activityId, event = "end")

        invoke(handlerFor(bundle))

        // Non-ongoing so a swipe removes it; auto-cancel so a tap clears it.
        (posted.captured.flags and Notification.FLAG_ONGOING_EVENT) shouldBeEqualTo 0
        (posted.captured.flags and Notification.FLAG_AUTO_CANCEL) shouldBeEqualTo Notification.FLAG_AUTO_CANCEL
    }

    @Test
    fun handle_givenEndWithNoRenderableContent_cancelsNotification() {
        // An `end` whose final state can't render (empty template fields) has no end-state
        // to show, so the prior (ongoing) notification is cancelled rather than left stuck.
        val activityId = "empty-end"
        val expectedNotifId = activityId.hashCode() and 0x7FFFFFFF
        invoke(handlerFor(newBundle(activityId = activityId, event = "start")))

        invoke(handlerFor(newBundle(activityId = activityId, event = "end", data = JSONObject())))

        verify(exactly = 1) { notificationManager.cancel(activityId, expectedNotifId) }
        // Only the start posted.
        verify(exactly = 1) {
            notificationManager.notify(any<String>(), any<Int>(), any<Notification>())
        }
    }

    @Test
    fun handle_givenEventEnd_attachesNoDeleteIntent() {
        // A terminal end-state must not carry the dismiss intent, or swiping it would
        // report a second `end` (duplicate) after the activity already ended.
        val posted = slot<Notification>()
        every { notificationManager.notify(any<String>(), any<Int>(), capture(posted)) } returns Unit

        invoke(handlerFor(newBundle(activityId = "end-no-delete", event = "start")))
        invoke(handlerFor(newBundle(activityId = "end-no-delete", event = "end")))

        posted.captured.deleteIntent.shouldBeNull()
    }

    @Test
    fun handle_givenInProgressEvent_attachesDeleteIntent() {
        // Start/update keep the dismiss intent so a user-swipe reports `end`.
        val posted = slot<Notification>()
        every { notificationManager.notify(any<String>(), any<Int>(), capture(posted)) } returns Unit

        invoke(handlerFor(newBundle(activityId = "start-with-delete", event = "start")))

        posted.captured.deleteIntent.shouldNotBeNull()
    }

    @Test
    fun handle_givenEventStart_doesNotCancel() {
        val activityId = "starting-activity"
        val expectedNotifId = activityId.hashCode() and 0x7FFFFFFF
        val bundle = newBundle(activityId = activityId, event = "start")

        invoke(handlerFor(bundle))

        verify(exactly = 1) {
            notificationManager.notify(activityId, expectedNotifId, any<Notification>())
        }
        assertCalledNever {
            notificationManager.cancel(activityId, expectedNotifId)
        }
    }

    // --- Out-of-order / duplicate guard ---

    @Test
    fun handle_givenOlderTimestamp_dropsTheStalePush() {
        val activityId = "ooo-activity"

        invoke(handlerFor(newBundle(activityId = activityId, event = "update", timestamp = 100L)))
        // Arrives late and is older than what was already rendered: must be dropped.
        invoke(handlerFor(newBundle(activityId = activityId, event = "update", timestamp = 50L)))

        verify(exactly = 1) {
            notificationManager.notify(activityId, any<Int>(), any<Notification>())
        }
    }

    @Test
    fun handle_givenLocalBypass_rendersDespiteNonAdvancingTimestamp() {
        // Local renders are host-ordered and bypass the guard, so two updates within
        // the same wall-clock second (same epoch-second timestamp) both post, instead
        // of the second being dropped as a duplicate.
        val activityId = "local-bypass"

        invoke(handlerFor(newBundle(activityId = activityId, event = "update", timestamp = 100L)), bypassOrderGuard = true)
        invoke(handlerFor(newBundle(activityId = activityId, event = "update", timestamp = 100L)), bypassOrderGuard = true)

        verify(exactly = 2) {
            notificationManager.notify(activityId, any<Int>(), any<Notification>())
        }
    }

    @Test
    fun handle_givenNewerTimestamp_rendersBoth() {
        val activityId = "in-order-activity"

        invoke(handlerFor(newBundle(activityId = activityId, event = "update", timestamp = 100L)))
        invoke(handlerFor(newBundle(activityId = activityId, event = "update", timestamp = 200L)))

        verify(exactly = 2) {
            notificationManager.notify(activityId, any<Int>(), any<Notification>())
        }
    }

    @Test
    fun handle_givenStaleEndTimestamp_stillRendersEndState() {
        // `end` is terminal and bypasses the out-of-order guard, so it still renders its
        // final state even if its timestamp is not newer than the last update.
        val activityId = "stale-end"

        invoke(handlerFor(newBundle(activityId = activityId, event = "update", timestamp = 100L)))
        invoke(handlerFor(newBundle(activityId = activityId, event = "end", timestamp = 50L)))

        // Both the update and the stale end post (2 notifies); the SDK never cancels on end.
        verify(exactly = 2) {
            notificationManager.notify(activityId, any<Int>(), any<Notification>())
        }
    }

    @Test
    fun handle_givenStaleUpdateAfterEnd_isDropped() {
        // `end` records its timestamp as the high-water mark (not cleared), so a delayed
        // older update arriving after `end` is dropped rather than resurrecting it.
        val activityId = "update-after-end"

        invoke(handlerFor(newBundle(activityId = activityId, event = "update", timestamp = 100L)))
        invoke(handlerFor(newBundle(activityId = activityId, event = "end", timestamp = 200L)))
        invoke(handlerFor(newBundle(activityId = activityId, event = "update", timestamp = 150L)))

        // Only the first update and the end posted; the stale 150 update was dropped.
        verify(exactly = 2) {
            notificationManager.notify(activityId, any<Int>(), any<Notification>())
        }
    }

    @Test
    fun handle_givenStaleEndThenStaleUpdate_doesNotResurrect() {
        // A stale, out-of-order `end` (lower timestamp) bypasses the guard to cancel, but
        // must NOT lower the high-water mark; otherwise a later stale update could slip
        // through and resurrect the cancelled activity.
        val activityId = "stale-end-then-update"

        invoke(handlerFor(newBundle(activityId = activityId, event = "update", timestamp = 100L)))
        invoke(handlerFor(newBundle(activityId = activityId, event = "end", timestamp = 50L)))
        invoke(handlerFor(newBundle(activityId = activityId, event = "update", timestamp = 75L)))

        // Mark stays at 100, so the 75 update is dropped: only the first update and the end posted.
        verify(exactly = 2) {
            notificationManager.notify(activityId, any<Int>(), any<Notification>())
        }
    }

    @Test
    fun handle_givenSameSecondTimestamp_isNotDropped() {
        // Services emits whole-second timestamps, so an in-order start+update can share a
        // second. The guard rejects only strictly-older pushes, so the same-second update
        // must still render.
        val activityId = "same-second"

        invoke(handlerFor(newBundle(activityId = activityId, event = "start", timestamp = 100L)))
        invoke(handlerFor(newBundle(activityId = activityId, event = "update", timestamp = 100L)))

        verify(exactly = 2) {
            notificationManager.notify(activityId, any<Int>(), any<Notification>())
        }
    }

    @Test
    fun handle_afterEnded_dropsDelayedStart() {
        // Ended is terminal per id: a delayed/duplicate start arriving after end (any
        // timestamp) is stale and dropped — there is no same-id revive.
        val activityId = "ended-then-start"

        invoke(handlerFor(newBundle(activityId = activityId, event = "update", timestamp = 100L)))
        invoke(handlerFor(newBundle(activityId = activityId, event = "end", timestamp = 100L)))
        invoke(handlerFor(newBundle(activityId = activityId, event = "start", timestamp = 500L)))

        // Only the update and the end posted; the post-end start was dropped.
        verify(exactly = 2) {
            notificationManager.notify(activityId, any<Int>(), any<Notification>())
        }
    }

    @Test
    fun handle_givenLocalRender_advancesHighWaterMark() {
        // A local render bypasses rejection but must still advance the high-water mark,
        // so a later delayed remote push at an intermediate timestamp is dropped rather
        // than overwriting the newer local content.
        val activityId = "local-advances-mark"

        invoke(handlerFor(newBundle(activityId = activityId, event = "update", timestamp = 200L)), bypassOrderGuard = true)
        invoke(handlerFor(newBundle(activityId = activityId, event = "update", timestamp = 150L)))

        // The local update posted; the delayed remote 150 update was dropped.
        verify(exactly = 1) {
            notificationManager.notify(activityId, any<Int>(), any<Notification>())
        }
    }

    @Test
    fun handle_duplicateRemoteEnd_isDropped() {
        // Only the first `end` renders the terminal state; a later/duplicate remote end
        // is dropped (it must not re-post the notification).
        val activityId = "dup-end"

        invoke(handlerFor(newBundle(activityId = activityId, event = "update", timestamp = 100L)))
        invoke(handlerFor(newBundle(activityId = activityId, event = "end", timestamp = 100L)))
        invoke(handlerFor(newBundle(activityId = activityId, event = "end", timestamp = 200L)))

        // update + first end posted; the second end dropped.
        verify(exactly = 2) {
            notificationManager.notify(activityId, any<Int>(), any<Notification>())
        }
    }

    @Test
    fun handle_remoteEndAfterDismiss_doesNotRepost() {
        // The user swiped an in-progress notification: the dismiss receiver marked the id
        // ended (simulated here). A subsequent server `end` for the same id must be dropped
        // so it can't re-show the notification the user already cleared.
        val activityId = "dismissed-then-end"
        invoke(handlerFor(newBundle(activityId = activityId, event = "start", timestamp = 50L)))
        SDKComponent.liveNotificationStore.markEnded(activityId)

        invoke(handlerFor(newBundle(activityId = activityId, event = "end", timestamp = 100L)))

        // Only the start posted.
        verify(exactly = 1) {
            notificationManager.notify(activityId, any<Int>(), any<Notification>())
        }
    }

    // --- Expiry (`cioExpiresAt`) ---

    private fun nowSeconds(): Long = System.currentTimeMillis() / 1000

    /** The time the handler reads once [controlClock] is called. */
    private var clockMs = 0L

    private fun controlClock(startSeconds: Long) {
        clockMs = startSeconds * 1000
        SDKComponent.overrideDependency<Clock>(
            mockk {
                every { currentTimeMillis() } answers { clockMs }
                every { elapsedRealtime() } answers { clockMs }
            }
        )
    }

    private fun capturePosted(): io.mockk.CapturingSlot<Notification> {
        val posted = slot<Notification>()
        every { notificationManager.notify(any<String>(), any<Int>(), capture(posted)) } returns Unit
        return posted
    }

    // The lowest level with a timeout and the highest Robolectric runs on Java 17. API 36
    // (the promoted builder) needs Java 21, which neither this machine nor CI uses.
    @Test
    @Config(sdk = [26, 35])
    fun handle_givenExpiresAt_everyRenderTimesOutAtThatInstant() {
        val posted = mutableListOf<Notification>()
        every { notificationManager.notify(any<String>(), any<Int>(), capture(posted)) } returns Unit
        val start = nowSeconds()
        controlClock(start)

        for ((event, timestamp) in listOf("start" to 100L, "update" to 200L, "end" to 300L)) {
            invoke(handlerFor(newBundle(activityId = "expiring", event = event, timestamp = timestamp, expiresAt = start + 3600)))
            clockMs += 60_000
        }

        // Each render is a minute later, so its time left is a minute shorter.
        posted.map { it.timeoutAfter } shouldBeEqualTo listOf(3_600_000L, 3_540_000L, 3_480_000L)
    }

    @Test
    @Config(sdk = [26, 35])
    fun handle_givenLocalUpdateAfterServerExpiry_keepsTheTimeout() {
        // An app can update an activity the server also pushes to. The app's update carries no
        // expiry, and Android replaces the old timeout with whatever the new notification has.
        val activityId = "local-after-server"
        val posted = capturePosted()
        val start = nowSeconds()
        controlClock(start)
        invoke(handlerFor(newBundle(activityId = activityId, timestamp = 100L)), bypassOrderGuard = true)
        invoke(handlerFor(newBundle(activityId = activityId, event = "update", timestamp = 200L, expiresAt = start + 3600)))
        clockMs += 60_000

        invoke(handlerFor(newBundle(activityId = activityId, event = "update", timestamp = 300L)), bypassOrderGuard = true)

        posted.captured.timeoutAfter shouldBeEqualTo 3_540_000L
        // The dismiss receiver must still recognise the timeout, or it would report it as a swipe.
        Shadows.shadowOf(posted.captured.deleteIntent).savedIntent
            .getLongExtra(LiveNotificationDismissReceiver.EXTRA_EXPIRY_DEADLINE_ELAPSED_MS, -1) shouldBeEqualTo (start + 3600) * 1000
    }

    @Test
    @Config(sdk = [26, 35])
    fun handle_givenNoExpiresAt_setsNoTimeout() {
        val posted = capturePosted()

        invoke(handlerFor(newBundle(activityId = "no-expiry")))

        // 0 is the system's "never time out": an older services build keeps today's behavior.
        posted.captured.timeoutAfter shouldBeEqualTo 0L
    }

    @Test
    fun handle_givenLocalEndAfterServerExpiry_finalStateKeepsTheTimeoutAndClearsTheExpiry() {
        val activityId = "local-end-after-server"
        val posted = capturePosted()
        val start = nowSeconds()
        controlClock(start)
        invoke(handlerFor(newBundle(activityId = activityId, timestamp = 100L, expiresAt = start + 3600)))
        clockMs += 60_000
        // LiveNotificationManager.end marks it ended before queueing the final render.
        SDKComponent.liveNotificationStore.markEnded(activityId)

        invoke(handlerFor(newBundle(activityId = activityId, event = "end", timestamp = 200L)), bypassOrderGuard = true)

        posted.captured.timeoutAfter shouldBeEqualTo 3_540_000L
        SDKComponent.liveNotificationStore.expiresAt(activityId).shouldBeNull()
    }

    @Test
    fun handle_givenServerEnd_clearsTheExpiry() {
        val activityId = "server-end"
        val expiresAt = nowSeconds() + 3600
        invoke(handlerFor(newBundle(activityId = activityId, timestamp = 100L, expiresAt = expiresAt)))
        SDKComponent.liveNotificationStore.expiresAt(activityId) shouldBeEqualTo expiresAt

        invoke(handlerFor(newBundle(activityId = activityId, event = "end", timestamp = 200L, expiresAt = expiresAt)))

        SDKComponent.liveNotificationStore.expiresAt(activityId).shouldBeNull()
    }

    @Test
    fun handle_givenFirstExpiryArrivesLate_removesTheUntimedNotification() {
        // Started locally, so it was posted with no timeout, and the first push to carry the expiry
        // is already past it. Dropping only the push would leave the notification up for good.
        val activityId = "untimed-local-start"
        invoke(handlerFor(newBundle(activityId = activityId, timestamp = 100L)), bypassOrderGuard = true, manager = realNotificationManager)
        shownIds() shouldBeEqualTo listOf(activityId)

        invoke(
            handlerFor(newBundle(activityId = activityId, event = "update", timestamp = 200L, expiresAt = nowSeconds() - 1)),
            manager = realNotificationManager
        )
        shownIds() shouldBeEqualTo emptyList()

        invoke(
            handlerFor(newBundle(activityId = activityId, event = "update", timestamp = 300L)),
            bypassOrderGuard = true,
            manager = realNotificationManager
        )
        shownIds() shouldBeEqualTo emptyList()
    }

    @Test
    fun handle_givenFirstExpiryOnAnOutOfOrderPush_dropsItsContentButKeepsTheExpiry() {
        // A local update moved the activity past a delayed push. The push's content is stale, but
        // the expiry belongs to the activity, so it still counts.
        val activityId = "out-of-order-expiry"
        val posted = capturePosted()
        val start = nowSeconds()
        controlClock(start)
        invoke(handlerFor(newBundle(activityId = activityId, timestamp = 200L)), bypassOrderGuard = true)

        invoke(handlerFor(newBundle(activityId = activityId, event = "update", timestamp = 100L, expiresAt = start + 3600)))
        verify(exactly = 1) { notificationManager.notify(activityId, any<Int>(), any<Notification>()) }

        invoke(handlerFor(newBundle(activityId = activityId, event = "update", timestamp = 300L)), bypassOrderGuard = true)
        posted.captured.timeoutAfter shouldBeEqualTo 3_600_000L
    }

    @Test
    fun handle_givenPastExpiryOnAnOutOfOrderPush_removesTheNotification() {
        val activityId = "out-of-order-expired"
        invoke(handlerFor(newBundle(activityId = activityId, timestamp = 200L)), bypassOrderGuard = true, manager = realNotificationManager)
        shownIds() shouldBeEqualTo listOf(activityId)

        invoke(
            handlerFor(newBundle(activityId = activityId, event = "update", timestamp = 100L, expiresAt = nowSeconds() - 1)),
            manager = realNotificationManager
        )

        shownIds() shouldBeEqualTo emptyList()
    }

    @Test
    fun handle_givenLocalUpdatePastTheServersExpiry_removesTheNotification() {
        // Reachable where Android has no timeout (API 24 and 25), or before it has fired.
        val activityId = "local-past-expiry"
        val start = nowSeconds()
        controlClock(start)
        invoke(handlerFor(newBundle(activityId = activityId, timestamp = 100L, expiresAt = start + 3600)), manager = realNotificationManager)
        shownIds() shouldBeEqualTo listOf(activityId)
        clockMs = (start + 3600) * 1000

        invoke(
            handlerFor(newBundle(activityId = activityId, event = "update", timestamp = 200L)),
            bypassOrderGuard = true,
            manager = realNotificationManager
        )

        shownIds() shouldBeEqualTo emptyList()
    }

    @Test
    fun handle_givenServerEndLosesToALocalEnd_finalStateKeepsTheTimeout() {
        // The app ended the activity while a server end was queued: the manager has claimed the end,
        // the server end is dropped, and the local final render runs after it.
        val activityId = "both-end"
        val posted = capturePosted()
        val start = nowSeconds()
        controlClock(start)
        invoke(handlerFor(newBundle(activityId = activityId, timestamp = 100L, expiresAt = start + 3600)))
        SDKComponent.liveNotificationStore.markEnded(activityId)
        invoke(handlerFor(newBundle(activityId = activityId, event = "end", timestamp = 200L, expiresAt = start + 3600)))
        clockMs += 60_000

        invoke(handlerFor(newBundle(activityId = activityId, event = "end", timestamp = 300L)), bypassOrderGuard = true)

        posted.captured.timeoutAfter shouldBeEqualTo 3_540_000L
    }

    @Test
    fun handle_givenHostAttributeNamedLikeTheExpiry_setsNoTimeout() {
        // No server push has sent an expiry, so the host's own field must not become one.
        val posted = capturePosted()

        invoke(handlerFor(newBundle(activityId = "host-field", expiresAt = nowSeconds() + 3600)), bypassOrderGuard = true)

        posted.captured.timeoutAfter shouldBeEqualTo 0L
        SDKComponent.liveNotificationStore.expiresAt("host-field").shouldBeNull()
    }

    @Test
    @Config(sdk = [24, 25])
    fun handle_givenExpiresAtBelowApi26_stillPosts() {
        // Android has no notification timeout before API 26; the field must not stop the post.
        invoke(handlerFor(newBundle(activityId = "old-device", expiresAt = nowSeconds() + 3600)))

        verify(exactly = 1) {
            notificationManager.notify("old-device", any<Int>(), any<Notification>())
        }
    }

    @Test
    fun handle_givenStartAfterExpiry_isDiscarded() {
        invoke(handlerFor(newBundle(activityId = "late-start", event = "start", expiresAt = nowSeconds() - 1)))

        assertCalledNever {
            notificationManager.notify(any<String>(), any<Int>(), any<Notification>())
        }
    }

    @Test
    fun handle_givenUpdateAfterExpiry_isDiscarded() {
        val activityId = "late-update"
        val expiresAt = nowSeconds() + 3600
        invoke(handlerFor(newBundle(activityId = activityId, event = "start", timestamp = 100L, expiresAt = expiresAt)))

        invoke(handlerFor(newBundle(activityId = activityId, event = "update", timestamp = 200L, expiresAt = nowSeconds() - 1)))

        // Only the start posted.
        verify(exactly = 1) {
            notificationManager.notify(activityId, any<Int>(), any<Notification>())
        }
    }

    private val realNotificationManager: NotificationManager
        get() = contextMock.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    private fun shownIds(): List<String> = realNotificationManager.activeNotifications.map { it.tag }

    @Test
    fun handle_givenEndAfterExpiry_removesTheNotificationAndKeepsItGone() {
        val activityId = "late-end"
        val shown = newBundle(activityId = activityId, event = "start", timestamp = 100L, expiresAt = nowSeconds() + 3600)
        invoke(handlerFor(shown), manager = realNotificationManager)
        shownIds() shouldBeEqualTo listOf(activityId)

        invoke(
            handlerFor(newBundle(activityId = activityId, event = "end", timestamp = 200L, expiresAt = nowSeconds() - 1)),
            manager = realNotificationManager
        )
        // No final state: the notification is simply gone.
        shownIds() shouldBeEqualTo emptyList()
        SDKComponent.liveNotificationStore.expiresAt(activityId).shouldBeNull()

        // The end recorded the terminal state, so a later update can't bring it back.
        invoke(handlerFor(newBundle(activityId = activityId, event = "update", timestamp = 300L)), manager = realNotificationManager)
        shownIds() shouldBeEqualTo emptyList()
    }

    @Test
    fun handle_givenEndForNeverShownInstance_showsNothingAndSuppressesALaterStart() {
        // A start the server sent but the phone never got (offline, FCM dropped it). The end has
        // nothing to close, so it must not create a notification out of nothing, and the start
        // arriving after it (delayed delivery) belongs to an activity that is already over.
        val activityId = "never-shown"
        // Something still posted under the id with no record of it (the store's trim dropped it).
        realNotificationManager.notify(
            activityId,
            LiveNotificationHandler.notificationId(activityId),
            NotificationCompat.Builder(contextMock, channelId).setSmallIcon(0).build()
        )

        invoke(handlerFor(newBundle(activityId = activityId, event = "end", timestamp = 200L)), manager = realNotificationManager)
        shownIds() shouldBeEqualTo emptyList()

        invoke(handlerFor(newBundle(activityId = activityId, event = "start", timestamp = 100L)), manager = realNotificationManager)
        shownIds() shouldBeEqualTo emptyList()
    }

    @Test
    fun handle_givenExpiresAt_deleteIntentCarriesTheDeadlineOnTheTimeoutsClock() {
        // Android runs the timeout on elapsed time, so the dismiss receiver must judge "expired" on
        // the same clock: a wall-clock correction after posting can't turn the timeout into a swipe.
        val posted = capturePosted()

        invoke(handlerFor(newBundle(activityId = "expiry-on-dismiss", expiresAt = nowSeconds() + 3600)))

        val deleteIntent = Shadows.shadowOf(posted.captured.deleteIntent).savedIntent
        val deadline = deleteIntent.getLongExtra(LiveNotificationDismissReceiver.EXTRA_EXPIRY_DEADLINE_ELAPSED_MS, -1)
        // The same instant Android's timeout fires at (Robolectric's elapsed clock stands still).
        deadline shouldBeEqualTo SystemClock.elapsedRealtime() + posted.captured.timeoutAfter
    }

    /**
     * Renders [bundle] on the controlled clock, with an app renderer that runs past
     * [expiresAt] and then falls back to the built-in template.
     */
    private fun renderPastExpiry(
        bundle: Bundle,
        expiresAt: Long,
        manager: NotificationManager = notificationManager,
        duringRender: () -> Unit = {}
    ) {
        controlClock(expiresAt - 10)
        val renderer = mockk<CustomerIOLiveNotificationsCallback>()
        every { renderer.createLiveNotification(any(), any()) } answers {
            clockMs = expiresAt * 1000
            duringRender()
            null
        }
        ModuleMessagingPushFCM(
            MessagingPushModuleConfig.Builder()
                .enableLiveNotificationTypes(LiveNotificationType.SEGMENTS)
                .setLiveNotificationCallback(renderer)
                .build()
        ).attachToSDKComponent()

        invoke(handlerFor(bundle), manager = manager)

        // The push got as far as rendering, so it wasn't dropped on arrival.
        verify(exactly = 1) { renderer.createLiveNotification(any(), any()) }
    }

    @Test
    fun handle_givenExpiryPassesWhileRendering_doesNotPost() {
        // Posting then would show an activity that is already over, with nothing to remove it on
        // API 24 and 25.
        val expiresAt = nowSeconds() + 3600

        renderPastExpiry(newBundle(activityId = "expires-mid-render", expiresAt = expiresAt), expiresAt)

        assertCalledNever { notificationManager.notify(any<String>(), any<Int>(), any<Notification>()) }
    }

    @Test
    fun handle_givenLocalEndClaimedWhileAnUpdateExpires_finalStateIsNotPostedWithoutATimeout() {
        // The app ends the activity while a slow update is rendering. The update then finds the
        // expiry has passed, but the end is already claimed and its final render still needs it.
        val activityId = "end-during-expiring-update"
        val expiresAt = nowSeconds() + 3600
        renderPastExpiry(
            newBundle(activityId = activityId, event = "update", timestamp = 100L, expiresAt = expiresAt),
            expiresAt,
            manager = realNotificationManager,
            duringRender = { SDKComponent.liveNotificationStore.markEnded(activityId) }
        )

        invoke(
            handlerFor(newBundle(activityId = activityId, event = "end", timestamp = 200L)),
            bypassOrderGuard = true,
            manager = realNotificationManager
        )

        shownIds() shouldBeEqualTo emptyList()
    }

    @Test
    fun handle_givenUpdateExpiresWhileRendering_removesTheShownNotification() {
        // The notification was posted before the server sent an expiry, so Android won't time it out.
        val activityId = "expires-mid-update"
        invoke(handlerFor(newBundle(activityId = activityId, timestamp = 100L)), manager = realNotificationManager)
        shownIds() shouldBeEqualTo listOf(activityId)
        val expiresAt = nowSeconds() + 3600

        renderPastExpiry(
            newBundle(activityId = activityId, event = "update", timestamp = 200L, expiresAt = expiresAt),
            expiresAt,
            manager = realNotificationManager
        )

        shownIds() shouldBeEqualTo emptyList()
        SDKComponent.liveNotificationStore.isEnded(activityId) shouldBeEqualTo true
        SDKComponent.liveNotificationStore.expiresAt(activityId).shouldBeNull()
    }
}
