package io.customer.datapipelines

import com.segment.analytics.kotlin.core.Connection
import com.segment.analytics.kotlin.core.HTTPClient
import com.segment.analytics.kotlin.core.retry.SystemTimeProvider
import io.customer.commontest.config.TestConfig
import io.customer.datapipelines.di.userJwtUploads
import io.customer.datapipelines.network.UserJwtRequestFactory
import io.customer.datapipelines.plugins.CustomerIODestination
import io.customer.datapipelines.testutils.core.JUnitTest
import io.customer.datapipelines.testutils.core.testConfiguration
import io.customer.datapipelines.testutils.extensions.deviceToken
import io.customer.datapipelines.testutils.utils.OutputReaderPlugin
import io.customer.datapipelines.testutils.utils.identifyEvents
import io.customer.datapipelines.testutils.utils.trackEvents
import io.customer.sdk.core.di.SDKComponent
import io.customer.sdk.core.identity.UserJwtStore
import io.customer.sdk.core.identity.userJwtStore
import io.customer.sdk.core.util.Clock
import io.customer.sdk.data.store.DeviceStore
import io.customer.sdk.data.store.GlobalPreferenceStore
import io.customer.sdk.util.EventNames
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.amshove.kluent.shouldBeEmpty
import org.amshove.kluent.shouldBeEqualTo
import org.amshove.kluent.shouldBeNull
import org.amshove.kluent.shouldContainSame
import org.junit.jupiter.api.Test

class UserJwtUploadTests : JUnitTest() {

    private lateinit var globalPreferenceStore: GlobalPreferenceStore
    private lateinit var deviceStore: DeviceStore
    private lateinit var outputReaderPlugin: OutputReaderPlugin
    private var nowMs = 1_000_000L

    override fun setup(testConfig: TestConfig) {
        // Segment's per-batch backoff and the SDK's upload gate both read the time to decide when an upload is due again.
        mockkConstructor(SystemTimeProvider::class)
        every { anyConstructed<SystemTimeProvider>().currentTimeMillis() } answers { nowMs }
        super.setup(
            testConfig + testConfiguration {
                diGraph {
                    sdk { overrideDependency<Clock>(mockk { every { elapsedRealtime() } answers { nowMs } }) }
                }
            }
        )
        globalPreferenceStore = SDKComponent.android().globalPreferenceStore
        deviceStore = SDKComponent.android().deviceStore
        every { deviceStore.buildDeviceAttributes() } returns emptyMap()
        outputReaderPlugin = OutputReaderPlugin()
        analytics.add(outputReaderPlugin)
    }

    @Test
    fun setUserJwt_givenTokenWithUid_identifiesThatUserAndRegistersTheDevice() {
        every { globalPreferenceStore.getDeviceToken() } returns "device-1"
        val token = jwt(sub = "cio_1a2b3c", uid = "alex")

        sdkInstance.setUserJwt(" $token ")

        SDKComponent.userJwtStore.current shouldBeEqualTo UserJwtStore.Entry("alex", token)
        outputReaderPlugin.identifyEvents.map { it.userId } shouldBeEqualTo listOf("alex")
        val device = outputReaderPlugin.trackEvents.single()
        device.event shouldBeEqualTo EventNames.DEVICE_UPDATE
        device.userId shouldBeEqualTo "alex"
        device.context.deviceToken shouldBeEqualTo "device-1"
    }

    @Test
    fun setUserJwt_givenTokenWithoutUid_identifiesByTheSubject() {
        val token = jwt(sub = "cio_1a2b3c")

        sdkInstance.setUserJwt(token)

        SDKComponent.userJwtStore.current shouldBeEqualTo UserJwtStore.Entry("cio_1a2b3c", token)
        outputReaderPlugin.identifyEvents.map { it.userId } shouldBeEqualTo listOf("cio_1a2b3c")
    }

    @Test
    fun setUserJwt_givenFreshTokenForTheSameUser_replacesTheTokenWithoutIdentifyingAgain() {
        sdkInstance.setUserJwt(jwt(sub = "cio_1a2b3c", uid = "alex", exp = 1))
        val fresh = jwt(sub = "cio_1a2b3c", uid = "alex", exp = 2)

        sdkInstance.setUserJwt(fresh)

        SDKComponent.userJwtStore.current shouldBeEqualTo UserJwtStore.Entry("alex", fresh)
        outputReaderPlugin.identifyEvents.size shouldBeEqualTo 1
    }

    @Test
    fun setUserJwt_givenTokenWhoseSubjectIsNotACioId_isIgnored() {
        val alex = jwt(sub = "cio_1a2b3c", uid = "alex")
        sdkInstance.setUserJwt(alex)
        outputReaderPlugin.reset()

        sdkInstance.setUserJwt(jwt(sub = "mallory", uid = "mallory"))
        sdkInstance.setUserJwt("not-a-jwt")

        SDKComponent.userJwtStore.current shouldBeEqualTo UserJwtStore.Entry("alex", alex)
        outputReaderPlugin.allEvents.shouldBeEmpty()
    }

    @Test
    fun setUserJwt_givenBlankToken_stopsSendingOne() {
        sdkInstance.setUserJwt(jwt(sub = "cio_1a2b3c", uid = "alex"))

        sdkInstance.setUserJwt("  ")

        SDKComponent.userJwtStore.current.shouldBeNull()
    }

    @Test
    fun identify_givenAnotherUserWhileTheTokenUserIsIdentified_isIgnored() {
        sdkInstance.setUserJwt(jwt(sub = "cio_1a2b3c", uid = "alex"))
        outputReaderPlugin.reset()

        sdkInstance.identify("mallory")
        sdkInstance.identify("alex", mapOf("plan" to "pro"))

        val identify = outputReaderPlugin.identifyEvents.single()
        identify.userId shouldBeEqualTo "alex"
        identify.traits["plan"] shouldBeEqualTo JsonPrimitive("pro")
    }

    @Test
    fun clearIdentify_keepsTheTokenSoTheQueuedLogoutEventsStaySigned() {
        val token = jwt(sub = "cio_1a2b3c", uid = "alex")
        sdkInstance.setUserJwt(token)

        sdkInstance.clearIdentify()
        sdkInstance.identify("someone-else")

        SDKComponent.userJwtStore.current shouldBeEqualTo UserJwtStore.Entry("alex", token)
        outputReaderPlugin.identifyEvents.last().userId shouldBeEqualTo "someone-else"
    }

    @Test
    fun identify_givenNoToken_behavesAsBefore() {
        sdkInstance.identify("alex")
        sdkInstance.identify("bea")

        outputReaderPlugin.identifyEvents.map { it.userId } shouldBeEqualTo listOf("alex", "bea")
        SDKComponent.userJwtStore.current.shouldBeNull()
    }

    @Test
    fun upload_givenToken_sendsItInTheHeader() {
        var token: String? = "jwt-1"
        val factory = UserJwtRequestFactory { token }

        factory.upload("cdp.example.com").getRequestProperty(UserJwtRequestFactory.USER_JWT_HEADER) shouldBeEqualTo "jwt-1"

        token = null
        factory.upload("cdp.example.com").getRequestProperty(UserJwtRequestFactory.USER_JWT_HEADER).shouldBeNull()
    }

    @Test
    fun upload_givenSwitchToAnotherSignedInUser_sendsEachUsersEventsWithThatUsersToken() {
        every { globalPreferenceStore.getDeviceToken() } returns "device-1"
        val uploads = captureUploads()
        val alex = jwt(sub = "cio_1a2b3c", uid = "alex")
        val bea = jwt(sub = "cio_4d5e6f", uid = "bea")

        sdkInstance.setUserJwt(alex)
        sdkInstance.setUserJwt(bea)
        analytics.flush()

        val sent = uploads.map { (token, body) ->
            token to Json.parseToJsonElement(body).jsonObject["batch"]!!.jsonArray.map { event ->
                event.jsonObject["userId"]!!.jsonPrimitive.content to event.jsonObject["event"]?.jsonPrimitive?.content
            }
        }
        // Segment doesn't upload files in the order it wrote them.
        sent shouldContainSame listOf(
            alex to listOf("alex" to null, "alex" to EventNames.DEVICE_UPDATE, "alex" to EventNames.DEVICE_DELETE),
            bea to listOf("bea" to null, "bea" to EventNames.DEVICE_UPDATE)
        )
    }

    @Test
    fun userJwtStore_toString_neverPrintsTheToken() {
        UserJwtStore.Entry("alex", "secret-token").toString() shouldBeEqualTo "Entry(userId=alex)"
    }

    @Test
    fun upload_givenTokenExpiredAndProviderSet_sendsTheProvidersToken() {
        val uploads = captureUploads()
        val fresh = jwt(sub = "cio_1a2b3c", uid = "alex")
        sdkInstance.setUserJwtProvider { userId -> fresh.takeIf { userId == "alex" } }
        sdkInstance.setUserJwt(jwt(sub = "cio_1a2b3c", uid = "alex", exp = 1))

        analytics.flush()

        uploads.map { it.first } shouldBeEqualTo listOf(fresh)
        SDKComponent.userJwtStore.current shouldBeEqualTo UserJwtStore.Entry("alex", fresh)
    }

    @Test
    fun upload_givenEdgeAnswers401ForAnExpiredToken_resendsTheSameEventsWithTheNextToken() {
        val expired = jwt(sub = "cio_1a2b3c", uid = "alex", exp = 1)
        val fresh = jwt(sub = "cio_1a2b3c", uid = "alex")
        val uploads = captureUploads { token -> if (token == expired) 401 else 200 }
        sdkInstance.setUserJwt(expired)
        analytics.flush()

        sdkInstance.setUserJwt(fresh)
        analytics.flush()
        nowMs += 60_000
        analytics.flush()

        uploads.map { it.first } shouldBeEqualTo listOf(expired, fresh)
        uploads[1].second shouldBeEqualTo uploads[0].second
    }

    @Test
    fun upload_givenEdgeAnswers400_dropsTheBatch() {
        val token = jwt(sub = "cio_1a2b3c", uid = "alex")
        val uploads = captureUploads { 400 }
        sdkInstance.setUserJwt(token)
        analytics.flush()

        nowMs += 60_000
        analytics.flush()

        uploads.size shouldBeEqualTo 1
    }

    // Answers each event upload with the status [statusFor] gives its token (200 by default) and
    // records the token and body it was sent with.
    private fun captureUploads(statusFor: (String?) -> Int = { 200 }): List<Pair<String?, String>> {
        val uploads = mutableListOf<Pair<String?, String>>()
        every { anyConstructed<HTTPClient>().upload(any()) } answers {
            val token = SDKComponent.userJwtUploads.token()
            val body = ByteArrayOutputStream()
            val status = statusFor(token)
            val connection = mockk<HttpURLConnection>(relaxed = true) { every { responseCode } returns status }
            object : Connection(connection, null, body) {
                override fun close() {
                    uploads += token to body.toString()
                    if (status != 200) throw httpException(status)
                }
            }
        }
        analytics.add(CustomerIODestination())
        return uploads
    }

    // What Segment's own connection throws for a non-2xx answer. The class is internal to Segment.
    private fun httpException(status: Int): IOException =
        Class.forName("com.segment.analytics.kotlin.core.HTTPException")
            .getConstructor(Int::class.java, String::class.java, String::class.java, Map::class.java)
            .newInstance(status, "", "", emptyMap<String, List<String>>()) as IOException

    // The SDK reads the claims without verifying the signature, so these tokens aren't signed.
    private fun jwt(sub: String, uid: String? = null, exp: Long = 4_102_444_800): String {
        val b64 = Base64.getUrlEncoder().withoutPadding()
        val claims = buildString {
            append("""{"sub":"$sub","exp":$exp""")
            uid?.let { append(""","uid":"$it"""") }
            append("}")
        }
        return b64.encodeToString("""{"alg":"RS256"}""".toByteArray()) + "." +
            b64.encodeToString(claims.toByteArray()) + ".c2ln"
    }
}
