package io.customer.datapipelines.testutils.utils

import android.app.ActivityManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Process
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ProcessLifecycleOwner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowNetworkCapabilities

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

/** Moves the process lifecycle, which outlives a test: a test that opens the app has to close it again. */
fun givenAppOpen(isOpen: Boolean) {
    (ProcessLifecycleOwner.get().lifecycle as LifecycleRegistry).currentState = if (isOpen) Lifecycle.State.STARTED else Lifecycle.State.INITIALIZED
}

fun givenProcessWithNoScreen() = givenProcessImportance(ActivityManager.RunningAppProcessInfo.IMPORTANCE_SERVICE)

/** Robolectric's default is a network with no capabilities, which counts as offline. */
fun givenConnection(isOnline: Boolean) {
    val connectivityManager = RuntimeEnvironment.getApplication().getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    val capabilities = ShadowNetworkCapabilities.newInstance()
    if (isOnline) shadowOf(capabilities).addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    shadowOf(connectivityManager).setNetworkCapabilities(connectivityManager.activeNetwork, capabilities)
}
