package io.customer.sdk.core.identity

import io.customer.commontest.core.JUnit5Test
import java.util.Base64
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

    @Test
    fun freshTokenFor_givenTokenExpiringWithinAMinute_expectProviderTokenSentAndListenersTold() {
        val store = UserJwtStore(now = { 1_000_000L })
        val expiring = jwt(uid = "alex", expSeconds = 1_030)
        val fresh = jwt(uid = "alex", expSeconds = 4_600)
        store.set(UserJwtStore.Entry("alex", expiring))
        val fetchedFor = mutableListOf<String>()
        store.provider = UserJwtProvider { fetchedFor += it; fresh }
        val received = mutableListOf<UserJwtStore.Entry?>()
        store.addListener { received += it }

        store.freshTokenFor("alex") shouldBeEqualTo fresh

        fetchedFor shouldBeEqualTo listOf("alex")
        store.current shouldBeEqualTo UserJwtStore.Entry("alex", fresh)
        received shouldBeEqualTo listOf(UserJwtStore.Entry("alex", fresh))
    }

    @Test
    fun freshTokenFor_givenTokenFarFromExpiry_expectProviderNotAsked() {
        val store = UserJwtStore(now = { 1_000_000L })
        val token = jwt(uid = "alex", expSeconds = 1_100)
        store.set(UserJwtStore.Entry("alex", token))
        store.provider = UserJwtProvider { error("not expected") }

        store.freshTokenFor("alex") shouldBeEqualTo token
    }

    @Test
    fun freshTokenFor_givenEarlierUsersTokenRefreshed_expectCurrentUserUnchanged() {
        val store = UserJwtStore(now = { 1_000_000L })
        val alexExpiring = jwt(uid = "alex", expSeconds = 1_010)
        val alexFresh = jwt(uid = "alex", expSeconds = 4_600)
        val bea = UserJwtStore.Entry("bea", jwt(uid = "bea", expSeconds = 4_600))
        store.set(UserJwtStore.Entry("alex", alexExpiring))
        store.set(bea)
        store.provider = UserJwtProvider { alexFresh }

        store.freshTokenFor("alex") shouldBeEqualTo alexFresh

        store.current shouldBeEqualTo bea
    }

    @Test
    fun freshTokenFor_givenProviderReturnsAnotherUsersToken_expectTokenKeptAndNoRetryForHalfAMinute() {
        var nowMillis = 1_000_000L
        val store = UserJwtStore(now = { nowMillis })
        val expiring = jwt(uid = "alex", expSeconds = 1_010)
        store.set(UserJwtStore.Entry("alex", expiring))
        var calls = 0
        store.provider = UserJwtProvider { calls++; jwt(uid = "bea", expSeconds = 4_600) }

        store.freshTokenFor("alex") shouldBeEqualTo expiring
        nowMillis += 29_000
        store.freshTokenFor("alex") shouldBeEqualTo expiring
        calls shouldBeEqualTo 1

        nowMillis += 2_000
        store.freshTokenFor("alex")
        calls shouldBeEqualTo 2
    }

    // The SDK reads the claims without verifying the signature, so these tokens aren't signed.
    private fun jwt(uid: String, expSeconds: Long): String {
        val b64 = Base64.getUrlEncoder().withoutPadding()
        val claims = """{"sub":"cio_ab","uid":"$uid","exp":$expSeconds}"""
        return b64.encodeToString("""{"alg":"RS256"}""".toByteArray()) + "." +
            b64.encodeToString(claims.toByteArray()) + ".c2ln"
    }
}
