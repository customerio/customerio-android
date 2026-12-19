package io.customer.android

object Versions {
    // Android SDK versions
    const val COMPILE_SDK = 36
    const val TARGET_SDK = 36
    const val MIN_SDK = 24

    // Repository default. CI's gradle-compatibility-builds job in snapshot-release.yml
    // overrides this and gradle-wrapper.properties to the compatibility floor
    // (AGP 8.9.1 / Gradle 8.11.1, the minimum supporting compileSdk 36) and to
    // AGP 9.4.1 / Gradle 9.8.2. Revisit those lanes through update-gradle-compatibility
    // when bumping this version. buildSrc must not depend on AGP, or its copy wins.
    internal const val ANDROID_GRADLE_PLUGIN = "8.9.3"

    // Jist rendering engine — published Maven Central artifact (io.customer.android:jist).
    internal const val JIST = "0.1.0"
    internal const val ANDROIDX_TEST_JUNIT = "1.3.0"
    internal const val ANDROIDX_TEST_RUNNER = "1.7.0"
    internal const val ANDROIDX_TEST_RULES = "1.7.0"
    internal const val ANDROIDX_APPCOMPAT = "1.7.1"
    internal const val ANDROIDX_KTX = "1.17.0"
    internal const val ANDROIDX_LIFECYCLE_PROCESS = "2.9.4"
    internal const val ANDROIDX_ANNOTATIONS = "1.9.1"
    internal const val ANDROIDX_EXIFINTERFACE = "1.4.2"

    internal const val COROUTINES = "1.10.2"
    internal const val JUNIT_BOM = "5.9.3"
    internal const val ESPRESSO = "3.7.0"
    internal const val FIREBASE_MESSAGING = "26.0.0"
    internal const val ANDROID_PUBLISH_PLUGIN = "0.1.0"
    internal const val GOOGLE_PLAY_SERVICES_BASE = "18.11.1"
    internal const val GOOGLE_SERVICES_PLUGIN = "4.4.2"
    internal const val KLUENT = "1.73"
    internal const val KOTLIN_BINARY_VALIDATOR = "0.16.3"
    internal const val KOTLINX_SERIALIZATION_JSON = "1.8.1"
    internal const val KOTLIN = "2.1.21"
    internal const val LEAK_CANARY = "2.14"
    internal const val MOCKK = "1.13.13"

    // Strict because datapipelines calls Segment constructors that change between minor releases
    // (1.25.0 changed EventPipeline's), so a different Segment version can throw NoSuchMethodError.
    internal const val SEGMENT = "1.27.0!!"

    internal const val REDUX_KOTLIN = "0.6.0"
    internal const val ROBOLECTRIC = "4.16"
    internal const val OKHTTP = "4.12.0"
    internal const val RETROFIT = "2.11.0"
    internal const val GOOGLE_PLAY_SERVICES_LOCATION = "21.3.0"

    // Compose (using latest stable BOM compatible with Kotlin 2.1.21)
    internal const val COMPOSE_BOM = "2025.10.00"
    internal const val COMPOSE_COMPILER = "2.1.21"
    internal const val WORK_MANAGER = "2.12.0"
}
