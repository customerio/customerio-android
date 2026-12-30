package io.customer.datapipelines

import io.customer.commontest.config.TestConfig
import io.customer.commontest.extensions.assertCalledOnce
import io.customer.datapipelines.testutils.core.IntegrationTest
import io.customer.datapipelines.testutils.core.testConfiguration
import io.customer.datapipelines.testutils.extensions.deviceToken
import io.customer.datapipelines.testutils.utils.OutputReaderPlugin
import io.customer.datapipelines.testutils.utils.TOKEN_TYPE_ATTRIBUTE
import io.customer.datapipelines.testutils.utils.trackEvents
import io.customer.sdk.core.di.SDKComponent
import io.customer.sdk.data.model.DeviceTokenType
import io.customer.sdk.data.store.DeviceStore
import io.customer.sdk.data.store.GlobalPreferenceStore
import io.customer.sdk.util.EventNames
import io.mockk.every
import kotlinx.serialization.json.jsonPrimitive
import org.amshove.kluent.shouldBeEqualTo
import org.amshove.kluent.shouldHaveSize
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Registering a token that this process already sent, for the current profile and with the same attributes, sends
 * no second device update. Everything that changes what the device update would say still sends one.
 */
@RunWith(RobolectricTestRunner::class)
class DeviceTokenAlreadySentTests : IntegrationTest() {
    private lateinit var globalPreferenceStore: GlobalPreferenceStore
    private lateinit var deviceStore: DeviceStore
    private lateinit var outputReaderPlugin: OutputReaderPlugin

    private var storedToken: String? = null
    private var storedType: DeviceTokenType? = null
    private var storedPushSetupStatus: String? = null
    private var isPushEnabled = true

    override fun setup(testConfig: TestConfig) {
        super.setup(testConfiguration { sdkConfig { autoTrackDeviceAttributes(true) } })

        globalPreferenceStore = SDKComponent.android().globalPreferenceStore
        // Stateful so reads see what registration wrote
        every { globalPreferenceStore.saveDeviceToken(any(), any()) } answers {
            storedToken = firstArg()
            storedType = secondArg()
        }
        every { globalPreferenceStore.getDeviceToken() } answers { storedToken }
        every { globalPreferenceStore.getDeviceTokenType() } answers { storedType }
        every { globalPreferenceStore.getPushSetupStatus() } answers { storedPushSetupStatus }
        deviceStore = SDKComponent.android().deviceStore
        every { deviceStore.isPushEnabled } answers { isPushEnabled }

        outputReaderPlugin = OutputReaderPlugin()
        analytics.add(outputReaderPlugin)
    }

    private val deviceUpdates
        get() = outputReaderPlugin.trackEvents.filter { it.event == EventNames.DEVICE_UPDATE }

    private val deviceDeletes
        get() = outputReaderPlugin.trackEvents.filter { it.event == EventNames.DEVICE_DELETE }

    @Test
    fun registerDeviceToken_givenSameTokenAgain_expectOneDeviceUpdate() {
        sdkInstance.registerDeviceToken(TOKEN)
        sdkInstance.registerDeviceToken(TOKEN)

        deviceUpdates shouldHaveSize 1
        assertCalledOnce { globalPreferenceStore.saveDeviceToken(TOKEN, null) }
    }

    @Test
    fun registerDeviceToken_givenPushModuleTokenThenAppRegistersIt_expectOneDeviceUpdateAndTypeKept() {
        // The push module's startup fetch registers the token with its type; the app then forwards the same token
        sdkInstance.registerDeviceToken(TOKEN, DeviceTokenType.FID)
        sdkInstance.registerDeviceToken(TOKEN)

        deviceUpdates shouldHaveSize 1
        storedType shouldBeEqualTo DeviceTokenType.FID
    }

    @Test
    fun registerDeviceToken_givenPushModuleRegistersSameTokenTwice_expectOneDeviceUpdate() {
        // The startup fetch and onNewToken both register the first token at first launch
        sdkInstance.registerDeviceToken(TOKEN, DeviceTokenType.TOKEN)
        sdkInstance.registerDeviceToken(TOKEN, DeviceTokenType.TOKEN)

        deviceUpdates shouldHaveSize 1
    }

    @Test
    fun registerDeviceToken_givenSameTokenWithAnotherType_expectDeviceUpdateWithNewType() {
        sdkInstance.registerDeviceToken(TOKEN, DeviceTokenType.TOKEN)
        sdkInstance.registerDeviceToken(TOKEN, DeviceTokenType.FID)

        deviceUpdates shouldHaveSize 2
        deviceUpdates[1].properties[TOKEN_TYPE_ATTRIBUTE]?.jsonPrimitive?.content shouldBeEqualTo "fid"
    }

    @Test
    fun registerDeviceToken_givenAppTokenThenPushModuleGivesItsType_expectDeviceUpdateWithType() {
        sdkInstance.registerDeviceToken(TOKEN)
        sdkInstance.registerDeviceToken(TOKEN, DeviceTokenType.TOKEN)

        deviceUpdates shouldHaveSize 2
        deviceUpdates[1].properties[TOKEN_TYPE_ATTRIBUTE]?.jsonPrimitive?.content shouldBeEqualTo "token"
    }

    @Test
    fun registerDeviceToken_givenDifferentToken_expectOldDeviceDeletedAndNewOneSent() {
        sdkInstance.registerDeviceToken(TOKEN)
        sdkInstance.registerDeviceToken(OTHER_TOKEN)

        deviceUpdates shouldHaveSize 2
        deviceUpdates[1].context.deviceToken shouldBeEqualTo OTHER_TOKEN
        deviceDeletes shouldHaveSize 1
        deviceDeletes[0].context.deviceToken shouldBeEqualTo TOKEN
    }

    @Test
    fun registerDeviceToken_givenTokenRotatedBackToFirst_expectEachSent() {
        sdkInstance.registerDeviceToken(TOKEN)
        sdkInstance.registerDeviceToken(OTHER_TOKEN)
        sdkInstance.registerDeviceToken(TOKEN)

        deviceUpdates.map { it.context.deviceToken } shouldBeEqualTo listOf(TOKEN, OTHER_TOKEN, TOKEN)
    }

    @Test
    fun registerDeviceToken_givenSentAnonymouslyThenIdentified_expectProfileDeviceUpdateAndNoRepeat() {
        sdkInstance.registerDeviceToken(TOKEN)
        sdkInstance.identify(USER_A)
        sdkInstance.registerDeviceToken(TOKEN)

        deviceUpdates.map { it.userId } shouldBeEqualTo listOf("", USER_A)
    }

    @Test
    fun registerDeviceToken_givenProfileSwitch_expectSwitchSendsAndRegistrationDoesNotRepeat() {
        sdkInstance.registerDeviceToken(TOKEN)
        sdkInstance.identify(USER_A)
        sdkInstance.identify(USER_B)
        sdkInstance.registerDeviceToken(TOKEN)

        deviceUpdates.map { it.userId } shouldBeEqualTo listOf("", USER_A, USER_B)
        deviceDeletes.map { it.userId } shouldBeEqualTo listOf(USER_A)
    }

    @Test
    fun registerDeviceToken_givenSignedOut_expectDeviceUpdateForAnonymousProfile() {
        sdkInstance.registerDeviceToken(TOKEN)
        sdkInstance.identify(USER_A)
        sdkInstance.clearIdentify()

        sdkInstance.registerDeviceToken(TOKEN)

        deviceUpdates shouldHaveSize 3
        deviceUpdates[2].userId shouldBeEqualTo ""
    }

    @Test
    fun identify_givenSignedOutThenSameProfileAgain_expectDeviceUpdateForProfile() {
        sdkInstance.registerDeviceToken(TOKEN)
        sdkInstance.identify(USER_A)
        sdkInstance.clearIdentify()

        sdkInstance.identify(USER_A)
        sdkInstance.registerDeviceToken(TOKEN)

        deviceUpdates.map { it.userId } shouldBeEqualTo listOf("", USER_A, USER_A)
    }

    @Test
    fun registerDeviceToken_givenDeviceDeleted_expectDeviceSentAgain() {
        sdkInstance.registerDeviceToken(TOKEN)
        sdkInstance.deleteDeviceToken()

        sdkInstance.registerDeviceToken(TOKEN)

        deviceUpdates shouldHaveSize 2
    }

    @Test
    fun registerDeviceToken_givenPushPermissionChanged_expectDeviceUpdateWithNewValue() {
        sdkInstance.registerDeviceToken(TOKEN)
        isPushEnabled = false

        sdkInstance.registerDeviceToken(TOKEN)

        deviceUpdates shouldHaveSize 2
        deviceUpdates[1].properties["push_enabled"]?.jsonPrimitive?.content shouldBeEqualTo "false"
    }

    @Test
    fun registerDeviceToken_givenPushSetupStatusChanged_expectDeviceUpdateWithStatus() {
        sdkInstance.registerDeviceToken(TOKEN)
        storedPushSetupStatus = "ok"

        sdkInstance.registerDeviceToken(TOKEN)

        deviceUpdates shouldHaveSize 2
        deviceUpdates[1].properties["cio_push_setup_status"]?.jsonPrimitive?.content shouldBeEqualTo "ok"
    }

    @Test
    fun registerDeviceToken_givenDeviceAttributesSetSinceRegistration_expectNoRepeat() {
        sdkInstance.registerDeviceToken(TOKEN)
        sdkInstance.setDeviceAttributes(mapOf("color" to "blue"))

        sdkInstance.registerDeviceToken(TOKEN)

        deviceUpdates shouldHaveSize 2
    }

    @Test
    fun setDeviceAttributes_givenTokenAlreadySent_expectDeviceUpdateEachTime() {
        sdkInstance.registerDeviceToken(TOKEN)

        sdkInstance.setDeviceAttributes(mapOf("color" to "blue"))
        sdkInstance.setDeviceAttributes(mapOf("color" to "blue"))

        deviceUpdates shouldHaveSize 3
    }

    @Test
    fun registerDeviceToken_givenAppForwardsStoredTokenBeforeStartupFetch_expectOneDeviceUpdateAndTypeKept() {
        // A relaunch: the token and its type are stored, the app forwards the token untyped, then the push module's
        // startup fetch registers the same token with its type
        storedToken = TOKEN
        storedType = DeviceTokenType.FID

        sdkInstance.registerDeviceToken(TOKEN)
        sdkInstance.registerDeviceToken(TOKEN, DeviceTokenType.FID)

        deviceUpdates shouldHaveSize 1
        deviceUpdates[0].properties[TOKEN_TYPE_ATTRIBUTE]?.jsonPrimitive?.content shouldBeEqualTo "fid"
        storedType shouldBeEqualTo DeviceTokenType.FID
    }

    @Test
    fun registerDeviceToken_givenStoredTokenNotSentInThisProcess_expectDeviceUpdate() {
        // Stored by an earlier launch: this process hasn't sent it, so the first registration refreshes the device
        storedToken = TOKEN
        storedType = DeviceTokenType.TOKEN

        sdkInstance.registerDeviceToken(TOKEN)

        deviceUpdates shouldHaveSize 1
    }

    private companion object {
        const val TOKEN = "token-a"
        const val OTHER_TOKEN = "token-b"
        const val USER_A = "user-a"
        const val USER_B = "user-b"
    }
}
