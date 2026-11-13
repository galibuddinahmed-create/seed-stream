package com.gahmed.seedstream.engine

import android.content.Context
import android.util.Log
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

/**
 * Public trackers added to every (non-private) torrent. Magnet links often name only one or two
 * trackers; asking a few dozen good ones as well finds many more peers in the first seconds.
 * The list is the community-maintained "best" list, refreshed once a day.
 */
object Trackers {

    private const val TAG = "Trackers"
    private const val SOURCE = "https://cdn.jsdelivr.net/gh/ngosang/trackerslist@master/trackers_best.txt"
    private const val MAX_AGE_MS = 24 * 60 * 60 * 1000L
    private const val MAX_TRACKERS = 40

    private val fallback = listOf(
        "udp://tracker.opentrackr.org:1337/announce",
        "udp://open.demonii.com:1337/announce",
        "udp://open.stealth.si:80/announce",
        "udp://tracker.torrent.eu.org:451/announce",
        "udp://exodus.desync.com:6969/announce",
        "udp://explodie.org:6969/announce",
        "udp://tracker.dler.org:6969/announce",
        "udp://opentracker.io:6969/announce",
    )

    @Volatile private var cached: List<String>? = null

    private fun file(context: Context) = File(context.filesDir, "trackers.txt")

    fun get(context: Context): List<String> {
        cached?.let { return it }
        val f = file(context)
        val list = if (f.exists()) parse(f.readText()) else emptyList()
        val result = list.ifEmpty { fallback }
        cached = result
        return result
    }

    fun refreshIfStale(context: Context) {
        val f = file(context)
        if (f.exists() && System.currentTimeMillis() - f.lastModified() < MAX_AGE_MS) return
        val appContext = context.applicationContext
        thread(isDaemon = true, name = "trackers") {
            try {
                val conn = URL(SOURCE).openConnection() as HttpURLConnection
                conn.connectTimeout = 8_000
                conn.readTimeout = 8_000
                conn.setRequestProperty("User-Agent", "SeedStream")
                val text = conn.inputStream.bufferedReader().use { it.readText() }
                conn.disconnect()
                val list = parse(text)
                if (list.size >= 5) {
                    file(appContext).writeText(list.joinToString("\n"))
                    cached = list
                }
            } catch (e: Exception) {
                Log.i(TAG, "Couldn't refresh the tracker list: ${e.message}")
            }
        }
    }

    private fun parse(text: String): List<String> = text.lineSequence()
        .map { it.trim() }
        .filter { it.startsWith("udp://") || it.startsWith("http://") || it.startsWith("https://") }
        .distinct()
        .take(MAX_TRACKERS)
        .toList()
}
