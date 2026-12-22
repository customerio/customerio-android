package io.customer.messagingpush.livenotification

import io.customer.messagingpush.testutils.core.IntegrationTest
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import org.amshove.kluent.shouldBeEmpty
import org.amshove.kluent.shouldBeEqualTo
import org.amshove.kluent.shouldBeFalse
import org.amshove.kluent.shouldBeNull
import org.amshove.kluent.shouldBeTrue
import org.amshove.kluent.shouldContainSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
internal class LiveNotificationStoreTest : IntegrationTest() {

    private val store by lazy { LiveNotificationStore(contextMock) }

    @Test
    fun registrationSignature_setGetClear() {
        store.registrationSignature("type-a").shouldBeNull()

        store.setRegistrationSignature("type-a", "tok|user")
        store.setRegistrationSignature("type-b", "tok|user")

        store.registrationSignature("type-a") shouldBeEqualTo "tok|user"

        store.clearRegistrations()

        store.registrationSignature("type-a").shouldBeNull()
        store.registrationSignature("type-b").shouldBeNull()
    }

    @Test
    fun lastTimestamp_setGet() {
        store.lastTimestamp("act-1").shouldBeNull()

        store.setLastTimestamp("act-1", 1_000L)
        store.lastTimestamp("act-1") shouldBeEqualTo 1_000L
    }

    @Test
    fun trimStaleTimestamps_removesEntriesOlderThanTtl() {
        val now = 10_000_000_000L
        val ttl = 1_000L

        // Recorded before the cutoff -> stale.
        store.setLastTimestamp("old", 1L, now = now - ttl - 1)
        // Recorded within the ttl -> kept.
        store.setLastTimestamp("fresh", 2L, now = now - 1)

        store.trimStaleTimestamps(ttlMs = ttl, now = now)

        store.lastTimestamp("old").shouldBeNull()
        store.lastTimestamp("fresh") shouldBeEqualTo 2L
    }

    @Test
    fun activityType_setGetClear() {
        store.activityType("act-1").shouldBeNull()

        store.setActivityType("act-1", "io.customer.livenotifications.segments")
        store.activityType("act-1") shouldBeEqualTo "io.customer.livenotifications.segments"

        store.clearActivityType("act-1")
        store.activityType("act-1").shouldBeNull()
    }

    @Test
    fun expiresAt_setGetClear() {
        store.expiresAt("act-1").shouldBeNull()

        store.setExpiresAt("act-1", 1_800_000_000L)
        store.expiresAt("act-1") shouldBeEqualTo 1_800_000_000L

        store.clearExpiresAt("act-1")
        store.expiresAt("act-1").shouldBeNull()
    }

    @Test
    fun setExpiresAt_givenEndedActivity_isIgnored() {
        store.markEnded("act-1")

        store.setExpiresAt("act-1", 1_800_000_000L)

        store.expiresAt("act-1").shouldBeNull()
    }

    @Test
    fun expiresAt_isRemovedByTheTrimAndByLogout() {
        val now = 10_000_000_000L
        val ttl = 1_000L
        // The only entry for its id, so the trim can't be relying on another one.
        store.setExpiresAt("old", 1L, now = now - ttl - 1)
        store.setExpiresAt("fresh", 2L, now = now - 1)

        store.trimStaleTimestamps(ttlMs = ttl, now = now)

        store.expiresAt("old").shouldBeNull()
        store.expiresAt("fresh") shouldBeEqualTo 2L

        store.clearAllActivities()

        store.expiresAt("fresh").shouldBeNull()
    }

    @Test
    fun trackedActivityIds_andClearAllActivities() {
        store.setActivityType("a1", "type.a")
        store.setActivityType("a2", "type.b")
        store.setLastTimestamp("a1", 5L)

        store.trackedActivityIds() shouldContainSame setOf("a1", "a2")

        store.clearAllActivities()

        store.trackedActivityIds().shouldBeEmpty()
        store.activityType("a1").shouldBeNull()
        store.lastTimestamp("a1").shouldBeNull()
    }

    @Test
    fun trimStaleTimestamps_alsoRemovesPairedActivityType() {
        val now = 10_000_000_000L
        val ttl = 1_000L

        store.setLastTimestamp("old", 1L, now = now - ttl - 1)
        store.setActivityType("old", "io.customer.livenotifications.segments", now = now - ttl - 1)

        store.trimStaleTimestamps(ttlMs = ttl, now = now)

        store.activityType("old").shouldBeNull()
    }

    @Test
    fun trimStaleTimestamps_removesOrphanedActivityTypeWithNoTimestampEntry() {
        // A push that arrives without a `timestamp` records an activity type but no timestamp
        // entry. Reclamation must not key off `ts:` alone, or such ids leak forever and keep
        // inflating trackedActivityIds().
        val now = 10_000_000_000L
        val ttl = 1_000L

        store.setActivityType("orphan", "io.customer.livenotifications.segments", now = now - ttl - 1)
        store.lastTimestamp("orphan").shouldBeNull()

        store.trimStaleTimestamps(ttlMs = ttl, now = now)

        store.activityType("orphan").shouldBeNull()
        store.trackedActivityIds().shouldBeEmpty()
    }

    @Test
    fun trimStaleTimestamps_removesOrphanedEndedMarkerWithNoTimestampEntry() {
        val now = 10_000_000_000L
        val ttl = 1_000L

        store.markEnded("orphan-end", now = now - ttl - 1)

        store.trimStaleTimestamps(ttlMs = ttl, now = now)

        store.isEnded("orphan-end").shouldBeFalse()
    }

    @Test
    fun trimStaleTimestamps_keepsIdWhenAnyEntryIsStillFresh() {
        // The timestamp aged out but the activity was re-rendered recently, so the id is still
        // live: dropping it would lose the ability to cancel it on logout.
        val now = 10_000_000_000L
        val ttl = 1_000L

        store.setLastTimestamp("mixed", 1L, now = now - ttl - 1)
        store.setActivityType("mixed", "io.customer.livenotifications.segments", now = now - 1)

        store.trimStaleTimestamps(ttlMs = ttl, now = now)

        store.activityType("mixed") shouldBeEqualTo "io.customer.livenotifications.segments"
        store.lastTimestamp("mixed") shouldBeEqualTo 1L
    }

    @Test
    fun activityType_givenTypeContainingSeparator_roundTrips() {
        // Types are customer-defined strings, and the stored value is stamped `type|writeTime`,
        // so the split must tolerate a '|' inside the type itself.
        store.setActivityType("act-1", "com.acme.live|weird")

        store.activityType("act-1") shouldBeEqualTo "com.acme.live|weird"
    }

    @Test
    fun markEnded_claimsOnceAndReportsTerminalState() {
        store.isEnded("act-1").shouldBeFalse()

        // First mark wins (claims the terminal transition); repeats return false.
        store.markEnded("act-1").shouldBeTrue()
        store.isEnded("act-1").shouldBeTrue()
        store.markEnded("act-1").shouldBeFalse()
        store.markEnded("act-1").shouldBeFalse()
    }

    @Test
    fun markEnded_givenConcurrentCallers_onlyOneClaimsEachActivity() {
        // An app's end and an expiring render run on different threads. Both winning would let the
        // render clear the expiry the app's final render still needs.
        val callers = 4
        val pool = Executors.newFixedThreadPool(callers)
        try {
            repeat(300) { n ->
                val barrier = CyclicBarrier(callers)
                val claims = (1..callers).map {
                    pool.submit<Boolean> {
                        barrier.await()
                        store.markEnded("act-$n")
                    }
                }
                claims.count { it.get() } shouldBeEqualTo 1
            }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun clearAllActivities_removesEndedMarker() {
        store.markEnded("a1")
        store.setActivityType("a1", "type.a")

        store.clearAllActivities()

        store.isEnded("a1").shouldBeFalse()
    }

    @Test
    fun trimStaleTimestamps_alsoRemovesEndedMarker() {
        val now = 10_000_000_000L
        val ttl = 1_000L

        store.setLastTimestamp("old", 1L, now = now - ttl - 1)
        store.markEnded("old", now = now - ttl - 1)

        store.trimStaleTimestamps(ttlMs = ttl, now = now)

        store.isEnded("old").shouldBeFalse()
    }

    @Test
    fun migrate_clearsOldNamespaceRegistrationsAndKeepsNewOnes() {
        // Legacy registrations recorded under the old `io.customer.liveactivities.*` namespace...
        store.setRegistrationSignature("io.customer.liveactivities.deliverytracking", "tok|user")
        store.setRegistrationSignature("io.customer.liveactivities.auctionbid", "tok|user")
        // ...alongside new-namespace and custom-type registrations that must survive.
        store.setRegistrationSignature("io.customer.livenotifications.segments", "tok|user")
        store.setRegistrationSignature("com.acme.custom", "tok|user")

        store.migrate()

        store.registrationSignature("io.customer.liveactivities.deliverytracking").shouldBeNull()
        store.registrationSignature("io.customer.liveactivities.auctionbid").shouldBeNull()
        store.registrationSignature("io.customer.livenotifications.segments") shouldBeEqualTo "tok|user"
        store.registrationSignature("com.acme.custom") shouldBeEqualTo "tok|user"
    }

    @Test
    fun migrate_isIdempotentAndSafeWhenNothingStale() {
        store.setRegistrationSignature("io.customer.livenotifications.segments", "tok|user")

        store.migrate()
        store.migrate()

        store.registrationSignature("io.customer.livenotifications.segments") shouldBeEqualTo "tok|user"
    }
}
