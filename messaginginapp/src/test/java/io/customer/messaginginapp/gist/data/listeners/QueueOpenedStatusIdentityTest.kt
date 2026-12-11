package io.customer.messaginginapp.gist.data.listeners

import io.customer.commontest.config.TestConfig
import io.customer.commontest.config.testConfigurationDefault
import io.customer.commontest.extensions.attachToSDKComponent
import io.customer.commontest.extensions.flushCoroutines
import io.customer.commontest.util.ScopeProviderStub
import io.customer.messaginginapp.MessagingInAppModuleConfig
import io.customer.messaginginapp.ModuleMessagingInApp
import io.customer.messaginginapp.di.inAppMessagingManager
import io.customer.messaginginapp.gist.GistEnvironment
import io.customer.messaginginapp.state.InAppMessagingAction
import io.customer.messaginginapp.state.InAppMessagingManager
import io.customer.messaginginapp.testutils.core.IntegrationTest
import io.customer.messaginginapp.testutils.extension.createInboxMessage
import io.customer.sdk.core.di.SDKComponent
import io.customer.sdk.core.util.ScopeProvider
import io.customer.sdk.data.model.Region
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.amshove.kluent.shouldBeEqualTo
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory

/**
 * The opened-status PATCH is sent in a coroutine, after the message was marked. It must be sent as
 * the user who marked it, even if the profile changed in between.
 */
@RunWith(RobolectricTestRunner::class)
class QueueOpenedStatusIdentityTest : IntegrationTest() {
    private val scopes = ScopeProviderStub.Standard()
    private lateinit var manager: InAppMessagingManager

    override fun setup(testConfig: TestConfig) {
        super.setup(
            testConfigurationDefault {
                diGraph { sdk { overrideDependency<ScopeProvider>(scopes) } }
            } + testConfig
        )
        ModuleMessagingInApp(MessagingInAppModuleConfig.Builder("site", Region.US).build()).attachToSDKComponent()
        manager = SDKComponent.inAppMessagingManager
        manager.dispatch(InAppMessagingAction.Initialize(siteId = "site", dataCenter = "us", environment = GistEnvironment.PROD))
        manager.dispatch(InAppMessagingAction.SetUserIdentifier("user-a"))
        flushCoroutines(scopes.inAppLifecycleScope)
    }

    @Test
    fun logOpenedStatus_givenProfileSwitchBeforeSend_expectSentAsMarkingUser() {
        val sent = CopyOnWriteArrayList<Request>()
        val requestSent = CountDownLatch(1)
        // The real gist client and Retrofit service, terminated after the real Queue interceptor
        // so no network is involved.
        val client = Queue().httpClient.newBuilder()
            .addInterceptor { chain ->
                sent.add(chain.request())
                requestSent.countDown()
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                    .code(204).message("").body("".toResponseBody()).build()
            }
            .build()
        val service = Retrofit.Builder()
            .baseUrl("https://example.invalid")
            .addConverterFactory(GsonConverterFactory.create())
            .client(client)
            .build()
            .create(GistQueueService::class.java)
        val markedSessionId = manager.getCurrentState().sessionId

        try {
            Queue(queueServiceOverride = service).logOpenedStatus(createInboxMessage(queueId = "a1"), opened = true)
            manager.dispatch(InAppMessagingAction.Reset)
            manager.dispatch(InAppMessagingAction.SetUserIdentifier("user-b"))
            flushCoroutines(scopes.inAppLifecycleScope)
            // Retrofit sends the call on OkHttp's own thread.
            requestSent.await(5, TimeUnit.SECONDS)
        } finally {
            client.cache?.close()
        }

        val request = sent.single()
        request.method shouldBeEqualTo "PATCH"
        request.url.encodedPath shouldBeEqualTo "/api/v1/messages/a1"
        request.url.queryParameter("sessionId") shouldBeEqualTo markedSessionId
        // base64("user-a")
        request.header("X-Gist-Encoded-User-Token") shouldBeEqualTo "dXNlci1h"
    }
}
