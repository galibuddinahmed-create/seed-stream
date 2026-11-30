package com.gahmed.seedstream.ui

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import com.gahmed.seedstream.R
import com.gahmed.seedstream.app
import com.gahmed.seedstream.cloud.Account
import com.gahmed.seedstream.cloud.CloudDownloads
import com.gahmed.seedstream.data.Storage
import com.gahmed.seedstream.engine.EngineService
import com.gahmed.seedstream.util.Net
import kotlin.concurrent.thread

/** The home screen: Home, Series, Films and My stuff, and + for adding to the library. */
class MainActivity : Activity() {

    private enum class Tab(val text: String, val icon: Int) {
        HOME("Home", R.drawable.ic_home),
        SERIES("Series", R.drawable.ic_series),
        FILMS("Films", R.drawable.ic_film),
        MINE("My stuff", R.drawable.ic_mine),
    }

    private var tab = Tab.HOME
    private val tabViews = HashMap<Tab, Pair<ImageView, TextView>>()
    private lateinit var scroll: ScrollView
    private lateinit var page: LinearLayout
    private lateinit var pages: HomePages

    private val handler = Handler(Looper.getMainLooper())
    private val libraryChanged: () -> Unit = { render() }
    private var backCallback: Any? = null

    private val tick = object : Runnable {
        override fun run() {
            app.library.refresh()
            if (app.history.cloudDownloads().isNotEmpty()) reconcileDownloads()
            handler.postDelayed(this, 10_000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        savedInstanceState?.getString(STATE_TAB)?.let { name -> tab = Tab.values().firstOrNull { it.name == name } ?: Tab.HOME }
        pages = HomePages(this)
        buildScreen()
        askForNotifications()
        val fromRecents = intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0
        if (savedInstanceState == null && !fromRecents) handleIntent(intent)
        resumeBackgroundWork()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_TAB, tab.name)
    }

    override fun onResume() {
        super.onResume()
        app.library.listen(libraryChanged)
        render()
        handler.post(tick)
    }

    override fun onPause() {
        app.library.unlisten(libraryChanged)
        handler.removeCallbacks(tick)
        super.onPause()
    }

    // ---------------------------------------------------------------- layout

    private fun buildScreen() {
        val root = vertical().apply { setBackgroundColor(color(R.color.background)) }
        val body = FrameLayout(this)
        page = vertical()
        scroll = ScrollView(this).apply {
            isFillViewport = true
            addView(page)
        }
        body.addView(scroll, FrameLayout.LayoutParams(MATCH, MATCH))

        val add = icon(R.drawable.ic_add, 0xFFFFFFFF.toInt()).apply {
            setPadding(dp(15), dp(15), dp(15), dp(15))
            background = rounded(color(R.color.accent), 28)
            elevation = dp(6).toFloat()
            contentDescription = "Add to library"
            tappable(borderless = true) { showAdd() }
        }
        body.addView(add, FrameLayout.LayoutParams(dp(56), dp(56), Gravity.BOTTOM or Gravity.END).apply {
            bottomMargin = dp(16)
            marginEnd = dp(16)
        })
        root.addView(body, LinearLayout.LayoutParams(MATCH, 0, 1f))

        val bar = horizontal().apply { setBackgroundColor(color(R.color.card)) }
        for (item in Tab.values()) {
            val image = icon(item.icon)
            val text = oneLine(item.text, 11f).apply { gravity = Gravity.CENTER }
            val button = vertical().apply {
                gravity = Gravity.CENTER
                minimumHeight = dp(58)
                addView(image, LinearLayout.LayoutParams(dp(24), dp(24)))
                addView(text, matchWrap(dp(2)))
                contentDescription = "${item.text} tab"
                tappable { select(item) }
            }
            tabViews[item] = image to text
            bar.addView(button, weighted())
        }
        root.addView(bar, matchWrap())
        setContentView(root)
        root.padForSystemBars()
        showSelectedTab()
        handleBack()
    }

    private fun select(next: Tab) {
        tab = next
        showSelectedTab()
        handleBack()
        render()
        scroll.scrollTo(0, 0)
    }

    private fun showSelectedTab() {
        for ((item, views) in tabViews) {
            val colour = color(if (item == tab) R.color.accent else R.color.text_dim)
            views.first.imageTintList = ColorStateList.valueOf(colour)
            views.second.setTextColor(colour)
        }
    }

    /** Back goes to Home from the other tabs. (From Android 16, onBackPressed isn't called.) */
    private fun handleBack() {
        if (Build.VERSION.SDK_INT < 33) return
        val needed = tab != Tab.HOME
        val current = backCallback as OnBackInvokedCallback?
        if (needed && current == null) {
            val callback = OnBackInvokedCallback { select(Tab.HOME) }
            onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, callback)
            backCallback = callback
        } else if (!needed && current != null) {
            onBackInvokedDispatcher.unregisterOnBackInvokedCallback(current)
            backCallback = null
        }
    }

    @Deprecated("Used before Android 13")
    override fun onBackPressed() {
        if (tab != Tab.HOME) {
            select(Tab.HOME)
        } else {
            @Suppress("DEPRECATION")
            super.onBackPressed()
        }
    }

    fun render() {
        if (isFinishing || isDestroyed) return
        page.removeAllViews()
        when (tab) {
            Tab.HOME -> pages.home(page)
            Tab.SERIES -> pages.grid(page, "Series", series = true)
            Tab.FILMS -> pages.grid(page, "Films & videos", series = false)
            Tab.MINE -> pages.mine(page)
        }
    }

    // ---------------------------------------------------------------- adding

    fun showAdd() {
        val toTorBox = app.prefs.cloudReady
        val input = EditText(this).apply {
            hint = "Paste a magnet link"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine()
            setTextColor(color(R.color.text))
            setHintTextColor(color(R.color.text_dim))
        }
        val box = vertical(20)
        box.addView(
            label(
                when {
                    toTorBox && Account.isPc(this) -> "It's saved on your PC and sorted into your library. You can start watching while it downloads."
                    toTorBox -> "It's saved to your TorBox account and sorted into your library."
                    else -> "No library is set up, so this streams from peers. Set one up in Settings."
                },
                14f, dim = true,
            )
        )
        box.addView(input, matchWrap(dp(10)))
        val buttons = horizontal()
        val dialog = AlertDialog.Builder(this)
            .setTitle(if (toTorBox) "Add to your library" else "Play a link")
            .setView(box)
            .setPositiveButton(if (toTorBox) "Save" else "Play", null)
            .setNegativeButton("Cancel", null)
            .create()
        buttons.addView(flatButton("Paste") { pasteInto(input) })
        buttons.addView(flatButton("Open .torrent file") {
            dialog.dismiss()
            pickTorrentFile()
        })
        box.addView(buttons, matchWrap(dp(4)))
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val magnet = findMagnet(input.text.toString().trim())
            if (magnet == null) {
                toast("That isn't a magnet link. It should start with magnet:?")
            } else {
                dialog.dismiss()
                Nav.openSource(this, magnet)
            }
        }
    }

    private fun pasteInto(input: EditText) {
        val clip = getSystemService(ClipboardManager::class.java)?.primaryClip
        val text = if (clip != null && clip.itemCount > 0) clip.getItemAt(0).coerceToText(this).toString() else ""
        val magnet = findMagnet(text)
        if (magnet == null) {
            toast("No magnet link in the clipboard.")
            return
        }
        input.setText(magnet)
        input.setSelection(0)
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
        if (requestCode == REQUEST_TORRENT && resultCode == RESULT_OK) data?.data?.let { openTorrentUri(it, outside = false) }
    }

    private fun handleIntent(intent: Intent?) {
        intent ?: return
        when (intent.action) {
            Intent.ACTION_VIEW -> {
                val uri = intent.data ?: return
                if (uri.scheme.equals("magnet", ignoreCase = true)) openFromOutside(uri.toString())
                else openTorrentUri(uri, outside = true)
            }
            Intent.ACTION_SEND -> {
                val text = intent.getStringExtra(Intent.EXTRA_TEXT) ?: return
                val magnet = findMagnet(text)
                if (magnet != null) openFromOutside(magnet) else toast("No magnet link in what you shared.")
            }
        }
    }

    /**
     * Any web page or app can send a link here, and saving uses up the plan's downloads and
     * permanent space: so links from outside are confirmed first.
     */
    private fun openFromOutside(source: String) {
        if (!app.prefs.cloudReady) {
            Nav.openSource(this, source)
            return
        }
        val name = app.engine.magnetName(source) ?: "this torrent"
        AlertDialog.Builder(this)
            .setTitle("Save to your library?")
            .setMessage(if (Account.isPc(this)) "“$name” will be downloaded to your PC." else "“$name” will be added to your TorBox account.")
            .setPositiveButton("Save") { _, _ -> Nav.openSource(this, source) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun openTorrentUri(uri: Uri, outside: Boolean) {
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
                if (isFinishing || isDestroyed) return@runOnUiThread
                when {
                    path == null -> toast("That file isn't a valid .torrent file.")
                    outside -> openFromOutside(path)
                    else -> Nav.openSource(this, path)
                }
            }
        }
    }

    // ---------------------------------------------------------------- chores

    private fun reconcileDownloads() {
        thread(isDaemon = true) {
            CloudDownloads.reconcile(this)
            runOnUiThread { if (tab == Tab.MINE) render() }
        }
    }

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
        private const val STATE_TAB = "tab"
        private val MAGNET = Regex("magnet:\\?[^\\s\"'<>]+", RegexOption.IGNORE_CASE)

        fun findMagnet(text: String): String? = MAGNET.find(text)?.value
    }
}
