package io.customer.messaginginapp.state

import io.customer.commontest.config.TestConfig
import io.customer.commontest.config.testConfigurationDefault
import io.customer.messaginginapp.gist.data.AnonymousMessageManager
import io.customer.messaginginapp.gist.data.listeners.GistQueue
import io.customer.messaginginapp.gist.data.model.Message
import io.customer.messaginginapp.reservedactions.PushPermissionController
import io.customer.messaginginapp.state.MessageBuilderMock.createMessage
import io.customer.messaginginapp.testutils.core.JUnitTest
import io.customer.sdk.core.di.SDKComponent
import io.customer.sdk.core.util.Logger
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import org.amshove.kluent.shouldBeEqualTo
import org.junit.jupiter.api.Test
import org.reduxkotlin.Store

/** How the queue pass and the modal display apply the push primer skip rule. */
class PushPrimerSkipMiddlewareTest : JUnitTest() {
    private val store: Store<InAppMessagingState> = mockk(relaxed = true)
    private val nextFn: (Any) -> Any = mockk(relaxed = true)
    private val pushPermission: PushPermissionController = mockk(relaxed = true)

    private val primer = createMessage(queueId = "primer", priority = 1)
    private val other = createMessage(queueId = "other", priority = 2)

    override fun setup(testConfig: TestConfig) {
        every { store.state } returns InAppMessagingState(siteId = "site", dataCenter = "us", userId = "user")
        super.setup(
            testConfigurationDefault {
                diGraph {
                    sdk {
                        overrideDependency<GistQueue>(mockk(relaxed = true))
                        overrideDependency<Logger>(mockk(relaxed = true))
                        overrideDependency(pushPermission)
                    }
                }
            }
        )
    }

    private fun process(): List<Message> {
        val loaded = mutableListOf<Message>()
        every { store.dispatch(any()) } answers {
            (firstArg<Any>() as? InAppMessagingAction.LoadMessage)?.let { loaded += it.message }
            Unit
        }
        processMessages()(store)(nextFn)(InAppMessagingAction.ProcessMessageQueue(listOf(primer, other)))
        return loaded
    }

    @Test
    fun processMessages_givenSkippedPrimer_expectNextMessageLoadedAndPrimerKeptQueued() {
        every { pushPermission.shouldSkip(primer) } returns true

        val loaded = process()

        loaded shouldBeEqualTo listOf(other)
        val passedOn = slot<Any>()
        verify { nextFn(capture(passedOn)) }
        (passedOn.captured as InAppMessagingAction.ProcessMessageQueue).messages shouldBeEqualTo listOf(primer, other)
    }

    @Test
    fun processMessages_givenPrimerNotSkipped_expectPrimerLoadedFirst() {
        every { pushPermission.shouldSkip(any()) } returns false

        process() shouldBeEqualTo listOf(primer)
    }

    private fun display(message: Message): List<Any> {
        val dispatched = mutableListOf<Any>()
        every { store.state } returns InAppMessagingState(siteId = "site", dataCenter = "us", userId = "user", modalMessageState = ModalMessageState.Loading(message))
        every { store.dispatch(any()) } answers {
            dispatched += firstArg<Any>()
            Unit
        }
        displayModalMessageMiddleware()(store)(nextFn)(InAppMessagingAction.DisplayMessage(message))
        return dispatched
    }

    @Test
    fun display_givenPermissionChangedAfterQueuePass_expectPrimerClosedWithoutDisplayOrMetric() {
        // Queued while the rule still let it through, for example while the system prompt was open
        every { pushPermission.shouldSkip(primer) } returns false
        process() shouldBeEqualTo listOf(primer)

        // The user answers the prompt before the primer finishes loading
        every { pushPermission.shouldSkip(primer) } returns true
        val dispatched = display(primer)

        dispatched shouldBeEqualTo listOf(InAppMessagingAction.DismissMessage(message = primer, shouldLog = false))
        verify(exactly = 0) { nextFn(InAppMessagingAction.DisplayMessage(primer)) }
    }

    @Test
    fun display_givenRuleStillLetsPrimerThrough_expectDisplayForwarded() {
        every { pushPermission.shouldSkip(primer) } returns false

        display(primer) shouldBeEqualTo emptyList()
        verify(exactly = 1) { nextFn(InAppMessagingAction.DisplayMessage(primer)) }
    }

    @Test
    fun display_givenEmbeddedMessage_expectRuleNotApplied() {
        val embedded = createMessage(queueId = "embedded", elementId = "banner")
        every { pushPermission.shouldSkip(any()) } returns true

        display(embedded) shouldBeEqualTo emptyList()
        verify(exactly = 1) { nextFn(InAppMessagingAction.DisplayMessage(embedded)) }
    }

    private val anonymousPrimer = Message(
        messageId = "broadcast-primer",
        queueId = "broadcast-primer",
        properties = mapOf("gist" to mapOf("broadcast" to mapOf("frequency" to mapOf("count" to 1, "delay" to 0))))
    )

    private fun dismiss(shouldLog: Boolean, anonymousMessages: AnonymousMessageManager) {
        SDKComponent.overrideDependency<AnonymousMessageManager>(anonymousMessages)
        gistLoggingMessageMiddleware()(store)(nextFn)(InAppMessagingAction.DismissMessage(message = anonymousPrimer, shouldLog = shouldLog, viaCloseAction = shouldLog))
    }

    @Test
    fun dismiss_givenAnonymousPrimerSkippedAtDisplay_expectNotRecordedAsDismissed() {
        val anonymousMessages: AnonymousMessageManager = mockk(relaxed = true)

        // The display-time skip closes without logging; the broadcast must stay eligible
        dismiss(shouldLog = false, anonymousMessages = anonymousMessages)

        verify(exactly = 0) { anonymousMessages.markAnonymousAsDismissed(any()) }
    }

    @Test
    fun dismiss_givenAnonymousPrimerDismissedByUser_expectRecordedAsDismissed() {
        val anonymousMessages: AnonymousMessageManager = mockk(relaxed = true)

        dismiss(shouldLog = true, anonymousMessages = anonymousMessages)

        verify(exactly = 1) { anonymousMessages.markAnonymousAsDismissed("broadcast-primer") }
    }
}
