package com.gahmed.seedstream

import android.content.Context
import kotlin.random.Random

class Prefs(context: Context) {

    private val sp = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    /** Only download on Wi-Fi (or another unmetered network), so mobile data is never used up. */
    var wifiOnly: Boolean
        get() = sp.getBoolean("wifi_only", true)
        set(v) = sp.edit().putBoolean("wifi_only", v).apply()

    /** Upload limit in KB/s; 0 = unlimited. Uploading makes peers send to you faster. */
    var uploadLimitKBps: Int
        get() = sp.getInt("upload_limit_kbps", 0)
        set(v) = sp.edit().putInt("upload_limit_kbps", v).apply()

    /** How much space videos you didn't "Keep" may use before the oldest are deleted. */
    var cacheLimitGb: Int
        get() = sp.getInt("cache_limit_gb", 15)
        set(v) = sp.edit().putInt("cache_limit_gb", v).apply()

    /** Keep sharing a torrent after it has fully downloaded (off = stop to save data and battery). */
    var keepSharing: Boolean
        get() = sp.getBoolean("keep_sharing", false)
        set(v) = sp.edit().putBoolean("keep_sharing", v).apply()

    /** 0 small, 1 normal, 2 large, 3 extra large */
    var subtitleSize: Int
        get() = sp.getInt("subtitle_size", 1)
        set(v) = sp.edit().putInt("subtitle_size", v).apply()

    /** One random port per install: avoids the classic 6881 that some providers slow down. */
    val listenPort: Int
        get() {
            var port = sp.getInt("listen_port", 0)
            if (port == 0) {
                port = Random.nextInt(20_000, 60_000)
                sp.edit().putInt("listen_port", port).apply()
            }
            return port
        }

    /** The person's own TorBox API key (from torbox.app/settings). Never logged or shown. */
    var torboxKey: String
        get() = sp.getString("torbox_key", "") ?: ""
        set(v) = sp.edit().putString("torbox_key", v.trim()).apply()

    /** With a TorBox key saved: check the cloud before streaming from peers. */
    var cloudFirst: Boolean
        get() = sp.getBoolean("cloud_first", true)
        set(v) = sp.edit().putBoolean("cloud_first", v).apply()

    val cloudReady: Boolean get() = torboxKey.isNotBlank() && cloudFirst

    /** Put torrents added through the app into AirLock, TorBox's permanent storage. */
    var autoAirlock: Boolean
        get() = sp.getBoolean("auto_airlock", true)
        set(v) = sp.edit().putBoolean("auto_airlock", v).apply()

    /** Hashes still to be made permanent, once TorBox has finished fetching them. */
    var airlockPending: Set<String>
        get() = sp.getStringSet("airlock_pending", null)?.toSet() ?: emptySet()
        set(v) = sp.edit().putStringSet("airlock_pending", v).apply()

    /** Something the home screen should tell the person, until they dismiss it. */
    var libraryNotice: String
        get() = sp.getString("library_notice", "") ?: ""
        set(v) = sp.edit().putString("library_notice", v).apply()

    /** Series artwork and episode lists from TVmaze (which is sent the series' names). */
    var artwork: Boolean
        get() = sp.getBoolean("artwork", true)
        set(v) = sp.edit().putBoolean("artwork", v).apply()

    var askedNotifications: Boolean
        get() = sp.getBoolean("asked_notifications", false)
        set(v) = sp.edit().putBoolean("asked_notifications", v).apply()
}
