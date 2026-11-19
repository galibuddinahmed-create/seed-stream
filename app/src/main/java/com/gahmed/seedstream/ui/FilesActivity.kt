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
import com.gahmed.seedstream.cloud.CloudDownloads
import com.gahmed.seedstream.cloud.CloudFiles
import com.gahmed.seedstream.cloud.TbFile
import com.gahmed.seedstream.cloud.TbItem
import com.gahmed.seedstream.cloud.TorBoxApi
import com.gahmed.seedstream.cloud.TorBoxException
import com.gahmed.seedstream.data.HistoryDb
import com.gahmed.seedstream.engine.EngineService
import com.gahmed.seedstream.util.MediaFiles
import com.gahmed.seedstream.util.Net
import com.gahmed.seedstream.util.WatchRules
import org.libtorrent4j.TorrentHandle
import kotlin.concurrent.thread

/**
 * Opens a torrent and lets you pick which video to play (or plays it straight away when there's
 * only one, or when coming from your history).
 *
 * With a TorBox key saved it checks the cloud first: if TorBox has the torrent, videos play from
 * TorBox at full speed. Otherwise you choose between streaming from peers now (the phone's own
 * torrent engine) or letting TorBox fetch it first.
 */
class FilesActivity : Activity() {

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var source: String
    private var key: String? = null
    private var playIndex = -1
    private var autoPlayed = false
    private var listShown = false
    private var held = false
    private var cloudItem: TbItem? = null
    private var fetchingId = -1
    private val api by lazy { TorBoxApi(app.prefs.torboxKey) }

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
            showProblem("This link doesn't look right: ${e.message ?: "unknown problem"}")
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
        if (!listShown) return
        val item = cloudItem
        if (item != null) showCloudFiles(k, item) else app.engine.handle(k)?.let { showPeerFiles(k, it) }
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        fetchingId = -1
        if (held) key?.let { app.engine.release(it) }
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

    private fun watchedInfo(size: Long, entry: com.gahmed.seedstream.data.WatchEntry?, main: Boolean): String {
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

    // ---------------------------------------------------------------- cloud (TorBox)

    private sealed class CloudCheck {
        class Ready(val item: TbItem) : CloudCheck()
        class Fetching(val item: TbItem) : CloudCheck()
        object NotCached : CloudCheck()
        class Problem(val error: TorBoxException) : CloudCheck()
    }

    private fun startCloud() {
        val k = key ?: return
        if (!Net.allowed(this, app.prefs)) {
            waitForWifi { startCloud() }
            return
        }
        setActions()
        busy("Checking the cloud…")
        thread(isDaemon = true) {
            val result = try {
                val existing = api.findByHash(k)
                when {
                    existing != null && existing.ready -> CloudCheck.Ready(existing)
                    existing != null -> CloudCheck.Fetching(existing)
                    api.isCached(k) -> {
                        val item = api.item(api.create(source, k, onlyIfCached = true))
                        if (item.ready) CloudCheck.Ready(item) else CloudCheck.Fetching(item)
                    }
                    else -> CloudCheck.NotCached
                }
            } catch (e: TorBoxException) {
                if (e.code == "DOWNLOAD_NOT_CACHED") CloudCheck.NotCached else CloudCheck.Problem(e)
            } catch (e: Exception) {
                CloudCheck.Problem(TorBoxException("UNEXPECTED", "Something went wrong talking to TorBox."))
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                when (result) {
                    is CloudCheck.Ready -> showCloudFiles(k, result.item)
                    is CloudCheck.Fetching -> showFetching(result.item)
                    is CloudCheck.NotCached -> showNotCached()
                    is CloudCheck.Problem -> cloudProblem(result.error)
                }
            }
        }
    }

    private fun showNotCached() {
        showProblem("This one isn't in the cloud yet. Stream it from peers now, or let TorBox fetch it first: usually a few minutes for a well-shared torrent.")
        statusView.setTextColor(color(R.color.text_dim))
        setActions(
            primaryButton("Stream from peers now") { startPeers() },
            flatButton("Fetch it in the cloud") { fetchInCloud() },
        )
    }

    private fun fetchInCloud() {
        val k = key ?: return
        setActions()
        busy("Asking TorBox to fetch it…")
        thread(isDaemon = true) {
            val result: Any = try {
                api.item(api.create(source, k, onlyIfCached = false))
            } catch (e: TorBoxException) {
                e
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                when (result) {
                    is TbItem -> if (result.ready) showCloudFiles(k, result) else showFetching(result)
                    is TorBoxException -> cloudProblem(result)
                }
            }
        }
    }

    private fun showFetching(item: TbItem) {
        fetchingId = item.id
        val parts = ArrayList<String>()
        parts.add("TorBox is fetching it: ${(item.progress * 100).toInt()}%")
        if (item.speed > 0) parts.add(WatchRules.speed(item.speed))
        if (item.etaSeconds in 1..(48 * 3600)) parts.add("about ${WatchRules.duration(item.etaSeconds * 1000)} left")
        var text = parts.joinToString(" · ")
        if (item.stalled) text += "\nTorBox can't find anyone sharing this torrent yet. It may never finish."
        text += "\nIt will play here as soon as it's ready."
        busy(text)
        setActions(flatButton("Stream from peers instead") { startPeers() })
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
                    is TbItem -> if (result.ready) showCloudFiles(k, result) else showFetching(result)
                    is TorBoxException -> {
                        statusView.text = "Couldn't check TorBox just now (${result.detail}). Trying again…"
                        handler.postDelayed(cloudPoll, 30_000)
                    }
                }
            }
        }
    }

    private fun cloudProblem(e: TorBoxException) {
        showProblem(
            if (e.isBadKey) "TorBox didn't accept your API key. Check it in Settings."
            else "TorBox: ${e.detail}"
        )
        setActions(
            *listOfNotNull(
                primaryButton("Stream from peers") { startPeers() },
                if (e.isBadKey) settingsButton() else flatButton("Try the cloud again") { startCloud() },
            ).toTypedArray()
        )
    }

    private fun cloudIndexFor(k: String, f: TbFile): Int =
        CloudFiles.historyIndex(app.history.findByFile(k, f.shortName, f.size)?.fileIndex, f.id)

    private fun showCloudFiles(k: String, item: TbItem) {
        fetchingId = -1
        handler.removeCallbacks(cloudPoll)
        listShown = true
        cloudItem = item
        spinner.visibility = View.GONE
        nameView.text = item.name.ifBlank { nameView.text }
        val videos = CloudFiles.videos(item)
        statusView.setTextColor(color(R.color.good))
        statusView.text = when (videos.size) {
            0 -> "There are no video files in this torrent."
            1 -> "☁ Ready in the cloud: plays at full speed · ${WatchRules.size(item.size)}"
            else -> "☁ Ready in the cloud: plays at full speed · ${videos.size} videos · tap one to play"
        }
        setActions(flatButton("Stream from peers instead") { startPeers() })

        val history = app.history
        val biggest = videos.maxByOrNull { it.size }?.id
        list.removeAllViews()
        for (f in videos) {
            val entry = history.get(k, cloudIndexFor(k, f))
            list.addView(
                fileRow(
                    title = MediaFiles.cleanTitle(f.shortName),
                    info = watchedInfo(f.size, entry, f.id == biggest && videos.size > 1),
                    path = if (videos.size > 1) f.name else null,
                    kept = entry?.kept == true,
                    onKeep = { checked -> keepCloud(k, item, f, checked) },
                    onClick = { playCloud(k, item, f) },
                ),
                matchWrap(dp(8)),
            )
        }

        if (!autoPlayed) {
            val target = when {
                playIndex >= 0 -> {
                    val e = history.get(k, playIndex)
                    CloudFiles.fileFor(item, playIndex, e?.filePath?.substringAfterLast('/'), e?.fileSize)
                }
                videos.size == 1 -> videos[0]
                else -> null
            }
            if (target != null) {
                autoPlayed = true
                playCloud(k, item, target, finishAfter = playIndex >= 0)
            }
        }
    }

    /** Makes sure the video has a history row and returns it. */
    private fun recordCloud(k: String, item: TbItem, f: TbFile): Int {
        val idx = cloudIndexFor(k, f)
        val existing = app.history.get(k, idx)
        app.history.touch(
            k, idx, MediaFiles.cleanTitle(f.shortName), item.name,
            existing?.filePath ?: f.name, f.size, source,
        )
        return idx
    }

    private fun playCloud(k: String, item: TbItem, f: TbFile, finishAfter: Boolean = false) {
        val existing = app.history.get(k, cloudIndexFor(k, f))
        Nav.askResume(this, existing) { startMs ->
            val idx = recordCloud(k, item, f)
            spinner.visibility = View.VISIBLE
            thread(isDaemon = true) {
                val result: Any = try {
                    api.link(item.id, f.id)
                } catch (e: TorBoxException) {
                    e
                }
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    spinner.visibility = View.GONE
                    when (result) {
                        is String -> {
                            startActivity(PlayerActivity.cloudIntent(this, k, idx, startMs, result, item.id, f.id))
                            if (finishAfter) finish()
                        }
                        is TorBoxException -> toast("TorBox: ${result.detail}")
                    }
                }
            }
        }
    }

    private fun keepCloud(k: String, item: TbItem, f: TbFile, keep: Boolean) {
        val idx = recordCloud(k, item, f)
        if (!keep) {
            CloudDownloads.cancel(this, k, idx)
            toast("Not kept: it may be deleted later to free up space.")
            return
        }
        val entry = app.history.get(k, idx) ?: return
        thread(isDaemon = true) {
            val message = CloudDownloads.keep(this, entry, item.id, f.id)
            runOnUiThread {
                toast(message ?: "Downloading it to your phone at full speed. Progress shows in your notifications.")
            }
        }
    }

    // ---------------------------------------------------------------- peers (the phone's own torrent engine)

    private fun startPeers() {
        val k = key ?: return
        fetchingId = -1
        handler.removeCallbacks(cloudPoll)
        cloudItem = null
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
            val entry = history.get(k, v.index) ?: history.findByFile(k, v.name, v.size)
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
                    videos.firstOrNull { e != null && it.name == e.filePath.substringAfterLast('/') && it.size == e.fileSize }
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
        history.resolveEngineIndex(k, v.index, v.name, v.size)
        history.touch(k, v.index, MediaFiles.cleanTitle(v.name), th.torrentFile().name(), v.path, v.size, source)
    }

    private fun setPeerKeep(k: String, th: TorrentHandle, v: VideoFile, keep: Boolean) {
        recordPeers(k, th, v)
        app.engine.setKept(k, v.index, keep, null)
        if (keep) toast("It will finish downloading and stay on your phone, even after you leave this screen.")
    }

    private fun playPeers(k: String, th: TorrentHandle, v: VideoFile, finishAfter: Boolean = false) {
        app.history.resolveEngineIndex(k, v.index, v.name, v.size)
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
