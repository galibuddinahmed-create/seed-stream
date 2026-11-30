package com.gahmed.seedstream.ui

import android.app.Activity
import android.app.AlertDialog
import com.gahmed.seedstream.app
import com.gahmed.seedstream.cloud.Account
import com.gahmed.seedstream.cloud.CloudDownloads
import com.gahmed.seedstream.data.HistoryDb
import com.gahmed.seedstream.data.WatchEntry
import com.gahmed.seedstream.engine.EngineService
import com.gahmed.seedstream.util.MediaFiles
import com.gahmed.seedstream.util.Net
import java.io.File
import kotlin.concurrent.thread

/** What you can do with a row of history: play, keep, delete from the phone, forget. */
object HistoryActions {

    fun play(activity: Activity, entry: WatchEntry, ask: Boolean = true) {
        val found = activity.app.library.video(entry.key, entry.filePath, entry.fileSize)
        if (found != null && found.second.item.playable) Playback.play(activity, found.first, found.second, ask)
        else Nav.openEntry(activity, entry)
    }

    fun options(activity: Activity, entry: WatchEntry, changed: () -> Unit) {
        val names = ArrayList<String>()
        val actions = ArrayList<() -> Unit>()
        fun option(name: String, action: () -> Unit) {
            names.add(name)
            actions.add(action)
        }
        option(if (entry.kept) "Stop keeping for offline" else "Keep for offline") { toggleKeep(activity, entry, changed) }
        if (entry.kept || entry.complete) option("Delete from this phone") { deleteFromPhone(activity, entry, changed) }
        option("Remove from history") {
            if (activity.app.history.cloudDownloadFor(entry.key, entry.fileIndex) != null) {
                CloudDownloads.cancel(activity, entry.key, entry.fileIndex)
            }
            activity.app.history.remove(entry.key, entry.fileIndex)
            changed()
        }
        AlertDialog.Builder(activity)
            .setTitle(entry.title)
            .setItems(names.toTypedArray()) { _, which -> actions[which]() }
            .show()
    }

    private fun toggleKeep(activity: Activity, entry: WatchEntry, changed: () -> Unit) {
        val app = activity.app
        val found = app.library.video(entry.key, entry.filePath, entry.fileSize)
        if (found != null && found.second.item.ready) {
            Playback.setKept(activity, found.first, found.second, !entry.kept, changed)
            return
        }
        if (entry.kept) {
            CloudDownloads.cancel(activity, entry.key, entry.fileIndex)
            changed()
            return
        }
        if (entry.complete) {
            app.history.setKept(entry.key, entry.fileIndex, true)
            changed()
            return
        }
        if (HistoryDb.isCloudIndex(entry.fileIndex)) {
            activity.toast("Asking ${Account.name(activity)}…")
            thread(isDaemon = true) {
                val message = CloudDownloads.keepFromHistory(activity, entry)
                activity.runOnUiThread {
                    activity.toast(message ?: "Downloading it to your phone. Progress shows in your notifications.")
                    changed()
                }
            }
            return
        }
        app.engine.setKept(entry.key, entry.fileIndex, true, null)
        if (Net.allowed(activity, app.prefs)) {
            app.engine.resumeKeptDownloads()
            EngineService.start(activity)
            activity.toast("Downloading in the background. It will stay on your phone.")
        } else {
            activity.toast("Will download when you're on Wi-Fi.")
        }
        changed()
    }

    /** Only this video: other kept episodes from the same torrent stay. */
    fun deleteFromPhone(activity: Activity, entry: WatchEntry, changed: () -> Unit) {
        AlertDialog.Builder(activity)
            .setMessage("Delete “${entry.title}” from this phone? It stays in ${Account.name(activity)} and in your history.")
            .setPositiveButton("Delete") { _, _ ->
                val app = activity.app
                val path = MediaFiles.safePath(entry.filePath)
                if (path.isEmpty() || entry.key in app.engine.activeKeys()) {
                    activity.toast("It's being used right now. Try again in half a minute.")
                } else {
                    CloudDownloads.cancel(activity, entry.key, entry.fileIndex)
                    File(app.engine.saveDir(entry.key), path).delete()
                    app.engine.forgetResume(entry.key)
                    app.history.clearDownload(entry.key, entry.fileIndex)
                    changed()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
}
