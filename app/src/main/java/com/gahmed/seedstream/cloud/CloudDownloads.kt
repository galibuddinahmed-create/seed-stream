package com.gahmed.seedstream.cloud

import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import android.util.Log
import com.gahmed.seedstream.app
import com.gahmed.seedstream.data.WatchEntry
import com.gahmed.seedstream.util.MediaFiles
import java.io.File

/**
 * "Keep for offline" for cloud videos: Android's download manager fetches the file from TorBox at
 * full speed into the same folder peer downloads use, so it then plays from the phone like any
 * other kept video.
 */
object CloudDownloads {

    private const val TAG = "CloudDownloads"

    /** Starts keeping [entry]. Returns a message for the person, or null when it started. Background thread. */
    fun keep(context: Context, entry: WatchEntry, torrentId: Int, fileId: Int): String? {
        val app = context.app
        if (!Account.connected(context)) return "Set up where your library lives in Settings first."
        if (entry.key in app.engine.activeKeys()) return "This video is also open as a peer download. Close it and try again."
        val dm = context.getSystemService(DownloadManager::class.java) ?: return "This phone has no download manager."
        val path = MediaFiles.safePath(entry.filePath)
        if (path.isEmpty()) return "Couldn't work out where to save this video."
        return try {
            // A half-finished copy would make the download manager save under another name.
            val target = File(app.engine.saveDir(entry.key), path)
            if (target.exists()) {
                target.delete()
                // Peer streaming's saved progress would claim pieces that are no longer on disk.
                app.engine.forgetResume(entry.key)
            }
            target.parentFile?.mkdirs()
            app.history.cloudDownloadFor(entry.key, entry.fileIndex)?.let {
                dm.remove(it)
                app.history.removeCloudDownload(it)
            }
            val request = DownloadManager.Request(Uri.parse(Account.api(context).permalink(torrentId, fileId)))
                .setTitle(entry.title)
                .setDescription("Seed Stream · keeping for offline")
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setAllowedOverMetered(!app.prefs.wifiOnly)
                .setAllowedOverRoaming(false)
                // Not setDestinationInExternalFilesDir: it breaks names containing # ? or %.
                .setDestinationUri(Uri.fromFile(target))
            val id = dm.enqueue(request)
            app.history.addCloudDownload(id, entry.key, entry.fileIndex)
            app.history.setKept(entry.key, entry.fileIndex, true)
            null
        } catch (e: Exception) {
            Log.w(TAG, "Couldn't start the download: ${e.javaClass.simpleName}")
            "Couldn't start the download on this phone."
        }
    }

    /** Stops keeping it (and stops the download if it's still running). */
    fun cancel(context: Context, key: String, index: Int) {
        val app = context.app
        app.history.cloudDownloadFor(key, index)?.let { id ->
            context.getSystemService(DownloadManager::class.java)?.remove(id)
            app.history.removeCloudDownload(id)
        }
        app.history.setKept(key, index, false)
    }

    /** How far a cloud Keep download has got, or null if none is running. */
    fun progress(context: Context, key: String, index: Int): Pair<Long, Long>? {
        val id = context.app.history.cloudDownloadFor(key, index) ?: return null
        val dm = context.getSystemService(DownloadManager::class.java) ?: return null
        return try {
            dm.query(DownloadManager.Query().setFilterById(id))?.use { c ->
                if (!c.moveToFirst()) return null
                val done = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR))
                val total = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES))
                done to total
            }
        } catch (e: Exception) {
            null
        }
    }

    /** Marks finished cloud downloads as on the phone, and forgets failed ones. */
    fun reconcile(context: Context) {
        val app = context.app
        val dm = context.getSystemService(DownloadManager::class.java) ?: return
        for ((id, key, index) in app.history.cloudDownloads()) {
            val status = try {
                dm.query(DownloadManager.Query().setFilterById(id))?.use { c ->
                    if (c.moveToFirst()) c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS)) else -1
                } ?: -1
            } catch (e: Exception) {
                continue
            }
            when (status) {
                DownloadManager.STATUS_SUCCESSFUL -> {
                    app.history.setComplete(key, index)
                    app.history.removeCloudDownload(id)
                }
                DownloadManager.STATUS_FAILED, -1 -> {
                    app.history.removeCloudDownload(id)
                    app.history.setKept(key, index, false)
                }
            }
        }
    }

    /**
     * Keep from the home screen, where only the history row is at hand: finds the torrent on the
     * TorBox account (adding it if TorBox has it ready), then starts the download.
     * Returns a message for the person, or null when it started. Background thread.
     */
    fun keepFromHistory(context: Context, entry: WatchEntry): String? {
        val app = context.app
        if (!Account.connected(context)) return "Set up where your library lives in Settings first."
        if (entry.source.isBlank()) return "This video's link wasn't saved."
        return try {
            val api = Account.api(context)
            val item = api.findByHash(entry.key) ?: run {
                if (!api.isCached(entry.key)) return "It isn't ready in the cloud. Open it and choose \"Fetch it in the cloud\" first."
                api.item(api.create(entry.source, entry.key, onlyIfCached = true))
            }
            if (!item.ready) return "It isn't fully downloaded yet. Try again when it is."
            val file = CloudFiles.fileFor(item, entry.fileIndex, entry.filePath, entry.fileSize)
                ?: return "Couldn't find this video in the cloud copy of the torrent."
            keep(context, entry, item.id, file.id)
        } catch (e: TorBoxException) {
            e.detail
        }
    }
}
