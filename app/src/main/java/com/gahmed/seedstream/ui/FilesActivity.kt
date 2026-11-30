package com.gahmed.seedstream.ui

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import com.gahmed.seedstream.R
import com.gahmed.seedstream.app
import com.gahmed.seedstream.cloud.Account
import com.gahmed.seedstream.cloud.CloudFiles
import com.gahmed.seedstream.cloud.TbItem
import com.gahmed.seedstream.cloud.TorBoxApi
import com.gahmed.seedstream.cloud.TorBoxException
import com.gahmed.seedstream.data.HistoryDb
import com.gahmed.seedstream.data.WatchEntry
import com.gahmed.seedstream.engine.EngineService
import com.gahmed.seedstream.util.MediaFiles
import com.gahmed.seedstream.util.Net
import com.gahmed.seedstream.util.WatchRules
import org.libtorrent4j.TorrentHandle
import kotlin.concurrent.thread

/**
 * Opens a torrent.
 *
 * With TorBox switched on, it's saved to the account (and to AirLock, when that setting is on)
 * and its page in the library opens. While TorBox fetches it, or if TorBox has a problem, it can
 * be streamed from peers instead: the phone's own torrent engine, with a list of its videos.
 */
class FilesActivity : Activity() {

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var source: String
    private var key: String? = null
    private var playIndex = -1
    private var autoPlayed = false
    private var listShown = false
    private var held = false
    private var fetchingId = -1
    private var toldLibrary = false
    private val api by lazy { Account.api(this) }

    private lateinit var nameView: TextView
    private lateinit var statusView: TextView
    private lateinit var spinner: ProgressBar
    private lateinit var actions: LinearLayout
    private lateinit var list: LinearLayout

    private val peerPoll = object : Runnable {
        override fun run() {
            updatePeers()
            if (!listShown) handler.postDelayed(this, 500)
        }
    }
    private val cloudPoll = Runnable { pollCloud() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        source = intent.getStringExtra(EXTRA_SOURCE) ?: run { finish(); return }
        playIndex = intent.getIntExtra(EXTRA_PLAY_INDEX, -1)
        autoPlayed = savedInstanceState?.getBoolean("auto_played") ?: false
        buildScreen()

        val engine = app.engine
        nameView.text = engine.magnetName(source) ?: "Opening…"
        key = try {
            engine.keyOf(source)
        } catch (e: Exception) {
            showProblem("This link doesn't work. It may have been cut short when copying: copy the whole link and try again.")
            setActions(primaryButton("Back") { finish() })
            return
        }
        if (app.prefs.cloudReady) startCloud() else startPeers()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("auto_played", autoPlayed)
    }

    override fun onResume() {
        super.onResume()
        // Coming back from the player: refresh the watched / kept marks.
        val k = key ?: return
        if (listShown) app.engine.handle(k)?.let { showPeerFiles(k, it) }
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        fetchingId = -1
        if (held) key?.let { app.engine.release(it) }
        if (toldLibrary) app.library.refresh()
        super.onDestroy()
    }

    private fun buildScreen() {
        val root = vertical(18)
        val scroll = ScrollView(this).apply { addView(root) }
        setContentView(scroll)
        scroll.padForSystemBars()

        nameView = label("", 20f, bold = true)
        root.addView(nameView)
        val statusRow = horizontal()
        spinner = ProgressBar(this).apply { isIndeterminate = true }
        statusRow.addView(spinner, LinearLayout.LayoutParams(dp(28), dp(28)))
        statusView = label("", 14f, dim = true).apply { setPadding(dp(10), 0, 0, 0) }
        statusRow.addView(statusView, weighted())
        root.addView(statusRow, matchWrap(dp(10)))
        actions = horizontal()
        root.addView(actions, matchWrap(dp(8)))
        list = vertical()
        root.addView(list, matchWrap(dp(12)))
    }

    // ---------------------------------------------------------------- shared bits

    private fun busy(text: String) {
        spinner.visibility = View.VISIBLE
        statusView.setTextColor(color(R.color.text_dim))
        statusView.text = text
    }

    private fun showProblem(text: String) {
        spinner.visibility = View.GONE
        statusView.text = text
        statusView.setTextColor(color(R.color.problem))
    }

    private fun setActions(vararg buttons: View) {
        actions.removeAllViews()
        for (b in buttons) actions.addView(b)
    }

    private fun settingsButton() = flatButton("Open Settings") { startActivity(Intent(this, SettingsActivity::class.java)) }

    /** Wi-Fi only is on and the phone is on mobile data: wait, and try [retry] every few seconds. */
    private fun waitForWifi(retry: () -> Unit) {
        showProblem("You're on mobile data and \"Wi-Fi only\" is on. Connect to Wi-Fi, or turn Wi-Fi only off in Settings.")
        setActions(settingsButton())
        handler.postDelayed({ if (!isFinishing) retry() }, 3_000)
    }

    private fun fileRow(
        title: String,
        info: String,
        path: String?,
        kept: Boolean,
        onKeep: (Boolean) -> Unit,
        onClick: () -> Unit,
    ): LinearLayout = card().apply {
        addView(label(title, 15f, bold = true))
        addView(label(info, 13f, dim = true))
        if (path != null) addView(label(path, 11f, dim = true))
        addView(CheckBox(context).apply {
            text = "Keep for offline"
            setTextColor(color(R.color.text_dim))
            isChecked = kept
            setOnCheckedChangeListener { _, checked -> onKeep(checked) }
        })
        setOnClickListener { onClick() }
    }

    private fun watchedInfo(size: Long, entry: WatchEntry?, main: Boolean): String {
        val info = ArrayList<String>()
        info.add(WatchRules.size(size))
        if (main) info.add("main video")
        if (entry != null) {
            when {
                entry.finished -> info.add("✓ watched")
                entry.durationMs > 0 && entry.positionMs > 0 -> info.add("${(entry.progress * 100).toInt()}% watched")
            }
            if (entry.complete) info.add("on phone")
        }
        return info.joinToString(" · ")
    }

    // ---------------------------------------------------------------- saving to TorBox

    private sealed class SaveResult {
        class Saved(val item: TbItem) : SaveResult()
        object Queued : SaveResult()
        class Problem(val error: TorBoxException) : SaveResult()
    }

    private fun startCloud() {
        val k = key ?: return
        if (!Net.allowed(this, app.prefs)) {
            waitForWifi { startCloud() }
            return
        }
        setActions()
        busy("Saving to ${Account.name(this)}…")
        thread(isDaemon = true) {
            val result = try {
                SaveResult.Saved(saveToTorBox(k))
            } catch (e: TorBoxException) {
                if (e.code == TorBoxApi.QUEUED) SaveResult.Queued else SaveResult.Problem(e)
            } catch (e: Exception) {
                SaveResult.Problem(TorBoxException("UNEXPECTED", "Something went wrong talking to ${Account.name(this)}."))
            }
            runOnUiThread {
                // Even if this screen has closed, it's on the account now: tell the library.
                val closed = isFinishing || isDestroyed
                when (result) {
                    is SaveResult.Saved -> {
                        toldLibrary = true
                        app.library.added(result.item) { if (!isFinishing && !isDestroyed) showState(k, result.item) }
                    }
                    is SaveResult.Queued -> {
                        app.library.addedToQueue(k)
                        if (!closed) showQueued()
                    }
                    is SaveResult.Problem -> if (!closed) cloudProblem(result.error)
                }
            }
        }
    }

    private fun saveToTorBox(k: String): TbItem {
        // Already on the account: adding it again would use up one of the plan's downloads.
        val existing = api.findByHash(k)
        if (existing != null && !existing.gone) return existing
        val item = api.item(api.create(source, k, onlyIfCached = false))
        if (item.gone) {
            throw TorBoxException(
                "GONE",
                "TorBox no longer has these files. Use Re-download on torbox.app, or stream from peers.",
            )
        }
        return item
    }

    private fun showState(k: String, item: TbItem) {
        when {
            item.playable -> openInLibrary(k, item) // on your PC: plays while it downloads
            item.gone -> cloudProblem(TorBoxException("GONE", "TorBox couldn't fetch this torrent."))
            else -> showFetching(item)
        }
    }

    private fun showQueued() {
        spinner.visibility = View.GONE
        statusView.setTextColor(color(R.color.text_dim))
        statusView.text = "TorBox put it in your queue, because all your plan's downloads are busy. " +
            "It appears in your library once it starts."
        setActions(
            primaryButton("Back to library") { finish() },
            flatButton("Stream from peers") { startPeers() },
        )
    }

    private fun showFetching(item: TbItem) {
        fetchingId = item.id
        if (item.name.isNotBlank()) nameView.text = item.name
        val parts = ArrayList<String>()
        parts.add("Saved. ${Account.Name(this)} is fetching it: ${(item.progress * 100).toInt()}%")
        if (item.speed > 0) parts.add(WatchRules.speed(item.speed))
        if (item.etaSeconds in 1..(48 * 3600)) parts.add("about ${WatchRules.duration(item.etaSeconds * 1000)} left")
        var text = parts.joinToString(" · ")
        if (item.stalled) text += "\n${Account.Name(this)} can't find anyone sharing this torrent yet. It may never finish."
        text += "\nYou don't need to wait here: it appears in your library when it's ready."
        busy(text)
        setActions(
            primaryButton("Back to library") { finish() },
            flatButton("Stream from peers") { startPeers() },
        )
        handler.removeCallbacks(cloudPoll)
        handler.postDelayed(cloudPoll, 15_000)
    }

    private fun pollCloud() {
        val id = fetchingId
        val k = key ?: return
        if (id < 0) return
        thread(isDaemon = true) {
            val result: Any = try {
                api.item(id)
            } catch (e: TorBoxException) {
                e
            }
            runOnUiThread {
                if (isFinishing || isDestroyed || fetchingId != id) return@runOnUiThread
                when (result) {
                    is TbItem ->
                        if (result.fetching && !result.playable) showFetching(result)
                        else app.library.added(result) { if (!isFinishing && !isDestroyed) showState(k, result) }
                    is TorBoxException -> {
                        statusView.text = "Couldn't check ${Account.name(this)} just now (${result.detail}). Trying again…"
                        handler.postDelayed(cloudPoll, 30_000)
                    }
                }
            }
        }
    }

    private fun cloudProblem(e: TorBoxException) {
        fetchingId = -1
        showProblem(
            when {
                e.isBadKey && Account.isPc(this) -> "Your PC doesn't know this phone any more. Pair it again in Settings."
                e.isBadKey -> "TorBox didn't accept your API key. Check it in Settings."
                else -> "${Account.Name(this)}: ${e.detail}"
            }
        )
        setActions(
            primaryButton("Stream from peers") { startPeers() },
            if (e.isBadKey) settingsButton() else flatButton("Try ${Account.name(this)} again") { startCloud() },
        )
    }

    /** It's ready: play the video that was asked for, or open its page in the library. */
    private fun openInLibrary(k: String, item: TbItem) {
        fetchingId = -1
        handler.removeCallbacks(cloudPoll)
        spinner.visibility = View.GONE
        val library = app.library

        if (playIndex >= 0 && !autoPlayed) {
            val row = app.history.get(k, playIndex)
            val file = CloudFiles.fileFor(item, playIndex, row?.filePath, row?.fileSize)
            val found = file?.let { library.video(item.hash.lowercase(), MediaFiles.safePath(it.name), it.size) }
            if (found != null) {
                autoPlayed = true
                statusView.setTextColor(color(R.color.text_dim))
                statusView.text = "Ready."
                setActions(primaryButton("Back to library") { finish() })
                Playback.play(this, found.first, found.second, ask = true, onFailed = { finish() }, started = { finish() })
                return
            }
        }

        val titles = library.titlesIn(item.hash)
        when (titles.size) {
            0 -> {
                showProblem("Saved to ${Account.name(this)}, but there are no videos in it to show in your library.")
                setActions(primaryButton("Back to library") { finish() })
            }
            1 -> {
                val title = titles[0]
                val season = title.videos.firstOrNull { it.item.id == item.id && !it.isExtra }?.season
                startActivity(TitleActivity.intent(this, title.key, season))
                finish()
            }
            else -> {
                toast("Saved to your library: ${titles.size} titles.")
                finish()
            }
        }
    }

    // ---------------------------------------------------------------- peers (the phone's own torrent engine)

    private fun startPeers() {
        val k = key ?: return
        if (app.history.forTorrent(k).any { app.history.cloudDownloadFor(k, it.fileIndex) != null }) {
            toast("This is downloading to your phone from ${Account.name(this)}. Let that finish, or stop keeping it, first.")
            return
        }
        fetchingId = -1
        handler.removeCallbacks(cloudPoll)
        listShown = false
        list.removeAllViews()
        setActions()
        if (!held) {
            // Hold it before adding, so it isn't tidied away while this screen is open.
            app.engine.hold(k)
            held = true
        }
        connect()
    }

    private fun connect() {
        if (!Net.allowed(this, app.prefs)) {
            waitForWifi { connect() }
            return
        }
        setActions()
        busy("Connecting to peers…")
        val engine = app.engine
        engine.worker.execute {
            val error = try {
                engine.add(source)
                null
            } catch (e: Exception) {
                e.message ?: "unknown problem"
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (error != null) {
                    showProblem("Couldn't open this torrent: $error")
                } else {
                    EngineService.start(this)
                    handler.post(peerPoll)
                }
            }
        }
    }

    private fun updatePeers() {
        val k = key ?: return
        val engine = app.engine
        val th = engine.handle(k) ?: return
        if (engine.hasMetadata(th)) {
            showPeerFiles(k, th)
            return
        }
        val status = try {
            th.status()
        } catch (e: Exception) {
            return
        }
        statusView.text = "Finding the torrent's file list… connected to ${status.numPeers()} peers " +
            "(${engine.session.dhtNodes()} DHT nodes). Popular torrents take a few seconds."
    }

    private data class VideoFile(val index: Int, val path: String, val name: String, val size: Long)

    private fun videosOf(th: TorrentHandle): List<VideoFile> {
        val fs = th.torrentFile().files()
        return (0 until fs.numFiles())
            .filter { !fs.padFileAt(it) && MediaFiles.isVideo(fs.filePath(it)) }
            .map { VideoFile(it, fs.filePath(it), fs.fileName(it), fs.fileSize(it)) }
            .sortedWith { a, b -> MediaFiles.naturalCompare(a.path, b.path) }
    }

    private fun showPeerFiles(k: String, th: TorrentHandle) {
        listShown = true
        spinner.visibility = View.GONE
        val ti = th.torrentFile()
        nameView.text = ti.name()
        val videos = videosOf(th)
        val history = app.history
        statusView.setTextColor(color(R.color.text_dim))
        statusView.text = when (videos.size) {
            0 -> "There are no video files in this torrent."
            1 -> "1 video · ${WatchRules.size(ti.totalSize())} · streaming from peers"
            else -> "${videos.size} videos · ${WatchRules.size(ti.totalSize())} · tap one to play"
        }
        setActions()
        list.removeAllViews()
        val biggest = videos.maxByOrNull { it.size }?.index
        for (v in videos) {
            val entry = history.get(k, v.index) ?: history.findByFile(k, v.path, v.size)
            list.addView(
                fileRow(
                    title = MediaFiles.cleanTitle(v.name),
                    info = watchedInfo(v.size, entry, v.index == biggest && videos.size > 1),
                    path = if (videos.size > 1) v.path else null,
                    kept = entry?.kept == true,
                    onKeep = { checked -> setPeerKeep(k, th, v, checked) },
                    onClick = { playPeers(k, th, v) },
                ),
                matchWrap(dp(8)),
            )
        }

        if (!autoPlayed) {
            val target = when {
                playIndex >= HistoryDb.CLOUD_INDEX_BASE -> {
                    val e = history.get(k, playIndex)
                    videos.firstOrNull { e != null && it.size == e.fileSize && MediaFiles.samePath(it.path, e.filePath) }
                }
                playIndex >= 0 -> videos.firstOrNull { it.index == playIndex }
                videos.size == 1 -> videos[0]
                else -> null
            }
            if (target != null) {
                autoPlayed = true
                playPeers(k, th, target, finishAfter = playIndex >= 0)
            }
        }
    }

    private fun recordPeers(k: String, th: TorrentHandle, v: VideoFile) {
        val history = app.history
        history.resolveEngineIndex(k, v.index, v.path, v.size)
        history.touch(k, v.index, MediaFiles.cleanTitle(v.name), th.torrentFile().name(), v.path, v.size, source)
    }

    private fun setPeerKeep(k: String, th: TorrentHandle, v: VideoFile, keep: Boolean) {
        recordPeers(k, th, v)
        app.engine.setKept(k, v.index, keep, null)
        if (keep) toast("It will finish downloading and stay on your phone, even after you leave this screen.")
    }

    private fun playPeers(k: String, th: TorrentHandle, v: VideoFile, finishAfter: Boolean = false) {
        app.history.resolveEngineIndex(k, v.index, v.path, v.size)
        val existing = app.history.get(k, v.index)
        Nav.askResume(this, existing) { startMs ->
            recordPeers(k, th, v)
            startActivity(PlayerActivity.streamIntent(this, k, v.index, startMs))
            if (finishAfter) finish()
        }
    }

    companion object {
        const val EXTRA_SOURCE = "source"
        const val EXTRA_PLAY_INDEX = "play_index"
    }
}
