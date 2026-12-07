package io.customer.sdk.core.identity

import io.customer.commontest.core.JUnit5Test
import org.amshove.kluent.shouldBeEqualTo
import org.amshove.kluent.shouldBeNull
import org.junit.jupiter.api.Test

class UserJwtStoreTest : JUnit5Test() {

    @Test
    fun set_givenNewerTokenSetDuringANotification_everyListenerEndsOnTheNewerToken() {
        val store = UserJwtStore()
        val older = UserJwtStore.Entry("alex", "jwt-1")
        val newer = UserJwtStore.Entry("alex", "jwt-2")
        store.addListener { if (it == older) store.set(newer) }
        val received = mutableListOf<UserJwtStore.Entry?>()
        store.addListener { received += it }

        store.set(older)

        received.last() shouldBeEqualTo newer
        store.current shouldBeEqualTo newer
    }

    @Test
    fun tokenFor_givenSwitchToAnotherUser_expectEarlierUsersLatestTokenKept() {
        val store = UserJwtStore()
        store.set(UserJwtStore.Entry("alex", "jwt-1"))
        store.set(UserJwtStore.Entry("alex", "jwt-2"))

        store.set(UserJwtStore.Entry("bea", "jwt-3"))

        store.tokenFor("alex") shouldBeEqualTo "jwt-2"
        store.tokenFor("bea") shouldBeEqualTo "jwt-3"
    }

    @Test
    fun tokenFor_givenTokenCleared_expectNoTokens() {
        val store = UserJwtStore()
        store.set(UserJwtStore.Entry("alex", "jwt-1"))

        store.set(null)

        store.tokenFor("alex").shouldBeNull()
        store.hasTokens shouldBeEqualTo false
    }
}
