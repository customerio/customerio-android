package io.customer.messaginginapp

import android.app.Activity
import io.customer.commontest.config.TestConfig
import io.customer.commontest.config.testConfigurationDefault
import io.customer.commontest.extensions.attachToSDKComponent
import io.customer.messaginginapp.gist.presentation.hostwindow.HostActivityTracker
import io.customer.messaginginapp.reservedactions.ResumedActivityTracker
import io.customer.messaginginapp.testutils.core.IntegrationTest
import io.customer.messaginginapp.type.ModalPresentation
import io.customer.sdk.core.util.Logger
import io.mockk.mockk
import io.mockk.verify
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The host activity tracker is only wired in when the host chose [ModalPresentation.HOST_WINDOW], so the
 * default presentation adds no activity lifecycle callbacks (MBL-2812).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ModalPresentationStartupTest : IntegrationTest() {
    private val tracker = mockk<HostActivityTracker>(relaxed = true)
    private val resumedTracker = mockk<ResumedActivityTracker>(relaxed = true)

    override fun setup(testConfig: TestConfig) {
        super.setup(
            testConfigurationDefault {
                diGraph {
                    sdk {
                        overrideDependency<Logger>(mockk(relaxed = true))
                        overrideDependency<HostActivityTracker>(tracker)
                        overrideDependency<ResumedActivityTracker>(resumedTracker)
                    }
                }
            }
        )
    }

    private fun module(modalPresentation: ModalPresentation) = ModuleMessagingInApp(
        MessagingInAppModuleConfig.Builder(siteId = "test-site").setModalPresentation(modalPresentation).build()
    ).also { it.attachToSDKComponent() }

    @Test
    fun initialize_givenActivityPresentation_expectHostActivityTrackerUntouched() {
        module(ModalPresentation.ACTIVITY).initialize()

        verify(exactly = 0) { tracker.listener = any() }
    }

    @Test
    fun initialize_givenHostWindowPresentation_expectPresenterListeningToTracker() {
        module(ModalPresentation.HOST_WINDOW).initialize()

        verify(exactly = 1) { tracker.listener = any() }
    }

    @Test
    fun seedHostActivity_givenHostWindowPresentation_expectTrackerSeeded() {
        val module = module(ModalPresentation.HOST_WINDOW)
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()

        module.seedHostActivity(activity)

        verify(exactly = 1) { tracker.seed(activity) }
        verify(exactly = 1) { resumedTracker.seed(activity) }
    }

    @Test
    fun seedHostActivity_givenActivityPresentation_expectOnlyResumedActivityTrackerSeeded() {
        val module = module(ModalPresentation.ACTIVITY)
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()

        module.seedHostActivity(activity)

        verify(exactly = 0) { tracker.seed(any()) }
        // The push primer skip rule reads the rationale flag from it in every presentation
        verify(exactly = 1) { resumedTracker.seed(activity) }
    }
}
