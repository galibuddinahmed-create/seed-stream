package com.gahmed.seedstream.ui

import android.app.Activity
import android.os.SystemClock
import android.util.Log
import com.gahmed.seedstream.app
import com.gahmed.seedstream.cloud.Account
import com.gahmed.seedstream.cloud.CloudDownloads
import com.gahmed.seedstream.cloud.CloudFiles
import com.gahmed.seedstream.cloud.TorBoxException
import com.gahmed.seedstream.data.WatchEntry
import com.gahmed.seedstream.library.Library
import com.gahmed.seedstream.library.Title
import com.gahmed.seedstream.library.Video
import com.gahmed.seedstream.util.Net
import com.gahmed.seedstream.util.WatchRules
import java.net.URLEncoder
import kotlin.concurrent.thread

/** Playing and keeping videos from the library: from the phone when they're on it, else from TorBox. */
object Playback {

    // A second tap while the link loads mustn't open a second player. Forgotten after a minute, in case
    // the answer never came back.
    private var openingSince = 0L

    /**
     * @param ask show "Resume / Start over"; buttons that already say Resume or Next don't ask.
     * @param started called once the player has been opened.
     */
    fun play(
        activity: Activity,
        title: Title,
        video: Video,
        ask: Boolean,
        onFailed: () -> Unit = {},
        started: () -> Unit = {},
    ) {
        val entry = entryFor(activity, video)
        val begin: (Long) -> Unit = { startMs -> start(activity, title, video, startMs, onFailed, started) }
        when {
            ask -> Nav.askResume(activity, entry, begin)
            entry != null && WatchRules.shouldOfferResume(entry.positionMs, entry.durationMs) ->
                begin(WatchRules.resumePoint(entry.positionMs))
            else -> {
                if (entry != null && entry.finished) activity.app.history.restart(entry.key, entry.fileIndex)
                begin(0L)
            }
        }
    }

    private fun entryFor(activity: Activity, video: Video): WatchEntry? =
        activity.app.history.findByFile(video.hash, video.path, video.file.size)

    /** Makes sure the video has its history row, with an up-to-date name. */
    fun record(activity: Activity, title: Title, video: Video): WatchEntry? {
        val history = activity.app.history
        val existing = entryFor(activity, video)
        val index = CloudFiles.historyIndex(existing?.fileIndex, video.file.id)
        val name = Library.fullName(title, video, activity.app.library.guide(title))
        history.touch(
            key = video.hash,
            fileIndex = index,
            title = name,
            torrentName = video.item.name,
            filePath = existing?.filePath ?: video.path,
            fileSize = video.file.size,
            source = existing?.source?.ifBlank { null } ?: magnetFor(video),
        )
        return history.get(video.hash, index)
    }

    /** Enough to find the torrent again if TorBox ever removes it. */
    fun magnetFor(video: Video): String {
        val name = URLEncoder.encode(video.item.name, "UTF-8").replace("+", "%20")
        return "magnet:?xt=urn:btih:${video.hash}&dn=$name"
    }

    private fun start(
        activity: Activity,
        title: Title,
        video: Video,
        startMs: Long,
        onFailed: () -> Unit,
        started: () -> Unit,
    ) {
        if (openingSince != 0L && SystemClock.elapsedRealtime() - openingSince < 60_000) {
            Log.w("Playback", "not starting ${video.file.id}: another one is opening")
            return
        }
        val existing = entryFor(activity, video)
        val onPhone = existing != null && Nav.isOnPhone(activity, existing)
        if (!onPhone) {
            val why = when {
                !video.item.playable && video.item.fetching -> "${Account.Name(activity)} is still fetching this one."
                !video.item.playable -> "${Account.Name(activity)} no longer has this one. Press and hold it to save it again."
                !Account.connected(activity) -> "Set up where your library lives in Settings first."
                !Net.allowed(activity, activity.app.prefs) ->
                    "You're on mobile data and Wi-Fi only is on. Connect to Wi-Fi, or change it in Settings."
                else -> null
            }
            if (why != null) {
                Log.w("Playback", "not starting ${video.file.id}: $why")
                activity.toast(why)
                onFailed()
                return
            }
        }
        val entry = record(activity, title, video) ?: return
        if (onPhone) {
            activity.startActivity(PlayerActivity.localIntent(activity, entry.key, entry.fileIndex, startMs))
            started()
            return
        }

        openingSince = SystemClock.elapsedRealtime()
        val api = Account.api(activity)
        thread(isDaemon = true) {
            var link: String? = null
            var problem = "Couldn't get the video from ${Account.name(activity)}."
            try {
                link = api.link(video.item.id, video.file.id)
            } catch (e: TorBoxException) {
                problem = "${Account.Name(activity)}: ${e.detail}"
            } catch (e: Exception) {
                // keep the general message
            }
            activity.runOnUiThread {
                openingSince = 0L
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                if (link == null) {
                    Log.w("Playback", "no link for ${video.file.id}: $problem")
                    activity.toast(problem)
                    onFailed()
                } else {
                    activity.startActivity(
                        PlayerActivity.cloudIntent(
                            activity, entry.key, entry.fileIndex, startMs, link!!, video.item.id, video.file.id,
                        )
                    )
                    started()
                }
            }
        }
    }

    /** Keep for offline, or stop keeping. */
    fun setKept(activity: Activity, title: Title, video: Video, keep: Boolean, done: () -> Unit) {
        if (!keep) {
            entryFor(activity, video)?.let { CloudDownloads.cancel(activity, it.key, it.fileIndex) }
            activity.toast("Not kept: it may be deleted from the phone later to free up space.")
            done()
            return
        }
        if (!video.item.ready) {
            activity.toast("It can be kept once it's fully downloaded.")
            return
        }
        val entry = record(activity, title, video) ?: return
        if (Nav.isOnPhone(activity, entry)) {
            activity.app.history.setKept(entry.key, entry.fileIndex, true)
            activity.toast("Kept on your phone.")
            done()
            return
        }
        thread(isDaemon = true) {
            val message = CloudDownloads.keep(activity, entry, video.item.id, video.file.id)
            activity.runOnUiThread {
                activity.toast(message ?: "Downloading it to your phone. Progress shows in your notifications.")
                done()
            }
        }
    }

    fun setWatched(activity: Activity, title: Title, video: Video, watched: Boolean) {
        val entry = record(activity, title, video) ?: return
        activity.app.history.setWatched(entry.key, entry.fileIndex, watched)
    }
}
