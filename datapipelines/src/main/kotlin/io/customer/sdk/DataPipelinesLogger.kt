package io.customer.sdk

import io.customer.datapipelines.extensions.DEVICE_TOKEN_TYPE_ATTRIBUTE
import io.customer.sdk.core.module.CustomerIOModule
import io.customer.sdk.core.module.CustomerIOModuleConfig
import io.customer.sdk.core.util.CioApiKey
import io.customer.sdk.core.util.Logger
import java.lang.IllegalStateException

internal class DataPipelinesLogger(private val logger: Logger) {

    companion object {
        const val INIT_TAG = "Init"
        const val PUSH_TAG = "Push"
        const val BACKGROUND_FLUSH_TAG = "BackgroundFlush"
    }

    fun coreSdkInitStart() {
        logger.debug(
            tag = INIT_TAG,
            message = "Creating new instance of CustomerIO SDK version: ${Version.version}..."
        )
    }

    fun coreSdkAlreadyInitialized() {
        logger.error(
            tag = INIT_TAG,
            message = "CustomerIO instance is already initialized, skipping the initialization",
            throwable = IllegalStateException("CustomerIO SDK already initialized")
        )
    }

    fun coreSdkSecretKeyRejected() {
        logger.error(
            tag = INIT_TAG,
            message = CioApiKey.SECRET_KEY_ERROR
        )
    }

    fun coreSdkInitSuccess() {
        logger.info(
            tag = INIT_TAG,
            message = "CustomerIO SDK is initialized and ready to use"
        )
    }

    fun moduleInitStart(module: CustomerIOModule<out CustomerIOModuleConfig>) {
        logger.debug(
            tag = INIT_TAG,
            message = "Initializing SDK module ${module.moduleName} with config: ${module.moduleConfig}..."
        )
    }

    fun moduleInitSuccess(module: CustomerIOModule<out CustomerIOModuleConfig>) {
        logger.info(
            tag = INIT_TAG,
            message = "CustomerIO ${module.moduleName} module is initialized and ready to use"
        )
    }

    fun logBackgroundFlushStarted() {
        logger.debug(tag = BACKGROUND_FLUSH_TAG, message = "Background job started, sending queued events")
    }

    fun logBackgroundFlushFinished(isSent: Boolean) {
        val outcome = if (isSent) "finished" else "couldn't send every queued event"
        logger.debug(tag = BACKGROUND_FLUSH_TAG, message = "Background job $outcome")
    }

    fun logBackgroundFlushSkipped() {
        logger.debug(tag = BACKGROUND_FLUSH_TAG, message = "Background job skipped, SDK is not set up in this process. Queued events wait for the next launch")
    }

    //region Push
    fun logStoringDevicePushToken(token: String, userId: String?) {
        logger.debug(
            tag = PUSH_TAG,
            message = "Storing device token: $token for user profile: $userId"
        )
    }

    fun logStoringBlankPushToken() {
        logger.debug(
            tag = PUSH_TAG,
            message = "Attempting to register blank token, ignoring request"
        )
    }

    fun logRegisteringPushToken(token: String, userId: String?) {
        logger.debug(
            tag = PUSH_TAG,
            message = "Registering device token: $token for user profile: $userId"
        )
    }

    fun logReservedDeviceTokenTypeIgnored() {
        logger.error(
            tag = PUSH_TAG,
            message = "Device attribute $DEVICE_TOKEN_TYPE_ATTRIBUTE is reserved for the SDK, ignoring the provided value"
        )
    }

    fun logPushTokenRefreshed() {
        logger.debug(
            tag = PUSH_TAG,
            message = "Token refreshed, deleting old token to avoid registering same device multiple times"
        )
    }

    fun automaticTokenRegistrationForNewProfile(token: String, userId: String) {
        logger.debug(
            tag = PUSH_TAG,
            message = "Automatically registering device token: $token to newly identified profile: $userId"
        )
    }

    fun logDeletingTokenDueToNewProfileIdentification() {
        logger.debug(
            tag = PUSH_TAG,
            message = "Deleting device token before identifying new profile"
        )
    }

    fun logTrackingDevicesAttributesWithoutValidToken() {
        logger.debug(
            tag = PUSH_TAG,
            message = "No device token found. ignoring request to track device attributes"
        )
    }
    //endregion Push
}
