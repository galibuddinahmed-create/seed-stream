package com.gahmed.seedstream.util

import android.content.Context
import android.net.ConnectivityManager
import com.gahmed.seedstream.Prefs

object Net {

    /** False when "Wi-Fi only" is on and the phone is using mobile data (or has no connection). */
    fun allowed(context: Context, prefs: Prefs): Boolean {
        if (!prefs.wifiOnly) return true
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return true
        if (cm.activeNetwork == null) return false
        // Wi-Fi is unmetered; mobile data and phone hotspots are metered. A VPN takes on the
        // metered state of the network underneath it.
        return !cm.isActiveNetworkMetered
    }
}
