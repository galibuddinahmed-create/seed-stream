package com.gahmed.seedstream.ui

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.text.format.DateUtils
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import com.gahmed.seedstream.R
import com.gahmed.seedstream.app
import com.gahmed.seedstream.cloud.CloudDownloads
import com.gahmed.seedstream.data.HistoryDb
import com.gahmed.seedstream.data.Storage
import com.gahmed.seedstream.data.WatchEntry
import com.gahmed.seedstream.engine.EngineService
import com.gahmed.seedstream.util.Net
import com.gahmed.seedstream.util.WatchRules
import kotlin.concurrent.thread

/** Home: add a link, see what you're watching, your history and how long you've watched. */
class MainActivity : Activity() {

    private lateinit var linkInput: EditText
    private lateinit var statsView: TextView
    private lateinit var continueHeader: TextView
    private lateinit var continueList: LinearLayout
    private lateinit var historyHeader: TextView
    private lateinit var historyList: LinearLayout
    private lateinit var emptyView: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildScreen()
        askForNotifications()
        if (savedInstanceState == null) handleIntent(intent)
        resumeBackgroundWork()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        render()
        // Cloud "Keep" downloads that finished while the app was closed.
        if (app.history.cloudDownloads().isNotEmpty()) {
            thread(isDaemon = true) {
                CloudDownloads.reconcile(this)
                runOnUiThread { if (!isDestroyed) render() }
            }
        }
    }

    private fun buildScreen() {
        val root = vertical(18)
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            addView(root)
        }
        setContentView(scroll)
        scroll.padForSystemBars()

        val top = horizontal()
        top.addView(heading(getString(R.string.app_name)), weighted())
        top.addView(flatButton("Settings") { startActivity(Intent(this, SettingsActivity::class.java)) })
        root.addView(top)

        linkInput = EditText(this).apply {
            hint = "Paste a magnet link"
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            imeOptions = EditorInfo.IME_ACTION_GO
            setTextColor(color(R.color.text))
            setHintTextColor(color(R.color.text_dim))
            setOnEditorActionListener { _, _, _ -> playTypedLink(); true }
        }
        root.addView(linkInput, matchWrap(dp(10)))

        val buttons = horizontal()
        buttons.addView(flatButton("Paste") { pasteLink() })
        buttons.addView(flatButton("Open .torrent file") { pickTorrentFile() }, weighted())
        buttons.addView(primaryButton("Play") { playTypedLink() })
        root.addView(buttons, matchWrap(dp(4)))

        statsView = label("", 14f, dim = true).apply { setPadding(0, dp(14), 0, 0) }
        root.addView(statsView)

        continueHeader = section("Continue watching")
        root.addView(continueHeader)
        continueList = vertical()
        root.addView(continueList)

        historyHeader = section("History")
        root.addView(historyHeader)
        historyList = vertical()
        root.addView(historyList)

        emptyView = label(
            "Nothing watched yet.\n\nPaste a magnet link above, tap one in your browser, or open a .torrent file. " +
                "To try it out, use a free open film such as Sintel, Big Buck Bunny or Tears of Steel, " +
                "or a public-domain film from archive.org.",
            15f, dim = true,
        ).apply { setPadding(0, dp(28), 0, 0) }
        root.addView(emptyView)
    }

    private fun render() {
        val history = app.history
        val stats = history.stats()
        statsView.text = "Watched: today ${WatchRules.duration(stats.todayMs)} · last 7 days " +
            "${WatchRules.duration(stats.weekMs)} · all time ${WatchRules.duration(stats.allMs)}"

        val continuing = history.continueWatching()
        continueList.removeAllViews()
        continueHeader.visibility = if (continuing.isEmpty()) View.GONE else View.VISIBLE
        for (e in continuing) continueList.addView(continueRow(e), matchWrap(dp(8)))

        val all = history.all()
        historyList.removeAllViews()
        historyHeader.visibility = if (all.isEmpty()) View.GONE else View.VISIBLE
        for (e in all) historyList.addView(historyRow(e), matchWrap(dp(8)))

        emptyView.visibility = if (all.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun continueRow(e: WatchEntry): LinearLayout = card().apply {
        addView(label(e.title, 16f, bold = true))
        addView(ProgressBar(context, null, 0, android.R.style.Widget_Material_ProgressBar_Horizontal).apply {
            max = 1000
            progress = (e.progress * 1000).toInt()
        }, matchWrap(dp(6)))
        addView(label("${WatchRules.duration(e.remainingMs)} left · ${ago(e.lastWatched)}", 13f, dim = true))
        setOnClickListener { Nav.openEntry(this@MainActivity, e) }
        setOnLongClickListener { showOptions(e); true }
    }

    private fun historyRow(e: WatchEntry): LinearLayout = card().apply {
        addView(label(e.title, 15f, bold = true))
        val parts = ArrayList<String>()
        parts.add("Watched ${WatchRules.duration(e.watchedMs)}")
        when {
            e.finished -> parts.add("✓ Finished")
            e.durationMs > 0 -> parts.add("${(e.progress * 100).toInt()}%")
        }
        if (e.kept) parts.add(keepStatus(e))
        else if (e.complete && Nav.isOnPhone(this@MainActivity, e)) parts.add("On phone")
        parts.add(ago(e.lastWatched))
        addView(label(parts.joinToString(" · "), 13f, dim = true))
        setOnClickListener { Nav.openEntry(this@MainActivity, e) }
        setOnLongClickListener { showOptions(e); true }
    }

    private fun keepStatus(e: WatchEntry): String {
        if (e.complete) return "Kept on phone"
        val progress = CloudDownloads.progress(this, e.key, e.fileIndex) ?: return "Keeping… downloading"
        val (done, total) = progress
        return if (total > 0) "Keeping… ${done * 100 / total}%" else "Keeping… starting"
    }

    private fun ago(time: Long): String =
        DateUtils.getRelativeTimeSpanString(time, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS).toString()

    private fun showOptions(e: WatchEntry) {
        val keepLabel = if (e.kept) "Stop keeping for offline" else "Keep for offline"
        val options = arrayOf(keepLabel, "Delete downloaded video", "Remove from history")
        AlertDialog.Builder(this)
            .setTitle(e.title)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> toggleKeep(e)
                    1 -> deleteDownload(e)
                    2 -> {
                        app.history.remove(e.key, e.fileIndex)
                        render()
                    }
                }
            }
            .show()
    }

    private fun toggleKeep(e: WatchEntry) {
        val keep = !e.kept
        if (HistoryDb.isCloudIndex(e.fileIndex)) {
            // First watched from TorBox: keep it by downloading from the cloud.
            if (!keep) {
                CloudDownloads.cancel(this, e.key, e.fileIndex)
                render()
                return
            }
            toast("Asking TorBox…")
            thread(isDaemon = true) {
                val message = CloudDownloads.keepFromHistory(this, e)
                runOnUiThread {
                    toast(message ?: "Downloading it to your phone at full speed. Progress shows in your notifications.")
                    render()
                }
            }
            return
        }
        app.engine.setKept(e.key, e.fileIndex, keep, null)
        if (keep && !e.complete) {
            if (!Net.allowed(this, app.prefs)) {
                toast("Will download when you're on Wi-Fi.")
            } else {
                // Open it so it can finish downloading in the background.
                app.engine.resumeKeptDownloads()
                EngineService.start(this)
                toast("Downloading in the background. It will stay on your phone.")
            }
        }
        render()
    }

    private fun deleteDownload(e: WatchEntry) {
        AlertDialog.Builder(this)
            .setMessage("Delete the downloaded files for \"${e.torrentName.ifBlank { e.title }}\"? Your watch history stays.")
            .setPositiveButton("Delete") { _, _ ->
                // Stop any cloud Keep downloads for this torrent first.
                for (row in app.history.forTorrent(e.key)) {
                    if (app.history.cloudDownloadFor(row.key, row.fileIndex) != null) {
                        CloudDownloads.cancel(this, row.key, row.fileIndex)
                    }
                }
                if (app.engine.deleteDownload(e.key)) {
                    toast("Deleted.")
                    linkInput.postDelayed({ render() }, 800)
                } else {
                    toast("It's playing right now. Close the player first.")
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ---------------------------------------------------------------- adding links

    private fun playTypedLink() {
        val text = linkInput.text.toString().trim()
        val magnet = findMagnet(text)
        if (magnet == null) {
            toast("That isn't a magnet link. It should start with magnet:?")
            return
        }
        linkInput.setText("")
        Nav.openSource(this, magnet)
    }

    private fun pasteLink() {
        val clip = getSystemService(ClipboardManager::class.java)?.primaryClip
        val text = if (clip != null && clip.itemCount > 0) clip.getItemAt(0).coerceToText(this).toString() else ""
        val magnet = findMagnet(text)
        if (magnet == null) {
            toast("No magnet link in the clipboard.")
            return
        }
        linkInput.setText(magnet)
        linkInput.setSelection(0)
    }

    private fun pickTorrentFile() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType("*/*")
            .putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/x-bittorrent", "application/octet-stream"))
        try {
            startActivityForResult(intent, REQUEST_TORRENT)
        } catch (e: Exception) {
            toast("No file picker found on this phone.")
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_TORRENT && resultCode == RESULT_OK) data?.data?.let { openTorrentUri(it) }
    }

    private fun handleIntent(intent: Intent?) {
        intent ?: return
        when (intent.action) {
            Intent.ACTION_VIEW -> {
                val uri = intent.data ?: return
                if (uri.scheme.equals("magnet", ignoreCase = true)) Nav.openSource(this, uri.toString())
                else openTorrentUri(uri)
            }
            Intent.ACTION_SEND -> {
                val text = intent.getStringExtra(Intent.EXTRA_TEXT) ?: return
                val magnet = findMagnet(text)
                if (magnet != null) Nav.openSource(this, magnet) else toast("No magnet link in what you shared.")
            }
        }
    }

    private fun openTorrentUri(uri: Uri) {
        val engine = app.engine
        engine.worker.execute {
            val path = try {
                val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    ?: throw IllegalArgumentException("empty")
                if (bytes.size > 20 * 1024 * 1024) throw IllegalArgumentException("too big")
                engine.importTorrentFile(bytes)
            } catch (e: Exception) {
                null
            }
            runOnUiThread {
                if (path == null) toast("That file isn't a valid .torrent file.")
                else Nav.openSource(this, path)
            }
        }
    }

    // ---------------------------------------------------------------- start-up chores

    private fun askForNotifications() {
        if (Build.VERSION.SDK_INT < 33 || app.prefs.askedNotifications) return
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return
        app.prefs.askedNotifications = true
        requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
    }

    private fun resumeBackgroundWork() {
        val engine = app.engine
        val history = app.history
        val prefs = app.prefs
        engine.worker.execute { Storage.trim(engine, history, prefs.cacheLimitGb * 1_000_000_000L) }
        if (Net.allowed(this, prefs) && history.keptUnfinishedSources().isNotEmpty()) {
            engine.resumeKeptDownloads()
            EngineService.start(this)
        }
    }

    companion object {
        private const val REQUEST_TORRENT = 10
        private val MAGNET = Regex("magnet:\\?[^\\s\"'<>]+", RegexOption.IGNORE_CASE)

        fun findMagnet(text: String): String? = MAGNET.find(text)?.value
    }
}
