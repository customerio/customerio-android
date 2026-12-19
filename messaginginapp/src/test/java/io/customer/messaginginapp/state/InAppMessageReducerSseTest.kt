package io.customer.messaginginapp.state

import io.customer.messaginginapp.gist.data.listeners.QueueFetchKey
import io.customer.messaginginapp.gist.data.model.Message
import io.customer.messaginginapp.testutils.core.JUnitTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class InAppMessageReducerSseTest : JUnitTest() {

    @Test
    fun testSetSseEnabled_givenFalseState_thenSetsSseEnabledToTrue() {
        val initialState = InAppMessagingState(sseEnabled = false)
        val action = InAppMessagingAction.SetSseEnabled(true)

        val newState = inAppMessagingReducer(initialState, action)

        assertTrue(newState.sseEnabled)
    }

    @Test
    fun testSetSseEnabled_givenTrueState_thenSetsSseEnabledToFalse() {
        val initialState = InAppMessagingState(sseEnabled = true)
        val action = InAppMessagingAction.SetSseEnabled(false)

        val newState = inAppMessagingReducer(initialState, action)

        assertFalse(newState.sseEnabled)
    }

    @Test
    fun testSetSseEnabled_givenStateWithOtherProperties_thenPreservesOtherStateProperties() {
        val initialState = InAppMessagingState(
            siteId = "test-site",
            userId = "test-user",
            pollInterval = 300_000L,
            sseEnabled = false
        )
        val action = InAppMessagingAction.SetSseEnabled(true)

        val newState = inAppMessagingReducer(initialState, action)

        assertEquals("test-site", newState.siteId)
        assertEquals("test-user", newState.userId)
        assertEquals(300_000L, newState.pollInterval)
        assertTrue(newState.sseEnabled)
    }

    @Test
    fun testReset_givenSseEnabledTrue_thenResetsSseEnabledToFalse() {
        val initialState = InAppMessagingState(sseEnabled = true)
        val action = InAppMessagingAction.Reset

        val newState = inAppMessagingReducer(initialState, action)

        assertFalse(newState.sseEnabled)
    }

    @Test
    fun testProcessMessageQueue_givenSnapshotFromPreviousUsersStream_thenQueueAndRevisionUnchanged() {
        val initialState = userBState()
        val action = snapshotFrom(QueueFetchKey(userToken = "user-a", isAnonymous = false, sessionId = "session-a"))

        val newState = inAppMessagingReducer(initialState, action)

        assertEquals(listOf("b-1"), newState.messagesInQueue.map { it.queueId })
        assertEquals(2L, newState.sseMessageRevision)
    }

    @Test
    fun testProcessMessageQueue_givenSnapshotFromSameUsersStreamBeforeReset_thenQueueAndRevisionUnchanged() {
        val initialState = userBState()
        val action = snapshotFrom(QueueFetchKey(userToken = "user-b", isAnonymous = false, sessionId = "session-a"))

        val newState = inAppMessagingReducer(initialState, action)

        assertEquals(listOf("b-1"), newState.messagesInQueue.map { it.queueId })
        assertEquals(2L, newState.sseMessageRevision)
    }

    @Test
    fun testProcessMessageQueue_givenSnapshotFromCurrentStream_thenReplacesQueueAndBumpsRevision() {
        val initialState = userBState()
        val action = snapshotFrom(QueueFetchKey.from(initialState))

        val newState = inAppMessagingReducer(initialState, action)

        assertEquals(listOf("snapshot-1"), newState.messagesInQueue.map { it.queueId })
        assertEquals(3L, newState.sseMessageRevision)
    }

    private fun userBState() = InAppMessagingState(
        userId = "user-b",
        sessionId = "session-b",
        messagesInQueue = setOf(Message(queueId = "b-1")),
        sseMessageRevision = 2
    )

    private fun snapshotFrom(streamKey: QueueFetchKey?) = InAppMessagingAction.ProcessMessageQueue(
        messages = listOf(Message(queueId = "snapshot-1")),
        isSseSnapshot = true,
        streamKey = streamKey
    )
}
