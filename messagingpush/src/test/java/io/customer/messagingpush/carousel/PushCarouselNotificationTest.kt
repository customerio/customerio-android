package io.customer.messagingpush.carousel

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapRegionDecoder
import android.graphics.Color
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.BitmapDrawable
import android.os.Looper
import android.os.SystemClock
import android.service.notification.StatusBarNotification
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.RemoteViews
import android.widget.TextView
import androidx.core.app.NotificationCompat
import com.google.firebase.messaging.RemoteMessage
import io.customer.commontest.config.TestConfig
import io.customer.commontest.config.testConfigurationDefault
import io.customer.commontest.extensions.attachToSDKComponent
import io.customer.commontest.util.DispatchersProviderStub
import io.customer.messagingpush.CustomerIOPushNotificationHandler
import io.customer.messagingpush.MessagingPushModuleConfig
import io.customer.messagingpush.ModuleMessagingPushFCM
import io.customer.messagingpush.R
import io.customer.messagingpush.activity.NotificationClickReceiverActivity
import io.customer.messagingpush.data.communication.CustomerIOPushNotificationCallback
import io.customer.messagingpush.data.model.CustomerIOParsedPushPayload
import io.customer.messagingpush.extensions.parcelable
import io.customer.messagingpush.testutils.ImageServer
import io.customer.messagingpush.testutils.centerQuadrants
import io.customer.messagingpush.testutils.core.IntegrationTest
import io.customer.messagingpush.testutils.orientedImage
import io.customer.messagingpush.util.DeepLinkUtil
import io.customer.messagingpush.util.NotificationChannelCreator
import io.customer.sdk.communication.Event
import io.customer.sdk.core.di.SDKComponent
import io.customer.sdk.core.util.DispatchersProvider
import io.customer.sdk.events.Metric
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.spyk
import io.mockk.unmockkStatic
import java.io.File
import java.io.IOException
import java.time.Duration
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.amshove.kluent.shouldBeEqualTo
import org.amshove.kluent.shouldBeGreaterThan
import org.amshove.kluent.shouldBeLessThan
import org.amshove.kluent.shouldBeNull
import org.amshove.kluent.shouldNotBeEqualTo
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowSystemClock

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class PushCarouselNotificationTest : IntegrationTest() {
    @get:Rule val images = ImageServer()

    private lateinit var notificationManager: NotificationManager

    @Suppress("DEPRECATION")
    override fun setup(testConfig: TestConfig) {
        super.setup(
            testConfigurationDefault {
                diGraph {
                    // Runs downloads and redraws on the test thread; Robolectric's graphics can't decode on several at once.
                    sdk { overrideDependency<DispatchersProvider>(DispatchersProviderStub()) }
                }
            }
        )
        // RemoteViews look the app up by package name, and the base test reports one that isn't installed.
        every { applicationMock.packageName } answers { callOriginal() }
        // Robolectric's region decoder returns blank pixels, so card images take the full-image decode here.
        mockkStatic(BitmapRegionDecoder::class)
        every { BitmapRegionDecoder.newInstance(any<String>(), any()) } throws IOException("Robolectric can't decode regions")
        // Android hands the app copies of what's shown, so a redraw that changes its copy and never posts it shows nothing new.
        notificationManager = spyk(applicationMock.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
        every { notificationManager.activeNotifications } answers { callOriginal().map { it.clone() }.toTypedArray() }
        every { applicationMock.getSystemService(Context.NOTIFICATION_SERVICE) } returns notificationManager
    }

    override fun teardown() {
        unmockkStatic(BitmapRegionDecoder::class)
        super.teardown()
    }

    @Test
    fun handleMessage_givenCarousel_expectFirstCardExpanded() {
        receive(card("p-1", Color.RED, title = "Shoes", subtitle = "New in"), card("p-2", Color.BLUE))

        val card = expandedCarousel()
        card.text(R.id.cio_push_carousel_title) shouldBeEqualTo "Shoes"
        card.text(R.id.cio_push_carousel_subtitle) shouldBeEqualTo "New in"
        card.text(R.id.cio_push_carousel_indicator) shouldBeEqualTo "1 / 2"
        card.imageColor() shouldBeEqualTo Color.RED
    }

    @Test
    fun handleMessage_givenTitleAndColorOnlyInTheNotificationBlock_expectCarouselShowsThem() {
        // A push with a notification block, sent by hand and received while the app is in the foreground.
        val notification = mockk<RemoteMessage.Notification>(relaxed = true) {
            every { title } returns "From the notification"
            every { color } returns "#FF00FF"
        }
        receive(card("p-1", Color.RED), card("p-2", Color.BLUE), data = mapOf("title" to null), notification = notification)

        carousel().extras.getString(Notification.EXTRA_TITLE) shouldBeEqualTo "From the notification"
        carousel().color shouldBeEqualTo Color.MAGENTA
        expandedCarousel().description(R.id.cio_push_carousel_indicator) shouldBeEqualTo "From the notification, card 1 of 2"
    }

    @Test
    fun next_givenTitleAndBodyOnlyInTheNotificationBlock_expectNextCardKeepsThem() {
        val notification = mockk<RemoteMessage.Notification>(relaxed = true) {
            every { title } returns "From the notification"
            every { body } returns "Body from the notification"
            every { color } returns null
        }
        receive(card("p-1", Color.RED), card("p-2", Color.BLUE), data = mapOf("title" to null, "body" to null), notification = notification)
        val firstCard = expandedCarousel()
        // In a new process, so the next card can only get them from the carousel's saved state.
        SDKComponent.reset()
        SDKComponent.overrideDependency<DispatchersProvider>(DispatchersProviderStub())

        firstCard.tap(R.id.cio_push_carousel_next)
        val card = expandedCarousel()
        card.description(R.id.cio_push_carousel_indicator) shouldBeEqualTo "From the notification, card 2 of 2"
        card.tap(R.id.cio_push_carousel_card)

        val opened = openNextStartedActivity()
        opened.title shouldBeEqualTo "From the notification"
        opened.body shouldBeEqualTo "Body from the notification"
    }

    @Test
    fun handleMessage_givenInvalidCarousel_expectRichPushWithFallbackImage() {
        receive(card("p-1", Color.RED))

        val fallback = shownNotifications().single()
        fallback.extras.getString(Notification.EXTRA_TITLE) shouldBeEqualTo "This week's picks"
        fallback.pictureColor() shouldBeEqualTo Color.GREEN
    }

    @Test
    fun next_givenCardWithoutText_expectCardReadWithThePushTitle() {
        receive(card("p-1", Color.RED, title = "Shoes"), card("p-2", Color.BLUE))
        expandedCarousel().description(R.id.cio_push_carousel_indicator) shouldBeEqualTo "Card 1 of 2"

        expandedCarousel().tap(R.id.cio_push_carousel_next)

        expandedCarousel().description(R.id.cio_push_carousel_indicator) shouldBeEqualTo "This week's picks, card 2 of 2"
    }

    @Test
    fun handleMessage_givenCardsWithoutAnImageThatLoads_expectCarouselWithoutThem() {
        receive(card("p-1", Color.RED), Card("p-2", image = null), Card("p-3", images.missingImage()), card("p-4", Color.YELLOW))
        expandedCarousel().text(R.id.cio_push_carousel_indicator) shouldBeEqualTo "1 / 2"

        expandedCarousel().tap(R.id.cio_push_carousel_next)
        val card = expandedCarousel()
        card.text(R.id.cio_push_carousel_indicator) shouldBeEqualTo "2 / 2"
        card.imageColor() shouldBeEqualTo Color.YELLOW
        card.tap(R.id.cio_push_carousel_card)
        openNextStartedActivity()

        SDKComponent.eventBus.flow.replayCache.last() shouldBeEqualTo
            Event.TrackPushCarouselCardOpenedEvent(deliveryId = "delivery-id", deviceToken = "delivery-token", cardId = "p-4")
    }

    @Test
    fun handleMessage_givenOnlyCardThatLoadsIsAlsoTheFallbackImage_expectRichPushWithItDownloadedOnce() {
        val blue = images.image(Color.BLUE)
        receive(Card("p-1", images.missingImage()), Card("p-2", blue), fallbackImage = blue)

        shownNotifications().single().pictureColor() shouldBeEqualTo Color.BLUE
        images.requestCount(blue) shouldBeEqualTo 1
    }

    @Test
    fun handleMessage_givenSixteenBitCardImage_expectCardDecodedToEightBits() {
        receive(Card("p-1", images.image(Color.RED, Bitmap.Config.RGBA_F16)), card("p-2", Color.BLUE))

        expandedCarousel().image().config shouldBeEqualTo Bitmap.Config.ARGB_8888
    }

    @Test
    fun handleMessage_givenSquareCardImage_expectCardCroppedToTwoByOne() {
        receive(Card("p-1", images.image(Color.RED, width = 200, height = 200)), card("p-2", Color.BLUE))

        val card = expandedCarousel()
        card.image().width shouldBeEqualTo 2 * card.image().height
        card.imageColor() shouldBeEqualTo Color.RED
    }

    @Test
    fun handleMessage_givenCardPhotoStoredSideways_expectCardUpright() {
        receive(Card("p-1", images.image(orientedImage(480, orientation = 6))), card("p-2", Color.BLUE))

        val card = expandedCarousel().image()
        card.width shouldBeEqualTo 2 * card.height
        card.centerQuadrants() shouldBeEqualTo listOf(Color.BLUE, Color.RED, Color.WHITE, Color.GREEN)
    }

    @Test
    fun handleMessage_givenOnlyCardThatLoadsIsAlsoTheFallbackAndStoredSideways_expectRichPushPictureUpright() {
        val sideways = images.image(orientedImage(480, orientation = 6))
        receive(Card("p-1", images.missingImage()), Card("p-2", sideways), fallbackImage = sideways)

        val picture = shownNotifications().single().extras.parcelable<Bitmap>(Notification.EXTRA_PICTURE)!!
        picture.height shouldBeGreaterThan picture.width
        picture.centerQuadrants() shouldBeEqualTo listOf(Color.BLUE, Color.RED, Color.WHITE, Color.GREEN)
        images.requestCount(sideways) shouldBeEqualTo 1
    }

    @Test
    fun handleMessage_givenNarrowOrWideNotification_expectWholeImageNoTallerThanTheCap() {
        receive(card("p-1", Color.RED), card("p-2", Color.BLUE))

        val card = expandedCarousel()
        card.pictureBoundsDp(widthDp = 260) shouldBeEqualTo Rect(0, 0, 260, 130)
        card.pictureBoundsDp(widthDp = 516) shouldBeEqualTo Rect(108, 0, 408, 150)
    }

    @Test
    fun handleMessage_givenCardImageThatDoesNotDecode_expectRichPushWithFallbackImage() {
        receive(card("p-1", Color.RED), Card("p-2", images.undecodableImage()))

        shownNotifications().single().pictureColor() shouldBeEqualTo Color.GREEN
    }

    @Test
    fun handleMessage_givenCarouselStateCannotBeSaved_expectRichPushWithFallbackImageAndFilesDeleted() {
        val files = File(applicationMock.cacheDir, "cio_push_carousels/${"delivery-id".hashCode()}")
        // A folder in the state file's place lets the state be written but not renamed into place.
        File(files, "state.json/taken").mkdirs()

        receive(card("p-1", Color.RED), card("p-2", Color.BLUE))

        shownNotifications().single().pictureColor() shouldBeEqualTo Color.GREEN
        files.exists() shouldBeEqualTo false
    }

    @Test
    fun next_givenPositionCannotBeSaved_expectOrdinaryNotification() {
        receive(card("p-1", Color.RED), card("p-2", Color.BLUE), card("p-3", Color.YELLOW))
        File(applicationMock.cacheDir, "cio_push_carousels/${"delivery-id".hashCode()}/state.json.partial").mkdirs()

        expandedCarousel().tap(R.id.cio_push_carousel_next)

        expandedView().shouldBeNull()
        carousel().extras.getString(Notification.EXTRA_TITLE) shouldBeEqualTo "This week's picks"
    }

    @Test
    fun handleMessage_givenCacheCannotBeWritten_expectRichPushWithFallbackImage() {
        File(applicationMock.cacheDir, "cio_push_carousels").writeText("a file where the carousels' folder goes")

        receive(card("p-1", Color.RED), card("p-2", Color.BLUE))

        val fallback = shownNotifications().single()
        fallback.extras.getString(Notification.EXTRA_TITLE) shouldBeEqualTo "This week's picks"
        fallback.pictureColor() shouldBeEqualTo Color.GREEN
    }

    @Test
    fun handleMessage_givenCardImageStallsMidTransfer_expectFallbackShownByTheDeadline() {
        (SDKComponent.dispatchersProvider as DispatchersProviderStub).setRealDispatchers()
        val started = System.nanoTime()

        // A read already waiting when the 8 s deadline passes would otherwise run to 11 s.
        receive(
            Card("p-1", images.stalledImage()),
            Card("p-2", images.missingImage()),
            fallbackImage = images.missingImage()
        )

        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) shouldBeLessThan 10_000L
        shownNotifications().single().extras.getString(Notification.EXTRA_TITLE) shouldBeEqualTo "This week's picks"
    }

    @Test
    fun next_givenAppProcessRestartedBeforeSdkSetup_expectNextCardWithTheHostsCustomization() {
        onNotificationComposed { builder -> builder.setColor(Color.MAGENTA) }
        receive(card("p-1", Color.RED), card("p-2", Color.BLUE))
        val firstCard = expandedCarousel()
        // A carousel outlives its process. The tap can start a new one before the app sets up the SDK.
        SDKComponent.reset()
        SDKComponent.overrideDependency<DispatchersProvider>(DispatchersProviderStub())

        firstCard.tap(R.id.cio_push_carousel_next)

        expandedCarousel().imageColor() shouldBeEqualTo Color.BLUE
        carousel().color shouldBeEqualTo Color.MAGENTA
    }

    @Test
    fun next_givenTapSoonAfterTheLastRedraw_expectItsCardDrawn250msAfterThatRedraw() {
        receive(card("p-1", Color.RED), card("p-2", Color.BLUE), card("p-3", Color.YELLOW))
        expandedCarousel().tap(R.id.cio_push_carousel_next)
        fun indicator() = expandedCarousel().text(R.id.cio_push_carousel_indicator)

        expandedCarousel().tap(R.id.cio_push_carousel_next)
        val shown = mutableListOf(indicator())
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(249))
        shown += indicator()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1))
        shown += indicator()

        shown shouldBeEqualTo listOf("2 / 3", "2 / 3", "3 / 3")
    }

    @Test
    fun next_givenTwoTapsArrivingWhileARedrawWaits_expectBothCountedInThatRedraw() {
        receive(card("p-1", Color.RED), card("p-2", Color.BLUE), card("p-3", Color.YELLOW))
        expandedCarousel().tap(R.id.cio_push_carousel_next)
        val secondCard = expandedCarousel()

        secondCard.tap(R.id.cio_push_carousel_next)
        secondCard.tap(R.id.cio_push_carousel_next)
        val beforeTheNextRedraw = expandedCarousel().text(R.id.cio_push_carousel_indicator)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(250))

        listOf(beforeTheNextRedraw, expandedCarousel().text(R.id.cio_push_carousel_indicator)) shouldBeEqualTo listOf("2 / 3", "1 / 3")
    }

    @Test
    fun next_givenRedrawSlowToReachAndroid_expectTheNextOne250msAfterItArrived() {
        val arrivedAt = mutableListOf<Long>()
        var sendTime = Duration.ZERO
        every { notificationManager.notify(any<String>(), any<Int>(), any<Notification>()) } answers {
            // Android counts an update toward its rate limit when the update arrives, after the card's picture is sent.
            ShadowSystemClock.advanceBy(sendTime)
            callOriginal().also { arrivedAt += SystemClock.elapsedRealtime() }
        }
        receive(card("p-1", Color.RED), card("p-2", Color.BLUE), card("p-3", Color.YELLOW))
        arrivedAt.clear()

        sendTime = Duration.ofMillis(240)
        expandedCarousel().tap(R.id.cio_push_carousel_next)
        sendTime = Duration.ZERO
        expandedCarousel().tap(R.id.cio_push_carousel_next)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(250))

        arrivedAt.zipWithNext { first, next -> next - first } shouldBeEqualTo listOf(250L)
    }

    @Test
    fun next_givenAnotherCarouselJustRedrawn_expectThisOneRedrawnAfterTheSameWait() {
        receive(card("p-1", Color.RED), card("p-2", Color.BLUE))
        receive(card("p-1", Color.RED), card("p-2", Color.BLUE), data = mapOf("CIO-Delivery-ID" to "other-delivery-id"))
        fun indicators() = shownNotifications().map { it.expanded().text(R.id.cio_push_carousel_indicator) }

        shownNotifications().forEach { carousel -> carousel.expanded().tap(R.id.cio_push_carousel_next) }
        val beforeTheWait = indicators()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(250))

        listOf(beforeTheWait, indicators()) shouldBeEqualTo listOf(listOf("2 / 2", "1 / 2"), listOf("2 / 2", "2 / 2"))
    }

    @Test
    fun next_givenCarouselAlreadyGone_expectNothingShownAndItsFilesDeleted() {
        receive(card("p-1", Color.RED), card("p-2", Color.BLUE))
        val firstCard = expandedCarousel()
        carouselNotification().let { gone -> notificationManager.cancel(gone.tag, gone.id) }

        firstCard.tap(R.id.cio_push_carousel_next)

        shownNotifications() shouldBeEqualTo emptyList()
        carouselFiles() shouldBeEqualTo emptyList()
    }

    @Test
    fun next_givenNextCardImageEvictedFromTheCache_expectTheCardAfterIt() {
        receive(card("p-1", Color.RED), card("p-2", Color.BLUE), card("p-3", Color.YELLOW))

        evictFromCache("card-1")
        expandedCarousel().tap(R.id.cio_push_carousel_next)

        val card = expandedCarousel()
        card.text(R.id.cio_push_carousel_indicator) shouldBeEqualTo "2 / 2"
        card.imageColor() shouldBeEqualTo Color.YELLOW
    }

    @Test
    fun next_givenOtherCardImageEvictedFromTwoCards_expectOrdinaryNotification() {
        receive(card("p-1", Color.RED), card("p-2", Color.BLUE))

        evictFromCache("card-1")
        expandedCarousel().tap(R.id.cio_push_carousel_next)

        expandedView().shouldBeNull()
        carousel().extras.getString(Notification.EXTRA_TITLE) shouldBeEqualTo "This week's picks"
    }

    @Test
    fun next_givenCarouselStateEvicted_expectOrdinaryNotification() {
        receive(card("p-1", Color.RED), card("p-2", Color.BLUE))

        evictFromCache("state.json")
        expandedCarousel().tap(R.id.cio_push_carousel_next)

        expandedView().shouldBeNull()
        carousel().contentIntent.send()
        openNextStartedActivity().deepLink shouldBeEqualTo "app://picks"
    }

    @Test
    fun previous_givenFirstCard_expectLastCard() {
        receive(card("p-1", Color.RED), card("p-2", Color.BLUE), card("p-3", Color.YELLOW))

        expandedCarousel().tap(R.id.cio_push_carousel_previous)

        expandedCarousel().imageColor() shouldBeEqualTo Color.YELLOW
    }

    @Test
    fun next_givenCarouselSwipedAwayWhileItsRedrawWaits_expectCarouselNotShownAgain() {
        receive(card("p-1", Color.RED), card("p-2", Color.BLUE))
        expandedCarousel().tap(R.id.cio_push_carousel_next)
        expandedCarousel().tap(R.id.cio_push_carousel_next)

        // The system removes a swiped notification before its delete intent reaches the app.
        carouselNotification().let { swiped -> notificationManager.cancel(swiped.tag, swiped.id) }
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(250))

        shownNotifications() shouldBeEqualTo emptyList()
    }

    @Test
    fun dismiss_givenCarouselStillShowing_expectCarouselRemoved() {
        receive(card("p-1", Color.RED), card("p-2", Color.BLUE))

        // A swipe removes the notification before its delete intent arrives, so it only shows here if a redraw posted it again.
        carousel().deleteIntent.send()
        shadowOf(Looper.getMainLooper()).idle()

        shownNotifications() shouldBeEqualTo emptyList()
    }

    @Test
    fun tapCard_expectCarouselClosedAndOpenedTrackedWithCard() {
        receive(card("p-1", Color.RED, link = "app://shoes"), card("p-2", Color.BLUE))
        expandedCarousel().tap(R.id.cio_push_carousel_next)
        expandedCarousel().tap(R.id.cio_push_carousel_card)

        val opened = openNextStartedActivity()

        opened.deepLink shouldBeEqualTo "app://picks"
        shownNotifications() shouldBeEqualTo emptyList()
        carouselFiles() shouldBeEqualTo emptyList()
        pushOpens() shouldBeEqualTo
            listOf(Event.TrackPushCarouselCardOpenedEvent(deliveryId = "delivery-id", deviceToken = "delivery-token", cardId = "p-2"))
    }

    @Test
    fun tapCard_givenIdInAnyFormat_expectTheCardsOwnIdReported() {
        receive(card("Shoes & Bags", Color.RED), card("shoes/bags?size=10#top", Color.BLUE))
        expandedCarousel().tap(R.id.cio_push_carousel_next)
        expandedCarousel().tap(R.id.cio_push_carousel_card)
        openNextStartedActivity()

        pushOpens() shouldBeEqualTo listOf(
            Event.TrackPushCarouselCardOpenedEvent(deliveryId = "delivery-id", deviceToken = "delivery-token", cardId = "shoes/bags?size=10#top")
        )
    }

    @Test
    fun tapCard_givenCardLink_expectCardLinkOpened() {
        receive(card("p-1", Color.RED, link = "app://shoes"), card("p-2", Color.BLUE))

        expandedCarousel().tap(R.id.cio_push_carousel_card)

        openNextStartedActivity().deepLink shouldBeEqualTo "app://shoes"
    }

    @Test
    fun tapNotification_expectCarouselClosedAndPlainOpenedTracked() {
        receive(card("p-1", Color.RED, link = "app://shoes"), card("p-2", Color.BLUE))

        carousel().contentIntent.send()
        val opened = openNextStartedActivity()

        opened.deepLink shouldBeEqualTo "app://picks"
        shownNotifications() shouldBeEqualTo emptyList()
        carouselFiles() shouldBeEqualTo emptyList()
        pushOpens() shouldBeEqualTo
            listOf(Event.TrackPushMetricEvent(deliveryId = "delivery-id", event = Metric.Opened, deviceToken = "delivery-token"))
    }

    @Test
    fun tapNotification_givenAndroidClosedItFirst_expectItsFilesDeleted() {
        receive(card("p-1", Color.RED), card("p-2", Color.BLUE))
        // Android closes a tapped push that auto-cancels, sometimes before the tap reaches the app.
        carousel().contentIntent.send()
        carouselNotification().let { tapped -> notificationManager.cancel(tapped.tag, tapped.id) }

        openNextStartedActivity()

        carouselFiles() shouldBeEqualTo emptyList()
    }

    @Test
    fun tap_givenAppTurnedAutoCancelOff_expectCarouselKeptMovingUntilSwipedAway() {
        onNotificationComposed { builder -> builder.setAutoCancel(false) }
        receive(card("p-1", Color.RED), card("p-2", Color.BLUE))
        expandedCarousel().tap(R.id.cio_push_carousel_next)

        expandedCarousel().tap(R.id.cio_push_carousel_card)
        openNextStartedActivity()
        carousel().contentIntent.send()
        openNextStartedActivity()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(250))
        expandedCarousel().tap(R.id.cio_push_carousel_next)
        val cardAfterTaps = expandedCarousel().text(R.id.cio_push_carousel_indicator)
        carousel().deleteIntent.send()
        shadowOf(Looper.getMainLooper()).idle()

        cardAfterTaps shouldBeEqualTo "1 / 2"
        pushOpens() shouldBeEqualTo listOf(
            Event.TrackPushCarouselCardOpenedEvent(deliveryId = "delivery-id", deviceToken = "delivery-token", cardId = "p-2"),
            Event.TrackPushMetricEvent(deliveryId = "delivery-id", event = Metric.Opened, deviceToken = "delivery-token")
        )
        shownNotifications() shouldBeEqualTo emptyList()
        carouselFiles() shouldBeEqualTo emptyList()
    }

    @Test
    fun tapCard_givenAppTracksOpensItself_expectAppReadsTheCardAndReportsTheOnlyOpen() {
        val clicked = mutableListOf<CustomerIOParsedPushPayload>()
        val module = appTrackingOpensItself(clicked)
        receive(card("p-1", Color.RED, link = "app://shoes"), card("p-2", Color.BLUE))

        expandedCarousel().tap(R.id.cio_push_carousel_card)
        openNextStartedActivity()
        val payload = clicked.single()

        module.pushCarouselSelection(payload) shouldBeEqualTo PushCarouselSelection(cardId = "p-1", deepLink = "app://shoes")
        pushOpens() shouldBeEqualTo emptyList()
        module.trackCarouselCardOpened(payload.cioDeliveryId, payload.cioDeliveryToken, "p-1")
        pushOpens() shouldBeEqualTo
            listOf(Event.TrackPushCarouselCardOpenedEvent(deliveryId = "delivery-id", deviceToken = "delivery-token", cardId = "p-1"))
    }

    @Test
    fun tapCard_givenAppTracksOpensItself_expectOpenedActivityPayloadNamesTheCard() {
        val module = ModuleMessagingPushFCM(MessagingPushModuleConfig.Builder().setAutoTrackPushEvents(false).build()).attachToSDKComponent()
        SDKComponent.overrideDependency<DeepLinkUtil>(
            mockk {
                every { createDeepLinkHostAppIntent(any(), any()) } returns Intent("open-picks")
                every { createDefaultHostAppIntent(any()) } returns null
            }
        )
        receive(card("p-1", Color.RED, link = "app://shoes"), card("p-2", Color.BLUE))
        expandedCarousel().tap(R.id.cio_push_carousel_next)

        expandedCarousel().tap(R.id.cio_push_carousel_card)
        openNextStartedActivity()
        val payload = shadowOf(applicationMock).nextStartedActivity.extras!!
            .parcelable<CustomerIOParsedPushPayload>(NotificationClickReceiverActivity.NOTIFICATION_PAYLOAD_EXTRA)!!

        module.pushCarouselSelection(payload) shouldBeEqualTo PushCarouselSelection(cardId = "p-2", deepLink = "app://picks")
    }

    @Test
    fun tapNotification_givenAppTracksOpensItself_expectNoCard() {
        val clicked = mutableListOf<CustomerIOParsedPushPayload>()
        val module = appTrackingOpensItself(clicked)
        receive(card("p-1", Color.RED), card("p-2", Color.BLUE))

        carousel().contentIntent.send()
        openNextStartedActivity()

        module.pushCarouselSelection(clicked.single()).shouldBeNull()
    }

    @Test
    fun tapNotification_givenPushDataNamingACard_expectPlainOpenTracked() {
        receive(card("p-1", Color.RED), card("p-2", Color.BLUE), data = mapOf(PushCarousel.TAPPED_CARD_KEY to "p-1"))

        carousel().contentIntent.send()
        openNextStartedActivity()

        pushOpens() shouldBeEqualTo
            listOf(Event.TrackPushMetricEvent(deliveryId = "delivery-id", event = Metric.Opened, deviceToken = "delivery-token"))
    }

    @Test
    fun next_givenHostCustomizesTheNotification_expectHostCalledOnlyAtPostAndItsChangesKept() {
        val hostIntent = PendingIntent.getActivity(applicationMock, 0, Intent(), PendingIntent.FLAG_IMMUTABLE)
        var composed = 0
        onNotificationComposed { builder ->
            composed++
            builder.setColor(Color.MAGENTA).setContentIntent(hostIntent).setOnlyAlertOnce(false)
        }
        receive(card("p-1", Color.RED), card("p-2", Color.BLUE))
        val postedAt = carousel().`when`
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(1))

        expandedCarousel().tap(R.id.cio_push_carousel_next)

        composed shouldBeEqualTo 1
        carousel().`when` shouldBeEqualTo postedAt
        carousel().color shouldBeEqualTo Color.MAGENTA
        carousel().contentIntent shouldNotBeEqualTo hostIntent
        (carousel().flags and Notification.FLAG_ONLY_ALERT_ONCE) shouldNotBeEqualTo 0
        expandedCarousel().imageColor() shouldBeEqualTo Color.BLUE
    }

    @Test
    fun handleMessage_givenHostSetsALargeIcon_expectCarouselWithoutIt() {
        onNotificationComposed { builder -> builder.setLargeIcon(Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)) }

        receive(card("p-1", Color.RED), card("p-2", Color.BLUE))

        carousel().getLargeIcon().shouldBeNull()
        expandedCarousel().imageColor() shouldBeEqualTo Color.RED
    }

    private fun onNotificationComposed(customize: (NotificationCompat.Builder) -> Unit) {
        ModuleMessagingPushFCM(
            MessagingPushModuleConfig.Builder().setNotificationCallback(
                object : CustomerIOPushNotificationCallback {
                    override fun onNotificationComposed(payload: CustomerIOParsedPushPayload, builder: NotificationCompat.Builder) {
                        customize(builder)
                    }
                }
            ).build()
        ).attachToSDKComponent()
    }

    /** The push module of an app that turns off automatic push tracking and handles taps in its click callback. */
    private fun appTrackingOpensItself(clicked: MutableList<CustomerIOParsedPushPayload>): ModuleMessagingPushFCM = ModuleMessagingPushFCM(
        MessagingPushModuleConfig.Builder()
            .setAutoTrackPushEvents(false)
            .setNotificationCallback(
                object : CustomerIOPushNotificationCallback {
                    override fun onNotificationClicked(payload: CustomerIOParsedPushPayload, context: Context) {
                        clicked += payload
                    }
                }
            ).build()
    ).attachToSDKComponent()

    private fun pushOpens(): List<Event> = SDKComponent.eventBus.flow.replayCache.filter { event ->
        event is Event.TrackPushCarouselCardOpenedEvent || (event is Event.TrackPushMetricEvent && event.event == Metric.Opened)
    }

    private class Card(val id: String, val image: String?, val title: String? = null, val subtitle: String? = null, val link: String? = null)

    private fun card(id: String, color: Int, title: String? = null, subtitle: String? = null, link: String? = null) =
        Card(id, images.image(color), title, subtitle, link)

    /** [data] adds to the push's data, and a null value leaves that key out. */
    private fun receive(
        vararg cards: Card,
        fallbackImage: String = images.image(Color.GREEN),
        data: Map<String, String?> = emptyMap(),
        notification: RemoteMessage.Notification? = null
    ) {
        val carousel = buildJsonObject {
            put("v", 1)
            put(
                "cards",
                buildJsonArray {
                    cards.forEach { card ->
                        add(
                            buildJsonObject {
                                put("id", card.id)
                                card.image?.let { put("image", it) }
                                card.title?.let { put("title", it) }
                                card.subtitle?.let { put("subtitle", it) }
                                card.link?.let { put("link", it) }
                            }
                        )
                    }
                }
            )
        }
        val message = RemoteMessage.Builder("destination").setData(
            mapOf(
                "CIO-Delivery-ID" to "delivery-id",
                "CIO-Delivery-Token" to "delivery-token",
                "title" to "This week's picks",
                "body" to "Three picks for you",
                "image" to fallbackImage,
                "link" to "app://picks",
                PushCarousel.DATA_KEY to carousel.toString()
            ).plus(data).mapNotNull { (key, value) -> value?.let { key to it } }.toMap()
        ).build().let { message -> if (notification == null) message else spyk(message) { every { this@spyk.notification } returns notification } }
        CustomerIOPushNotificationHandler(lazyOf(mockk(relaxed = true)), message, NotificationChannelCreator())
            .handleMessage(contextMock, true)
    }

    // The system deletes cache files under storage pressure. Card 2's image is "card-1".
    private fun evictFromCache(fileName: String) {
        File(applicationMock.cacheDir, "cio_push_carousels").walk().filter { it.name == fileName }.forEach { it.delete() }
    }

    private fun carouselFiles(): List<String> = File(applicationMock.cacheDir, "cio_push_carousels").list().orEmpty().toList()

    private fun shownNotifications(): List<Notification> = shadowOf(notificationManager).activeNotifications.map { it.notification }

    private fun carouselNotification(): StatusBarNotification = shadowOf(notificationManager).activeNotifications
        .single { it.tag == PushCarouselNotifier.NOTIFICATION_TAG }

    private fun carousel(): Notification = carouselNotification().notification

    @Suppress("DEPRECATION")
    private fun expandedView(): RemoteViews? = carousel().bigContentView

    private fun expandedCarousel(): View = carousel().expanded()

    @Suppress("DEPRECATION")
    private fun Notification.expanded(): View = bigContentView!!.apply(applicationMock, FrameLayout(applicationMock))

    private fun View.tap(id: Int) {
        findViewById<View>(id).performClick()
        shadowOf(Looper.getMainLooper()).idle()
    }

    /** Runs the click activity the way the system would for the activity a tap started. */
    private fun openNextStartedActivity(): CustomerIOParsedPushPayload {
        val intent = shadowOf(applicationMock).nextStartedActivity
        Robolectric.buildActivity(NotificationClickReceiverActivity::class.java, intent).create()
        return intent.extras!!.parcelable(NotificationClickReceiverActivity.NOTIFICATION_PAYLOAD_EXTRA)!!
    }

    private fun View.text(id: Int): CharSequence = findViewById<TextView>(id).text

    private fun View.description(id: Int): CharSequence? = findViewById<View>(id).contentDescription

    private fun View.image(): Bitmap = (findViewById<ImageView>(R.id.cio_push_carousel_image).drawable as BitmapDrawable).bitmap

    private fun View.imageColor(): Int = image().let { it.getPixel(it.width / 2, it.height / 2) }

    /** Where the card's picture is drawn, in dp from the card's top left, when the expanded view is [widthDp] wide. */
    private fun View.pictureBoundsDp(widthDp: Int): Rect {
        val density = resources.displayMetrics.density
        measure(
            View.MeasureSpec.makeMeasureSpec((widthDp * density).roundToInt(), View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        layout(0, 0, measuredWidth, measuredHeight)
        val image = findViewById<ImageView>(R.id.cio_push_carousel_image)
        val picture = RectF(image.drawable.bounds).also { image.imageMatrix.mapRect(it) }
        picture.offset(image.paddingLeft.toFloat(), image.paddingTop.toFloat())
        var view: View = image
        while (view !== this) {
            picture.offset(view.left.toFloat(), view.top.toFloat())
            view = view.parent as View
        }
        return Rect(
            (picture.left / density).roundToInt(),
            (picture.top / density).roundToInt(),
            (picture.right / density).roundToInt(),
            (picture.bottom / density).roundToInt()
        )
    }

    private fun Notification.pictureColor(): Int {
        val picture = extras.parcelable<Bitmap>(Notification.EXTRA_PICTURE)!!
        return picture.getPixel(picture.width / 2, picture.height / 2)
    }
}
