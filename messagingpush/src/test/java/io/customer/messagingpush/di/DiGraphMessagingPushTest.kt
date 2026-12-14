package io.customer.messagingpush.di

import io.customer.messagingpush.testutils.core.JUnitTest
import io.customer.sdk.core.di.SDKComponent
import org.amshove.kluent.shouldBe
import org.junit.jupiter.api.Test

class DiGraphMessagingPushTest : JUnitTest() {

    @Test
    fun fcmTokenProvider_givenRequestedOnEachInit_expectSameInstance() {
        val first = SDKComponent.android().fcmTokenProvider
        val second = SDKComponent.android().fcmTokenProvider

        second shouldBe first
    }
}
