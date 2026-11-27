package io.customer.messagingpush.story

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.os.Looper
import android.service.notification.StatusBarNotification
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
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
import io.customer.messagingpush.testutils.HttpsImageServer
import io.customer.messagingpush.testutils.core.IntegrationTest
import io.customer.messagingpush.util.NotificationChannelCreator
import io.customer.sdk.communication.Event
import io.customer.sdk.core.di.SDKComponent
import io.customer.sdk.core.util.DispatchersProvider
import io.customer.sdk.events.Metric
import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.amshove.kluent.shouldBeEqualTo
import org.amshove.kluent.shouldBeLessThan
import org.amshove.kluent.shouldNotBeEqualTo
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class PushStoryNotificationTest : IntegrationTest() {
    @get:Rule val images = HttpsImageServer()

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
    }

    private val notificationManager: NotificationManager
        get() = applicationMock.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    @Test
    fun handleMessage_givenStory_expectFirstPageExpanded() {
        receive(page("p-1", Color.RED, title = "Shoes", subtitle = "New in"), page("p-2", Color.BLUE))

        val page = expandedStory()
        page.text(R.id.cio_push_story_title) shouldBeEqualTo "Shoes"
        page.text(R.id.cio_push_story_subtitle) shouldBeEqualTo "New in"
        page.text(R.id.cio_push_story_indicator) shouldBeEqualTo "1 / 2"
        page.imageColor() shouldBeEqualTo Color.RED
    }

    @Test
    fun handleMessage_givenInvalidStory_expectRichPushWithFallbackImage() {
        receive(page("p-1", Color.RED))

        val fallback = shownNotifications().single()
        fallback.extras.getString(Notification.EXTRA_TITLE) shouldBeEqualTo "This week's picks"
        fallback.pictureColor() shouldBeEqualTo Color.GREEN
    }

    @Test
    fun handleMessage_givenOnePageImageMissing_expectStoryWithoutThatPage() {
        receive(page("p-1", Color.RED), Page("p-2", images.missingImage()), page("p-3", Color.YELLOW))
        expandedStory().text(R.id.cio_push_story_indicator) shouldBeEqualTo "1 / 2"

        expandedStory().tap(R.id.cio_push_story_next)
        val page = expandedStory()
        page.text(R.id.cio_push_story_indicator) shouldBeEqualTo "2 / 2"
        page.imageColor() shouldBeEqualTo Color.YELLOW
        page.tap(R.id.cio_push_story_page)
        openNextStartedActivity()

        SDKComponent.eventBus.flow.replayCache.last() shouldBeEqualTo
            Event.TrackPushStoryPageOpenedEvent(deliveryId = "delivery-id", deviceToken = "delivery-token", pageId = "p-3")
    }

    @Test
    fun handleMessage_givenOnlyOnePageImageLoads_expectRichPushWithFallbackImage() {
        receive(page("p-1", Color.RED), Page("p-2", images.missingImage()))

        shownNotifications().single().pictureColor() shouldBeEqualTo Color.GREEN
    }

    @Test
    fun handleMessage_givenOnlyOnePageImageLoadsAndFallbackImageIsThatPage_expectItAsPicture() {
        val page2 = page("p-2", Color.BLUE)
        receive(Page("p-1", images.missingImage()), page2, Page("p-3", images.missingImage()), fallbackImage = page2.image)

        shownNotifications().single().pictureColor() shouldBeEqualTo Color.BLUE
    }

    @Test
    fun handleMessage_givenPageImageThatDoesNotDecode_expectRichPushWithFallbackImage() {
        receive(page("p-1", Color.RED), Page("p-2", images.undecodableImage()))

        shownNotifications().single().pictureColor() shouldBeEqualTo Color.GREEN
    }

    @Test
    fun handleMessage_givenPageImageStallsMidTransfer_expectFallbackShownByTheDeadline() {
        (SDKComponent.dispatchersProvider as DispatchersProviderStub).setRealDispatchers()
        val started = System.nanoTime()

        // A read already waiting when the 8 s deadline passes would otherwise run to 11 s.
        receive(
            Page("p-1", images.stalledImage()),
            Page("p-2", images.missingImage()),
            fallbackImage = images.missingImage()
        )

        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) shouldBeLessThan 10_000L
        shownNotifications().single().extras.getString(Notification.EXTRA_TITLE) shouldBeEqualTo "This week's picks"
    }

    @Test
    fun next_givenTwoTapsBeforeRedraw_expectTwoPagesMoved() {
        receive(page("p-1", Color.RED), page("p-2", Color.BLUE), page("p-3", Color.YELLOW))
        val firstPage = expandedStory()

        firstPage.tap(R.id.cio_push_story_next)
        firstPage.tap(R.id.cio_push_story_next)

        val page = expandedStory()
        page.text(R.id.cio_push_story_indicator) shouldBeEqualTo "3 / 3"
        page.imageColor() shouldBeEqualTo Color.YELLOW
    }

    @Test
    fun next_givenNextPageImageEvictedFromTheCache_expectThePageAfterIt() {
        receive(page("p-1", Color.RED), page("p-2", Color.BLUE), page("p-3", Color.YELLOW))

        // The system deletes cache files under storage pressure; page 2's image is "page-1".
        File(applicationMock.cacheDir, "cio_push_stories").walk().filter { it.name == "page-1" }.forEach { it.delete() }
        expandedStory().tap(R.id.cio_push_story_next)

        val page = expandedStory()
        page.text(R.id.cio_push_story_indicator) shouldBeEqualTo "2 / 2"
        page.imageColor() shouldBeEqualTo Color.YELLOW
    }

    @Test
    fun previous_givenFirstPage_expectLastPage() {
        receive(page("p-1", Color.RED), page("p-2", Color.BLUE), page("p-3", Color.YELLOW))

        expandedStory().tap(R.id.cio_push_story_previous)

        expandedStory().imageColor() shouldBeEqualTo Color.YELLOW
    }

    @Test
    fun next_givenStorySwipedAwayDuringTheRedraw_expectStoryNotShownAgain() {
        var swipeWhileComposing = false
        onNotificationComposed {
            // The system removes a swiped notification before its delete intent reaches the app.
            if (swipeWhileComposing) storyNotification().let { swiped -> notificationManager.cancel(swiped.tag, swiped.id) }
        }
        receive(page("p-1", Color.RED), page("p-2", Color.BLUE))
        swipeWhileComposing = true

        expandedStory().tap(R.id.cio_push_story_next)

        shownNotifications() shouldBeEqualTo emptyList()
    }

    @Test
    fun dismiss_givenARedrawShowedTheStoryAgain_expectStoryRemoved() {
        receive(page("p-1", Color.RED), page("p-2", Color.BLUE))

        story().deleteIntent.send()
        shadowOf(Looper.getMainLooper()).idle()

        shownNotifications() shouldBeEqualTo emptyList()
    }

    @Test
    fun tapPage_expectStoryClosedAndOpenedTrackedWithPage() {
        receive(page("p-1", Color.RED, link = "app://shoes"), page("p-2", Color.BLUE))
        expandedStory().tap(R.id.cio_push_story_next)
        expandedStory().tap(R.id.cio_push_story_page)

        val opened = openNextStartedActivity()

        opened.deepLink shouldBeEqualTo "app://picks"
        shownNotifications() shouldBeEqualTo emptyList()
        SDKComponent.eventBus.flow.replayCache.last() shouldBeEqualTo
            Event.TrackPushStoryPageOpenedEvent(deliveryId = "delivery-id", deviceToken = "delivery-token", pageId = "p-2")
    }

    @Test
    fun tapPage_givenPageLink_expectPageLinkOpened() {
        receive(page("p-1", Color.RED, link = "app://shoes"), page("p-2", Color.BLUE))

        expandedStory().tap(R.id.cio_push_story_page)

        openNextStartedActivity().deepLink shouldBeEqualTo "app://shoes"
    }

    @Test
    fun tapNotification_expectStoryClosedAndPlainOpenedTracked() {
        receive(page("p-1", Color.RED, link = "app://shoes"), page("p-2", Color.BLUE))

        story().contentIntent.send()
        val opened = openNextStartedActivity()

        opened.deepLink shouldBeEqualTo "app://picks"
        shownNotifications() shouldBeEqualTo emptyList()
        SDKComponent.eventBus.flow.replayCache.last() shouldBeEqualTo
            Event.TrackPushMetricEvent(deliveryId = "delivery-id", event = Metric.Opened, deviceToken = "delivery-token")
    }

    @Test
    fun next_givenHostCustomizesTheNotification_expectCustomizationKeptAndStoryControlsKept() {
        val hostIntent = PendingIntent.getActivity(applicationMock, 0, Intent(), PendingIntent.FLAG_IMMUTABLE)
        onNotificationComposed { builder -> builder.setColor(Color.MAGENTA).setContentIntent(hostIntent).setOnlyAlertOnce(false) }
        receive(page("p-1", Color.RED), page("p-2", Color.BLUE))

        expandedStory().tap(R.id.cio_push_story_next)

        story().color shouldBeEqualTo Color.MAGENTA
        story().contentIntent shouldNotBeEqualTo hostIntent
        (story().flags and Notification.FLAG_ONLY_ALERT_ONCE) shouldNotBeEqualTo 0
        expandedStory().imageColor() shouldBeEqualTo Color.BLUE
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

    private class Page(val id: String, val image: String, val title: String? = null, val subtitle: String? = null, val link: String? = null)

    private fun page(id: String, color: Int, title: String? = null, subtitle: String? = null, link: String? = null) =
        Page(id, images.image(color), title, subtitle, link)

    private fun receive(vararg pages: Page, fallbackImage: String = images.image(Color.GREEN)) {
        val story = buildJsonObject {
            put("v", 1)
            put(
                "pages",
                buildJsonArray {
                    pages.forEach { page ->
                        add(
                            buildJsonObject {
                                put("id", page.id)
                                put("image", page.image)
                                page.title?.let { put("title", it) }
                                page.subtitle?.let { put("subtitle", it) }
                                page.link?.let { put("link", it) }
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
                PushStory.DATA_KEY to story.toString()
            )
        ).build()
        CustomerIOPushNotificationHandler(lazyOf(mockk(relaxed = true)), message, NotificationChannelCreator())
            .handleMessage(contextMock, true)
    }

    private fun shownNotifications(): List<Notification> = shadowOf(notificationManager).activeNotifications.map { it.notification }

    private fun storyNotification(): StatusBarNotification = shadowOf(notificationManager).activeNotifications
        .single { it.tag == PushStoryNotifier.NOTIFICATION_TAG }

    private fun story(): Notification = storyNotification().notification

    @Suppress("DEPRECATION")
    private fun expandedStory(): View = story().bigContentView.apply(applicationMock, FrameLayout(applicationMock))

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

    private fun View.imageColor(): Int {
        val image = (findViewById<ImageView>(R.id.cio_push_story_image).drawable as BitmapDrawable).bitmap
        return image.getPixel(image.width / 2, image.height / 2)
    }

    private fun Notification.pictureColor(): Int {
        val picture = extras.parcelable<Bitmap>(Notification.EXTRA_PICTURE)!!
        return picture.getPixel(picture.width / 2, picture.height / 2)
    }
}
