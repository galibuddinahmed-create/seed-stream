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
import com.gahmed.seedstream.engine.EngineService
import com.gahmed.seedstream.util.MediaFiles
import com.gahmed.seedstream.util.Net
import com.gahmed.seedstream.util.WatchRules
import org.libtorrent4j.TorrentHandle

/**
 * Opens a torrent: connects, fetches its file list, and lets you pick which video to play
 * (or plays it straight away when there's only one, or when coming from your history).
 */
class FilesActivity : Activity() {

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var source: String
    private var key: String? = null
    private var playIndex = -1
    private var autoPlayed = false
    private var listShown = false

    private lateinit var nameView: TextView
    private lateinit var statusView: TextView
    private lateinit var spinner: ProgressBar
    private lateinit var list: LinearLayout
    private lateinit var settingsButton: View

    private val poll = object : Runnable {
        override fun run() {
            update()
            if (!listShown) handler.postDelayed(this, 500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        source = intent.getStringExtra(EXTRA_SOURCE) ?: run { finish(); return }
        playIndex = intent.getIntExtra(EXTRA_PLAY_INDEX, -1)
        autoPlayed = savedInstanceState?.getBoolean("auto_played") ?: false
        buildScreen()

        val engine = app.engine
        nameView.text = engine.magnetName(source) ?: "Opening…"
        val k = try {
            engine.keyOf(source)
        } catch (e: Exception) {
            showProblem("This link doesn't look right: ${e.message ?: "unknown problem"}")
            return
        }
        key = k
        // Hold it before adding, so it isn't tidied away while this screen is open.
        engine.hold(k)
        connect()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("auto_played", autoPlayed)
    }

    override fun onResume() {
        super.onResume()
        if (listShown) key?.let { k -> app.engine.handle(k)?.let { showFiles(k, it) } }
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        key?.let { app.engine.release(it) }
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
        settingsButton = flatButton("Open Settings") { startActivity(Intent(this, SettingsActivity::class.java)) }
            .apply { visibility = View.GONE }
        root.addView(settingsButton)
        list = vertical()
        root.addView(list, matchWrap(dp(12)))
    }

    private fun connect() {
        if (!Net.allowed(this, app.prefs)) {
            showProblem("You're on mobile data and \"Wi-Fi only\" is on. Connect to Wi-Fi, or turn Wi-Fi only off in Settings.")
            settingsButton.visibility = View.VISIBLE
            handler.postDelayed({ if (!isFinishing) connect() }, 3_000)
            return
        }
        settingsButton.visibility = View.GONE
        statusView.text = "Connecting…"
        spinner.visibility = View.VISIBLE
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
                    handler.post(poll)
                }
            }
        }
    }

    private fun update() {
        val k = key ?: return
        val engine = app.engine
        val th = engine.handle(k) ?: return
        if (engine.hasMetadata(th)) {
            showFiles(k, th)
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

    private fun showProblem(text: String) {
        spinner.visibility = View.GONE
        statusView.text = text
        statusView.setTextColor(color(R.color.problem))
    }

    private data class VideoFile(val index: Int, val path: String, val name: String, val size: Long)

    private fun videosOf(th: TorrentHandle): List<VideoFile> {
        val fs = th.torrentFile().files()
        return (0 until fs.numFiles())
            .filter { !fs.padFileAt(it) && MediaFiles.isVideo(fs.filePath(it)) }
            .map { VideoFile(it, fs.filePath(it), fs.fileName(it), fs.fileSize(it)) }
            .sortedWith { a, b -> MediaFiles.naturalCompare(a.path, b.path) }
    }

    private fun showFiles(k: String, th: TorrentHandle) {
        listShown = true
        spinner.visibility = View.GONE
        val ti = th.torrentFile()
        nameView.text = ti.name()
        val videos = videosOf(th)
        val history = app.history.forTorrent(k).associateBy { it.fileIndex }
        statusView.setTextColor(color(R.color.text_dim))
        statusView.text = when (videos.size) {
            0 -> "There are no video files in this torrent."
            1 -> "1 video · ${WatchRules.size(ti.totalSize())}"
            else -> "${videos.size} videos · ${WatchRules.size(ti.totalSize())} · tap one to play"
        }
        list.removeAllViews()
        val biggest = videos.maxByOrNull { it.size }?.index
        for (v in videos) {
            val entry = history[v.index]
            val row = card()
            row.addView(label(MediaFiles.cleanTitle(v.name), 15f, bold = true))
            val info = ArrayList<String>()
            info.add(WatchRules.size(v.size))
            if (v.index == biggest && videos.size > 1) info.add("main video")
            if (entry != null) {
                when {
                    entry.finished -> info.add("✓ watched")
                    entry.durationMs > 0 && entry.positionMs > 0 -> info.add("${(entry.progress * 100).toInt()}% watched")
                }
                if (entry.complete) info.add("downloaded")
            }
            row.addView(label(info.joinToString(" · "), 13f, dim = true))
            if (videos.size > 1) row.addView(label(v.path, 11f, dim = true))
            val keep = CheckBox(this).apply {
                text = "Keep for offline"
                setTextColor(color(R.color.text_dim))
                isChecked = entry?.kept == true
                setOnCheckedChangeListener { _, checked -> setKeep(k, th, v, checked) }
            }
            row.addView(keep)
            row.setOnClickListener { play(k, th, v) }
            list.addView(row, matchWrap(dp(8)))
        }

        if (!autoPlayed) {
            val target = when {
                playIndex >= 0 -> videos.firstOrNull { it.index == playIndex }
                videos.size == 1 -> videos[0]
                else -> null
            }
            if (target != null) {
                autoPlayed = true
                play(k, th, target, finishAfter = playIndex >= 0)
            }
        }
    }

    private fun setKeep(k: String, th: TorrentHandle, v: VideoFile, keep: Boolean) {
        recordInHistory(k, th, v)
        app.engine.setKept(k, v.index, keep, null)
        if (keep) toast("It will finish downloading and stay on your phone, even after you leave this screen.")
    }

    private fun recordInHistory(k: String, th: TorrentHandle, v: VideoFile) {
        app.history.touch(k, v.index, MediaFiles.cleanTitle(v.name), th.torrentFile().name(), v.path, v.size, source)
    }

    private fun play(k: String, th: TorrentHandle, v: VideoFile, finishAfter: Boolean = false) {
        val existing = app.history.get(k, v.index)
        Nav.askResume(this, existing) { startMs ->
            recordInHistory(k, th, v)
            startActivity(PlayerActivity.streamIntent(this, k, v.index, startMs))
            if (finishAfter) finish()
        }
    }

    companion object {
        const val EXTRA_SOURCE = "source"
        const val EXTRA_PLAY_INDEX = "play_index"
    }
}
