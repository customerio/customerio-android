package io.customer.scenariotests

/**
 * One input a scenario feeds: a public SDK call, or something the OS does to the app. Each maps to
 * one `when` in the file's vocabulary ([ScenarioVocabulary.inputs]).
 */
sealed interface Input {
    /** The OS launches the app process; session 1 is a fresh install, later ones relaunch over the same disk. */
    data class ProcessStart(val session: Int) : Input

    /** `CustomerIO.initialize` with the push module and the suite's fixed config. */
    object Initialize : Input {
        override fun toString(): String = "Initialize"
    }

    data class Identify(val userId: String) : Input
    data class Track(val name: String) : Input
    data class Screen(val title: String) : Input
    data class SetProfileAttributes(val attributes: Map<String, String>) : Input
    data class SetDeviceAttributes(val attributes: Map<String, String>) : Input
    object ClearIdentify : Input {
        override fun toString(): String = "ClearIdentify"
    }

    data class RegisterDeviceToken(val token: String) : Input
    object DeleteDeviceToken : Input {
        override fun toString(): String = "DeleteDeviceToken"
    }

    data class TrackMetric(val deliveryId: String, val metric: String, val token: String) : Input

    /** Reads the synchronous identity getters on the caller's thread: one `sdk.identity` record. */
    object ReadIdentity : Input {
        override fun toString(): String = "ReadIdentity"
    }

    /** The OS's answer to "are notifications allowed", from now on. */
    data class PushPermission(val granted: Boolean) : Input

    /** The OS holds a push token for the app, at launch or rotated. */
    data class PushToken(val token: String) : Input

    /** A Customer.io push arrives. */
    data class PushDelivered(val deliveryId: String, val token: String) : Input

    /** The user taps a Customer.io push. */
    data class PushOpened(val deliveryId: String, val token: String) : Input

    /** A Customer.io silent push arrives: data only, with the background delivery keys. Never displayed. */
    data class SilentPush(val deliveryId: String, val token: String) : Input

    /** The device's Keystore stops answering, from now on: Android only. */
    object KeystoreHung : Input {
        override fun toString(): String = "KeystoreHung"
    }

    /** The disk stops answering the app's preferences, from now on: Android only. */
    object DiskHung : Input {
        override fun toString(): String = "DiskHung"
    }

    /** The user leaves the app: every Activity on screen stops. */
    object AppBackgrounded : Input {
        override fun toString(): String = "AppBackgrounded"
    }

    /** The user returns to the app: the Activities the user left start again. */
    object AppForegrounded : Input {
        override fun toString(): String = "AppForegrounded"
    }

    /** Whether the device has a network connection, from now on; it starts with one. */
    data class Network(val connected: Boolean) : Input

    /** The OS's token fetch stops answering, from now on: Android only. */
    object TokenFetchHung : Input {
        override fun toString(): String = "TokenFetchHung"
    }

    /**
     * [seconds] pass on the clock the SDK reads ([ReplayClock]) and nowhere else: Segment's timers and
     * the OS's scheduler don't see them. Android only.
     */
    data class TimePasses(val seconds: Int) : Input

    /** Segment's uploads reach a server that reads each one and answers 200, from now on; until then each fails. Android only. */
    object UploadsSucceed : Input {
        override fun toString(): String = "UploadsSucceed"
    }
}
