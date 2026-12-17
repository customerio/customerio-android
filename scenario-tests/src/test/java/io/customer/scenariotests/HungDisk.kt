package io.customer.scenariotests

import java.util.concurrent.CountDownLatch
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.shadow.api.Shadow
import org.robolectric.util.ReflectionHelpers.ClassParameter

/**
 * A disk that has stopped answering, for the app's preferences: once a scenario says so
 * (`os.disk_hung`), reading a preferences file from disk and writing one back block until the
 * process ends. Until then both shadows below behave as Robolectric's own. The OS's state outlives
 * a relaunch, as with the Keystore ([HungKeystore]).
 */
internal object HungDisk {
    @Volatile
    var hung = false
        private set

    private val never = CountDownLatch(1)

    fun hang() {
        hung = true
    }

    fun block(): Nothing {
        never.await()
        throw IllegalStateException("unreachable")
    }
}

/** A preferences file's disk reads and writes, which [HungDisk] can stop. */
@Implements(className = "android.app.SharedPreferencesImpl", minSdk = 26, isInAndroidSdk = false)
class HungDiskPreferences {
    @RealObject
    private lateinit var realObject: Any

    @Implementation
    protected fun loadFromDisk() {
        if (HungDisk.hung) HungDisk.block()
        Shadow.directlyOn<Unit>(realObject, CLASS, "loadFromDisk")
    }

    @Implementation
    protected fun writeToFile(mcr: Any, isFromSyncCommit: Boolean) {
        if (HungDisk.hung) HungDisk.block()
        Shadow.directlyOn<Unit>(
            realObject,
            CLASS,
            "writeToFile",
            ClassParameter.from(Class.forName("$CLASS\$MemoryCommitResult"), mcr),
            ClassParameter.from(Boolean::class.javaPrimitiveType, isFromSyncCommit)
        )
    }

    companion object {
        private const val CLASS = "android.app.SharedPreferencesImpl"
    }
}

/**
 * `apply()` and `commit()` as Robolectric's own shadow has them (`apply()` waits for the queued
 * write, so preferences are on disk when it returns), except once the disk hangs: `apply()` then
 * returns at once, as on a device, its write stuck in `QueuedWork`; `commit()` blocks its caller.
 */
@Implements(className = "android.app.SharedPreferencesImpl\$EditorImpl", minSdk = 26, isInAndroidSdk = false)
class HungDiskEditor {
    @RealObject
    private lateinit var realObject: Any

    @Implementation
    protected fun apply() {
        Shadow.directlyOn<Unit>(realObject, CLASS, "apply")
        if (!HungDisk.hung) waitToFinish.invoke(null)
    }

    @Implementation
    protected fun commit(): Boolean = Shadow.directlyOn(realObject, CLASS, "commit")

    companion object {
        private const val CLASS = "android.app.SharedPreferencesImpl\$EditorImpl"
        private val waitToFinish = Class.forName("android.app.QueuedWork").getMethod("waitToFinish")
    }
}
