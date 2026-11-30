package com.gahmed.seedstream.cloud

import android.content.Context
import com.gahmed.seedstream.app

/**
 * Where the library lives: TorBox, or the person's own PC running Seed Stream Server. The server
 * speaks the parts of TorBox's API the app uses, so both go through [TorBoxApi].
 */
object Account {

    const val TORBOX = "torbox"
    const val PC = "pc"

    fun isPc(context: Context): Boolean = context.app.prefs.librarySource == PC

    fun connected(context: Context): Boolean = context.app.prefs.cloudKey.isNotBlank()

    fun api(context: Context): TorBoxApi {
        val prefs = context.app.prefs
        return if (isPc(context)) {
            TorBoxApi(prefs.pcToken, PcLink.apiBase(prefs.pcAddress), PcLink.SERVICE)
        } else {
            TorBoxApi(prefs.torboxKey)
        }
    }

    /** "TorBox" or "your PC", for the middle of a sentence. */
    fun name(context: Context): String = if (isPc(context)) "your PC" else "TorBox"

    /** "TorBox" or "Your PC", to start a sentence. */
    fun Name(context: Context): String = if (isPc(context)) "Your PC" else "TorBox"
}
