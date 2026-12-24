package io.customer.datapipelines.testutils.utils

import android.app.ActivityManager
import android.content.Context
import android.os.Process
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

/**
 * Sets what the OS says about this process, which decides whether the app is in the foreground: the process
 * lifecycle, read first, never starts in a Robolectric test. Robolectric's default is the foreground.
 */
private fun givenProcessImportance(importance: Int) {
    val process = ActivityManager.RunningAppProcessInfo().apply {
        pid = Process.myPid()
        this.importance = importance
    }
    val activityManager = RuntimeEnvironment.getApplication().getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
    shadowOf(activityManager).setProcesses(listOf(process))
}

fun givenProcessInForeground() = givenProcessImportance(ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND)

fun givenProcessWithNoScreen() = givenProcessImportance(ActivityManager.RunningAppProcessInfo.IMPORTANCE_SERVICE)
