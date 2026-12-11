package io.customer.messaginginapp.inbox

import io.customer.commontest.config.TestConfig
import io.customer.commontest.config.testConfigurationDefault
import io.customer.commontest.core.TestConstants
import io.customer.commontest.extensions.attachToSDKComponent
import io.customer.commontest.extensions.flushCoroutines
import io.customer.commontest.util.DispatchersProviderStub
import io.customer.commontest.util.ScopeProviderStub
import io.customer.messaginginapp.MessagingInAppModuleConfig
import io.customer.messaginginapp.ModuleMessagingInApp
import io.customer.messaginginapp.di.inAppMessagingManager
import io.customer.messaginginapp.gist.GistEnvironment
import io.customer.messaginginapp.gist.data.listeners.GistQueue
import io.customer.messaginginapp.gist.data.listeners.QueueFetchKey
import io.customer.messaginginapp.gist.data.listeners.QueueMessageList
import io.customer.messaginginapp.gist.data.model.InboxMessage
import io.customer.messaginginapp.gist.data.model.Message
import io.customer.messaginginapp.state.FailedInboxDelete
import io.customer.messaginginapp.state.InAppMessagingAction
import io.customer.messaginginapp.state.InAppMessagingManager
import io.customer.messaginginapp.testutils.core.IntegrationTest
import io.customer.messaginginapp.testutils.extension.createInboxMessage
import io.customer.sdk.communication.Event
import io.customer.sdk.communication.EventBus
import io.customer.sdk.communication.EventBusImpl
import io.customer.sdk.core.di.SDKComponent
import io.customer.sdk.core.util.DispatchersProvider
import io.customer.sdk.core.util.ScopeProvider
import io.customer.sdk.events.Metric
import java.util.Date
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import org.amshove.kluent.shouldBeEqualTo
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Counts, the unopened-count listener and mark-all-opened on the public [NotificationInbox].
 * Counting rule: total is the size of what getMessages(topic) returns, unopened is that list
 * filtered to opened == false.
 */
@RunWith(RobolectricTestRunner::class)
class NotificationInboxCountsTest : IntegrationTest() {

    private val scopeProviderStub = ScopeProviderStub.Standard()
    private val dispatchersProviderStub = DispatchersProviderStub()
    private val recordingGistQueue = RecordingGistQueue()
    private val recordingEventBus = RecordingEventBus()

    private lateinit var manager: InAppMessagingManager
    private lateinit var inbox: NotificationInbox

    override fun setup(testConfig: TestConfig) {
        super.setup(
            testConfigurationDefault {
                diGraph {
                    sdk {
                        overrideDependency<ScopeProvider>(scopeProviderStub)
                        overrideDependency<DispatchersProvider>(dispatchersProviderStub)
                        overrideDependency<GistQueue>(recordingGistQueue)
                        overrideDependency<EventBus>(recordingEventBus)
                    }
                }
            } + testConfig
        )
        val module = ModuleMessagingInApp(
            config = MessagingInAppModuleConfig.Builder(siteId = TestConstants.Keys.SITE_ID).build()
        ).attachToSDKComponent()
        manager = SDKComponent.inAppMessagingManager
        inbox = module.inbox()
        manager.dispatch(
            InAppMessagingAction.Initialize(siteId = "site", dataCenter = "us", environment = GistEnvironment.PROD)
        )
        manager.dispatch(InAppMessagingAction.SetUserIdentifier("user-a"))
    }

    override fun teardown() {
        manager.dispatch(InAppMessagingAction.Reset)
        super.teardown()
    }

    private fun setInbox(vararg messages: InboxMessage) {
        manager.dispatch(InAppMessagingAction.ProcessInboxMessages(messages.toList()))
    }

    private fun flush() = flushCoroutines(scopeProviderStub.inAppLifecycleScope)

    // region counts

    @Test
    fun getCounts_givenMixedMessages_expectTotalAndUnopened() = runTest {
        setInbox(
            createInboxMessage(queueId = "q1", opened = false),
            createInboxMessage(queueId = "q2", opened = true),
            createInboxMessage(queueId = "q3", opened = false)
        )

        inbox.getTotalCount() shouldBeEqualTo 3
        inbox.getUnopenedCount() shouldBeEqualTo 2
    }

    @Test
    fun getCounts_givenMissingOpenedFlag_expectCountedAsUnopened() = runTest {
        setInbox(createInboxMessage(queueId = "q1", opened = null))

        inbox.getUnopenedCount() shouldBeEqualTo 1
    }

    @Test
    fun getCounts_givenTopic_expectSameCaseInsensitiveMatchingAsGetMessages() = runTest {
        setInbox(
            createInboxMessage(queueId = "q1", topics = listOf("Promotions"), opened = false),
            createInboxMessage(queueId = "q2", topics = listOf("promotions", "news"), opened = true),
            createInboxMessage(queueId = "q3", topics = listOf("news"), opened = false),
            createInboxMessage(queueId = "q4", topics = emptyList(), opened = false)
        )

        inbox.getTotalCount("promotions") shouldBeEqualTo 2
        inbox.getUnopenedCount("PROMOTIONS") shouldBeEqualTo 1
        inbox.getTotalCount("missing") shouldBeEqualTo 0
        inbox.getTotalCount("promotions") shouldBeEqualTo inbox.getMessages("promotions").size
    }

    @Test
    fun getCounts_givenExpiredMessage_expectLeftOutButStillListed() = runTest {
        setInbox(
            createInboxMessage(queueId = "old", expiry = Date(1_000), opened = false),
            createInboxMessage(queueId = "current", expiry = Date(System.currentTimeMillis() + 3_600_000), opened = false),
            createInboxMessage(queueId = "forever", opened = false)
        )

        inbox.getMessages().size shouldBeEqualTo 3
        inbox.getTotalCount() shouldBeEqualTo 2
        inbox.getUnopenedCount() shouldBeEqualTo 2
    }

    @Test
    fun getCounts_givenEmptyInbox_expectZero() = runTest {
        inbox.getTotalCount() shouldBeEqualTo 0
        inbox.getUnopenedCount() shouldBeEqualTo 0
    }

    @Test
    fun fetchCounts_givenCallbacks_expectPlainIntDelivered() = runTest {
        setInbox(
            createInboxMessage(queueId = "q1", topics = listOf("a"), opened = false),
            createInboxMessage(queueId = "q2", topics = listOf("b"), opened = true)
        )
        val results = CopyOnWriteArrayList<Pair<String, Int>>()

        inbox.fetchTotalCount { results.add("total" to it) }
        inbox.fetchTotalCount("b") { results.add("totalB" to it) }
        inbox.fetchUnopenedCount { results.add("unopened" to it) }
        inbox.fetchUnopenedCount("b") { results.add("unopenedB" to it) }
        flush()

        results.sortedBy { it.first } shouldBeEqualTo listOf("total" to 2, "totalB" to 1, "unopened" to 1, "unopenedB" to 0)
    }

    // endregion

    // region unopened count listener

    private class RecordingCountListener : NotificationInboxUnopenedCountListener {
        val counts = CopyOnWriteArrayList<Int>()
        override fun onUnopenedCountChanged(count: Int) {
            counts.add(count)
        }
    }

    @Test
    fun addUnopenedCountListener_givenListenerAdded_expectCurrentCountImmediately() {
        setInbox(createInboxMessage(queueId = "q1", opened = false), createInboxMessage(queueId = "q2", opened = true))
        flush()
        val listener = RecordingCountListener()

        inbox.addUnopenedCountListener(listener)

        listener.counts shouldBeEqualTo listOf(1)
    }

    @Test
    fun addUnopenedCountListener_givenExpiredMessage_expectLeftOut() {
        setInbox(createInboxMessage(queueId = "old", expiry = Date(1_000), opened = false), createInboxMessage(queueId = "q1", opened = false))
        flush()
        val listener = RecordingCountListener()

        inbox.addUnopenedCountListener(listener)

        listener.counts shouldBeEqualTo listOf(1)
    }

    @Test
    fun addUnopenedCountListener_givenMessageExpiresBeforeQueuedUpdateIsDelivered_expectNoStaleCount() {
        // Main only runs when the test advances it, so an inbox update's delivery stays queued.
        val main = StandardTestDispatcher()
        var now = 1_000_000L
        val queuedInbox = NotificationInbox(
            logger = SDKComponent.logger,
            coroutineScope = CoroutineScope(main),
            dispatchersProvider = QueuedMainDispatchers(main),
            inAppMessagingManager = manager,
            clock = { Date(now) }
        )
        val listener = RecordingCountListener()
        queuedInbox.addUnopenedCountListener(listener)
        setInbox(createInboxMessage(queueId = "q1", expiry = Date(now + 100), opened = false))
        flush()
        // Live by the fake clock, so the inbox reads that clock rather than the real time.
        runBlocking { queuedInbox.getUnopenedCount() } shouldBeEqualTo 1
        now += 200
        // The message has expired; the app adds the listener again, for example on foreground.
        queuedInbox.addUnopenedCountListener(listener)

        main.scheduler.advanceUntilIdle()

        listener.counts shouldBeEqualTo listOf(0, 0)
    }

    private class QueuedMainDispatchers(override val main: CoroutineDispatcher) : DispatchersProvider {
        override val background: CoroutineDispatcher = UnconfinedTestDispatcher()
        override val default: CoroutineDispatcher = UnconfinedTestDispatcher()
    }

    @Test
    fun addUnopenedCountListener_givenInboxChanges_expectCallbackOnlyWhenCountChanges() {
        val q1 = createInboxMessage(queueId = "q1", opened = false)
        setInbox(q1)
        flush()
        val listener = RecordingCountListener()
        inbox.addUnopenedCountListener(listener)

        // An opened arrival changes the list but not the unopened count.
        setInbox(q1, createInboxMessage(queueId = "q2", opened = true))
        flush()
        // A new unopened arrival changes the count.
        setInbox(q1, createInboxMessage(queueId = "q2", opened = true), createInboxMessage(queueId = "q3", opened = false))
        flush()
        inbox.markMessageOpened(q1)
        flush()

        listener.counts shouldBeEqualTo listOf(1, 2, 1)
    }

    @Test
    fun addUnopenedCountListener_givenTopic_expectOnlyMatchingMessagesCounted() {
        val listener = RecordingCountListener()
        inbox.addUnopenedCountListener(listener, "promotions")

        setInbox(
            createInboxMessage(queueId = "q1", topics = listOf("Promotions"), opened = false),
            createInboxMessage(queueId = "q2", topics = listOf("news"), opened = false)
        )
        flush()

        listener.counts shouldBeEqualTo listOf(0, 1)
    }

    @Test
    fun addUnopenedCountListener_givenReset_expectZero() {
        setInbox(createInboxMessage(queueId = "q1", opened = false))
        flush()
        val listener = RecordingCountListener()
        inbox.addUnopenedCountListener(listener)

        manager.dispatch(InAppMessagingAction.Reset)
        flush()

        listener.counts shouldBeEqualTo listOf(1, 0)
    }

    @Test
    fun removeUnopenedCountListener_givenRemovedAfterDeliveryWasPrepared_expectNoCallback() {
        val removed = RecordingCountListener()
        // Registered first, so it is called first in the same delivery batch and removes the other.
        val remover = NotificationInboxUnopenedCountListener { count ->
            if (count == 1) inbox.removeUnopenedCountListener(removed)
        }
        inbox.addUnopenedCountListener(remover)
        inbox.addUnopenedCountListener(removed)

        setInbox(createInboxMessage(queueId = "q1", opened = false))
        flush()

        removed.counts shouldBeEqualTo listOf(0)
    }

    @Test
    fun addUnopenedCountListener_givenEarlierListenerMarksMessageOpened_expectLaterListenerGetsNoStaleCount() = runTest {
        val q1 = createInboxMessage(queueId = "q1", opened = false)
        val later = RecordingCountListener()
        // Registered first, so it is called first in the same delivery batch and opens the message.
        val opener = NotificationInboxUnopenedCountListener { count ->
            if (count == 1) inbox.markMessageOpened(q1)
        }
        inbox.addUnopenedCountListener(opener)
        inbox.addUnopenedCountListener(later)

        setInbox(q1)
        flush()

        later.counts shouldBeEqualTo listOf(0)
        inbox.getUnopenedCount() shouldBeEqualTo 0
    }

    @Test
    fun addUnopenedCountListener_givenSameListenerAndTopicTwice_expectOneCallbackPerChange() {
        val listener = RecordingCountListener()
        inbox.addUnopenedCountListener(listener)
        inbox.addUnopenedCountListener(listener)

        setInbox(createInboxMessage(queueId = "q1", opened = false))
        flush()

        // Each add reports the current count; the change is reported once.
        listener.counts shouldBeEqualTo listOf(0, 0, 1)
    }

    @Test
    fun addUnopenedCountListener_givenThrowingListener_expectOtherListenersStillNotified() {
        val throwing = NotificationInboxUnopenedCountListener { error("boom") }
        val listener = RecordingCountListener()
        inbox.addUnopenedCountListener(throwing)
        inbox.addUnopenedCountListener(listener)

        setInbox(createInboxMessage(queueId = "q1", opened = false))
        flush()

        listener.counts shouldBeEqualTo listOf(0, 1)
    }

    // endregion

    // region mark all opened

    @Test
    fun markAllMessagesOpened_givenMixedMessages_expectEachUnopenedMarkedOnceWithMetric() = runTest {
        setInbox(
            createInboxMessage(queueId = "q1", deliveryId = "d1", opened = false),
            createInboxMessage(queueId = "q2", deliveryId = "d2", opened = true),
            createInboxMessage(queueId = "q3", deliveryId = "d3", opened = false)
        )

        inbox.markAllMessagesOpened()

        // Local state is updated by the time the call returns.
        inbox.getUnopenedCount() shouldBeEqualTo 0
        inbox.getTotalCount() shouldBeEqualTo 3
        recordingGistQueue.openedCalls.sortedBy { it.first } shouldBeEqualTo listOf("q1" to true, "q3" to true)
        recordingEventBus.openedMetricDeliveryIds.sorted() shouldBeEqualTo listOf("d1", "d3")
    }

    @Test
    fun markAllMessagesOpened_givenExpiredMessage_expectLeftUnopenedWithNoServerCallOrMetric() = runTest {
        setInbox(
            createInboxMessage(queueId = "old", deliveryId = "d-old", expiry = Date(1_000), opened = false),
            createInboxMessage(queueId = "q1", deliveryId = "d1", opened = false)
        )

        inbox.markAllMessagesOpened()

        inbox.getMessages().first { it.queueId == "old" }.opened shouldBeEqualTo false
        recordingGistQueue.openedCalls shouldBeEqualTo listOf("q1" to true)
        recordingEventBus.openedMetricDeliveryIds shouldBeEqualTo listOf("d1")
    }

    @Test
    fun markAllMessagesOpened_givenMessageExpiresDuringCall_expectItLeftUnopened() = runTest {
        setInbox(createInboxMessage(queueId = "q1", opened = false), createInboxMessage(queueId = "q2", opened = false))
        // A refresh in the same session, while the first message is being marked, brings both back
        // with an expiry that has passed.
        recordingGistQueue.onLogOpened = {
            if (recordingGistQueue.openedCalls.size == 1) {
                setInbox(
                    createInboxMessage(queueId = "q1", expiry = Date(1_000), opened = false),
                    createInboxMessage(queueId = "q2", expiry = Date(1_000), opened = false)
                )
            }
        }

        inbox.markAllMessagesOpened()

        recordingGistQueue.openedCalls.size shouldBeEqualTo 1
    }

    @Test
    fun markAllMessagesOpened_givenTopic_expectOnlyMatchingMessagesMarked() = runTest {
        setInbox(
            createInboxMessage(queueId = "q1", topics = listOf("Promotions"), opened = false),
            createInboxMessage(queueId = "q2", topics = listOf("news"), opened = false)
        )

        inbox.markAllMessagesOpened("promotions")

        recordingGistQueue.openedCalls shouldBeEqualTo listOf("q1" to true)
        inbox.getUnopenedCount("news") shouldBeEqualTo 1
    }

    @Test
    fun markAllMessagesOpened_givenNoUnopenedMessages_expectNoServerCalls() = runTest {
        setInbox(createInboxMessage(queueId = "q1", opened = true))

        inbox.markAllMessagesOpened()

        recordingGistQueue.openedCalls shouldBeEqualTo emptyList()
    }

    @Test
    fun markAllMessagesOpened_givenMessageArrivesDuringCall_expectArrivalLeftUnopened() = runTest {
        val q1 = createInboxMessage(queueId = "q1", opened = false)
        val q2 = createInboxMessage(queueId = "q2", opened = false)
        val late = createInboxMessage(queueId = "late", opened = false)
        setInbox(q1, q2)
        // A poll lands while the first message is being marked.
        recordingGistQueue.onLogOpened = {
            if (recordingGistQueue.openedCalls.size == 1) {
                setInbox(q1, q2, late)
            }
        }

        inbox.markAllMessagesOpened()

        recordingGistQueue.openedCalls.map { it.first }.sorted() shouldBeEqualTo listOf("q1", "q2")
        inbox.getUnopenedCount() shouldBeEqualTo 1
    }

    @Test
    fun markAllMessagesOpened_givenLogoutAndNewUserMidCall_expectNothingMarkedForNewUser() = runTest {
        setInbox(createInboxMessage(queueId = "a1", opened = false), createInboxMessage(queueId = "a2", opened = false))
        recordingGistQueue.onLogOpened = {
            if (recordingGistQueue.openedCalls.size == 1) {
                manager.dispatch(InAppMessagingAction.Reset)
                manager.dispatch(InAppMessagingAction.SetUserIdentifier("user-b"))
                setInbox(createInboxMessage(queueId = "b1", opened = false))
            }
        }

        inbox.markAllMessagesOpened()

        recordingGistQueue.openedCalls.size shouldBeEqualTo 1
        inbox.getUnopenedCount() shouldBeEqualTo 1
    }

    @Test
    fun markAllMessagesOpened_givenSameUserLogsOutAndBackInMidCall_expectStopsWithoutMarkingReloadedMessages() = runTest {
        val a1 = createInboxMessage(queueId = "a1", opened = false)
        val a2 = createInboxMessage(queueId = "a2", opened = false)
        setInbox(a1, a2)
        // The same user's next poll returns the remaining message with the same queue ID.
        recordingGistQueue.onLogOpened = {
            if (recordingGistQueue.openedCalls.size == 1) {
                manager.dispatch(InAppMessagingAction.Reset)
                manager.dispatch(InAppMessagingAction.SetUserIdentifier("user-a"))
                setInbox(a2)
            }
        }

        inbox.markAllMessagesOpened()

        recordingGistQueue.openedCalls.size shouldBeEqualTo 1
        inbox.getUnopenedCount() shouldBeEqualTo 1
    }

    // endregion

    @Test
    fun javaCaller_givenMixedMessages_expectCountsListenerAndMarkAllWork() {
        setInbox(
            createInboxMessage(queueId = "q1", topics = listOf("news"), opened = false),
            createInboxMessage(queueId = "q2", topics = listOf("other"), opened = false)
        )
        flush()
        val results = CopyOnWriteArrayList<String>()

        val listener = NotificationInboxJavaCaller.run(inbox, results)
        flush()
        NotificationInboxJavaCaller.remove(inbox, listener)

        // The listener got 2 (all) and 1 (news) on add, then 0 for each once the scope ran.
        // The fetch callbacks also run on the scope, so they see the state after mark-all.
        results.sorted() shouldBeEqualTo listOf(
            "listener=0",
            "listener=0",
            "listener=1",
            "listener=2",
            "total=2",
            "totalNews=1",
            "unopened=0",
            "unopenedNullTopic=0"
        )
        recordingGistQueue.openedCalls.map { it.first }.sorted() shouldBeEqualTo listOf("q1", "q2")
    }

    /** Records the per-message opened calls the middleware makes, instead of sending them. */
    private class RecordingGistQueue : GistQueue {
        val openedCalls = CopyOnWriteArrayList<Pair<String, Boolean>>()
        var onLogOpened: (String) -> Unit = {}

        override fun logOpenedStatus(message: InboxMessage, opened: Boolean) {
            openedCalls.add(message.queueId to opened)
            onLogOpened(message.queueId)
        }

        override fun fetchUserMessages(mustBeFresh: Boolean) = Unit
        override fun logView(message: Message) = Unit
        override fun logDeleted(message: InboxMessage) = Unit
        override fun retryDelete(failedDelete: FailedInboxDelete) = Unit
        override fun cacheSseMessages(list: QueueMessageList, messagesJson: String, streamKey: QueueFetchKey) = Unit
        override val httpClient: OkHttpClient get() = error("not used")
        override val baseUrl: String get() = error("not used")
    }

    /** Real event bus that also records the opened metrics published. */
    private class RecordingEventBus(private val delegate: EventBus = EventBusImpl()) : EventBus by delegate {
        val openedMetricDeliveryIds = CopyOnWriteArrayList<String>()

        override fun publish(event: Event) {
            if (event is Event.TrackInAppMetricEvent && event.event == Metric.Opened) {
                openedMetricDeliveryIds.add(event.deliveryID)
            }
            delegate.publish(event)
        }
    }
}
