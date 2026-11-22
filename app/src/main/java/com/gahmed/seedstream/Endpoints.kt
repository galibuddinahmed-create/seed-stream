package com.gahmed.seedstream

/**
 * The outside services the app talks to. The emulator test builds a debug app pointed at a
 * stand-in server (`-PtestServer=…`); release builds always use the real ones.
 */
object Endpoints {
    private val test: String get() = BuildConfig.TEST_SERVER

    val isTest: Boolean get() = test.isNotEmpty()

    val torBox: String get() = if (isTest) "$test/v1/api" else "https://api.torbox.app/v1/api"

    val tvMaze: String get() = if (isTest) "$test/tvmaze" else "https://api.tvmaze.com"

    /** Artwork is only ever fetched over HTTPS (or from the stand-in server while testing). */
    fun mayFetchImage(url: String): Boolean = url.startsWith("https://") || (isTest && url.startsWith(test))
}
