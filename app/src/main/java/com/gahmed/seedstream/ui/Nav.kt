package com.gahmed.seedstream.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import com.gahmed.seedstream.app
import com.gahmed.seedstream.data.WatchEntry
import com.gahmed.seedstream.util.WatchRules
import java.io.File

/** Moving between screens, and the "Resume / Start over" question. */
object Nav {

    /** Opens a magnet link or saved .torrent; plays [playIndex] straight away if it's given. */
    fun openSource(activity: Activity, source: String, playIndex: Int = -1) {
        activity.startActivity(
            Intent(activity, FilesActivity::class.java)
                .putExtra(FilesActivity.EXTRA_SOURCE, source)
                .putExtra(FilesActivity.EXTRA_PLAY_INDEX, playIndex)
        )
    }

    /** From the home screen: plays from the phone if it's fully downloaded, else streams it. */
    fun openEntry(activity: Activity, entry: WatchEntry) {
        if (isOnPhone(activity, entry)) {
            askResume(activity, entry) { startMs ->
                activity.startActivity(PlayerActivity.localIntent(activity, entry.key, entry.fileIndex, startMs))
            }
        } else if (entry.source.isNotBlank()) {
            openSource(activity, entry.source, entry.fileIndex)
        } else {
            activity.toast("This video's link wasn't saved, so it can't be opened again.")
        }
    }

    fun isOnPhone(activity: Activity, entry: WatchEntry): Boolean {
        if (!entry.complete) return false
        val f = File(activity.app.engine.saveDir(entry.key), entry.filePath)
        return f.exists() && f.length() == entry.fileSize
    }

    /** If you stopped part-way, asks "Resume from 42:13 / Start over". Calls [start] with the start time. */
    fun askResume(activity: Activity, entry: WatchEntry?, start: (Long) -> Unit) {
        if (entry == null || !WatchRules.shouldOfferResume(entry.positionMs, entry.durationMs)) {
            if (entry != null && entry.finished) activity.app.history.restart(entry.key, entry.fileIndex)
            start(0L)
            return
        }
        AlertDialog.Builder(activity)
            .setTitle(entry.title)
            .setMessage("You stopped at ${WatchRules.clock(entry.positionMs)} of ${WatchRules.clock(entry.durationMs)}.")
            .setPositiveButton("Resume from ${WatchRules.clock(entry.positionMs)}") { _, _ ->
                start(WatchRules.resumePoint(entry.positionMs))
            }
            .setNegativeButton("Start over") { _, _ ->
                activity.app.history.restart(entry.key, entry.fileIndex)
                start(0L)
            }
            .show()
    }
}
