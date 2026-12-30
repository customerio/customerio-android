package io.customer.messaginginapp.reservedactions

import android.app.Activity
import io.customer.commontest.extensions.assertCalledNever
import io.customer.commontest.extensions.assertCalledOnce
import io.customer.messaginginapp.gist.data.model.Message
import io.mockk.mockk
import org.amshove.kluent.shouldBeNull
import org.amshove.kluent.shouldNotBeNull
import org.junit.jupiter.api.Test

/** Which push permission action each reserved link runs. */
class PushPermissionRoutingTest {
    private val pushPermission: PushPermissionController = mockk(relaxed = true)
    private val activity: Activity = mockk(relaxed = true)
    private val router = ReservedActionRouter(pushPermission)

    private fun prepare(link: String) =
        router.prepare(requireNotNull(ReservedActionParser.parse(link)), Message(messageId = "message-1"))

    @Test
    fun prepare_givenRequestPushPermission_expectAskedOnlyWhenTheWorkRuns() {
        val work = prepare("customerio://request-push-permission").shouldNotBeNull()
        assertCalledNever { pushPermission.requestPermission(any()) }

        work(activity)

        assertCalledOnce { pushPermission.requestPermission(activity) }
    }

    @Test
    fun prepare_givenWrappedOpenNotificationSettings_expectSettingsOpened() {
        prepare("gist://loadPage?url=customerio://open-notification-settings").shouldNotBeNull().invoke(null)

        assertCalledOnce { pushPermission.openNotificationSettings(null) }
        assertCalledNever { pushPermission.requestPermission(any()) }
    }

    @Test
    fun prepare_givenUnknownAction_expectNull() {
        prepare("customerio://unknown-action").shouldBeNull()
    }
}
