package io.customer.datapipelines.util

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities

/**
 * Whether this app has a working connection right now. False too while Android blocks the app's network in the
 * background. True when it can't tell.
 */
@SuppressLint("MissingPermission") // ACCESS_NETWORK_STATE comes with WorkManager
internal fun Context.isOnline(): Boolean = runCatching {
    val connectivityManager = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    connectivityManager.getNetworkCapabilities(connectivityManager.activeNetwork)
        ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
}.getOrDefault(true)
