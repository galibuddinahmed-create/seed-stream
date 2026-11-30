package com.gahmed.seedstream.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import com.gahmed.seedstream.R
import com.gahmed.seedstream.app
import com.gahmed.seedstream.cloud.Account
import com.gahmed.seedstream.cloud.CloudDownloads
import com.gahmed.seedstream.library.EpisodeRow
import com.gahmed.seedstream.library.Guide
import com.gahmed.seedstream.library.Kind
import com.gahmed.seedstream.library.Library
import com.gahmed.seedstream.library.Title
import com.gahmed.seedstream.library.UpNext
import com.gahmed.seedstream.library.Video
import com.gahmed.seedstream.library.Watched
import com.gahmed.seedstream.util.WatchRules
import java.time.LocalDate
import kotlin.concurrent.thread

/** A series (wide picture, seasons, every episode), or a film. */
class TitleActivity : Activity() {

    private lateinit var key: String
    private lateinit var scroll: ScrollView
    private lateinit var page: LinearLayout
    private var season: Int? = null
    private var summaryOpen = false

    private val handler = Handler(Looper.getMainLooper())
    private val libraryChanged: () -> Unit = { render() }
    private val tick = object : Runnable {
        override fun run() {
            app.library.refresh()
            if (app.history.cloudDownloads().isNotEmpty()) {
                thread(isDaemon = true) {
                    CloudDownloads.reconcile(this@TitleActivity)
                    runOnUiThread { render() }
                }
            }
            handler.postDelayed(this, 10_000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        key = intent.getStringExtra(EXTRA_KEY) ?: run {
            finish()
            return
        }
        if (savedInstanceState?.containsKey(STATE_SEASON) == true) season = savedInstanceState.getInt(STATE_SEASON)
        else if (intent.hasExtra(EXTRA_SEASON)) season = intent.getIntExtra(EXTRA_SEASON, 1)
        page = vertical()
        scroll = ScrollView(this).apply {
            isFillViewport = true
            addView(page)
        }
        val root = FrameLayout(this).apply {
            setBackgroundColor(color(R.color.background))
            addView(scroll, FrameLayout.LayoutParams(MATCH, MATCH))
        }
        setContentView(root)
        root.padForSystemBars()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        season?.let { outState.putInt(STATE_SEASON, it) }
    }

    override fun onResume() {
        super.onResume()
        if (isFinishing) return
        app.library.listen(libraryChanged)
        render()
        handler.post(tick)
    }

    override fun onPause() {
        app.library.unlisten(libraryChanged)
        handler.removeCallbacks(tick)
        super.onPause()
    }

    private fun render() {
        if (isFinishing || isDestroyed) return
        val library = app.library
        if (!library.loaded) return
        val title = library.title(key)
        if (title == null) {
            toast("That's no longer in your library.")
            finish()
            return
        }
        val guide = library.guide(title)
        val watched = Watched(app.history.everything())
        val next = Library.upNext(title, watched)

        page.removeAllViews()
        header(title)

        val body = vertical().apply { setPadding(dp(16), 0, dp(16), dp(24)) }
        body.addView(label(library.nameOf(title), 26f, bold = true))
        body.addView(label(facts(title, guide), 13f, dim = true), matchWrap(dp(4)))

        if (next != null) {
            body.addView(
                pillButton(R.drawable.ic_play, HomePages.playText(title, next), WHITE, BLACK) {
                    Playback.play(this, title, next.video, ask = false)
                },
                matchWrap(dp(14)),
            )
            val entry = watched.entryFor(next.video)
            if (next.action == UpNext.Action.RESUME && entry != null) {
                body.addView(watchedLine(entry.progress), LinearLayout.LayoutParams(MATCH, dp(3)).apply { topMargin = dp(8) })
                body.addView(label("${WatchRules.duration(entry.remainingMs)} left", 12f, dim = true), matchWrap(dp(4)))
            }
        }
        storage(body, title)

        guide?.show?.summary?.takeIf { it.isNotBlank() }?.let { text ->
            body.addView(
                label(text, 14f).apply {
                    maxLines = if (summaryOpen) Int.MAX_VALUE else 3
                    ellipsize = TextUtils.TruncateAt.END
                    setOnClickListener {
                        summaryOpen = !summaryOpen
                        maxLines = if (summaryOpen) Int.MAX_VALUE else 3
                    }
                },
                matchWrap(dp(14)),
            )
        }

        list(body, title, guide, watched, next)

        guide?.show?.let { show ->
            body.addView(
                label("Artwork and episode guide: TVmaze (CC BY-SA)", 12f, dim = true).apply {
                    setPadding(0, dp(20), 0, dp(8))
                    if (show.url.startsWith("https://")) tappable { openLink(show.url) }
                }
            )
        }
        page.addView(body, matchWrap())
    }

    private fun header(title: Title) {
        val width = resources.displayMetrics.widthPixels
        val height = minOf((width * 0.62f).toInt(), dp(320))
        val frame = FrameLayout(this)
        frame.addView(artFrame(app.library.backdrop(title), title.key, "", width, 0), FrameLayout.LayoutParams(MATCH, MATCH))
        frame.addView(scrim(), FrameLayout.LayoutParams(MATCH, MATCH))
        frame.addView(
            iconButton(R.drawable.ic_back, "Back") { finish() },
            FrameLayout.LayoutParams(dp(48), dp(48), Gravity.TOP or Gravity.START),
        )
        frame.addView(
            iconButton(R.drawable.ic_more, "More options") { menu(title) },
            FrameLayout.LayoutParams(dp(48), dp(48), Gravity.TOP or Gravity.END),
        )
        page.addView(frame, LinearLayout.LayoutParams(MATCH, height))
    }

    private fun facts(title: Title, guide: Guide?): String {
        val parts = ArrayList<String>()
        guide?.show?.let { show ->
            show.year?.let { parts.add(it.toString()) }
            if (show.genres.isNotEmpty()) parts.add(show.genres.take(2).joinToString(", "))
        }
        when (title.kind) {
            Kind.SERIES -> {
                val today = LocalDate.now()
                val aired = guide?.episodes.orEmpty().count { ep ->
                    ep.season > 0 && dateOf(ep.airdate)?.let { !it.isAfter(today) } == true
                }
                val saved = title.videos.filter { it.season > 0 }
                    .flatMap { v -> (v.episode..v.lastEpisode).map { v.season to it } }.toSet().size
                parts.add(
                    if (aired >= saved && aired > 0) "$saved of $aired episodes saved"
                    else "${HomePages.plural(title.episodeCount, "episode")} saved"
                )
            }
            Kind.FILM -> parts.add(WatchRules.size(title.videos.maxOf { it.file.size }))
            Kind.COLLECTION -> parts.add(HomePages.plural(title.videos.size, "video"))
        }
        return parts.joinToString(" · ")
    }

    /** Whether it's safe in AirLock, or when TorBox will remove it. */
    private fun storage(body: LinearLayout, title: Title) {
        if (Account.isPc(this)) return // everything on the PC is kept
        val ready = title.items.filter { it.ready }
        if (ready.isEmpty()) return
        val row = horizontal()
        val loose = ready.filter { !it.airlocked }
        if (loose.isEmpty()) {
            row.addView(icon(R.drawable.ic_lock, color(R.color.good)), LinearLayout.LayoutParams(dp(18), dp(18)))
            row.addView(
                label("Saved permanently in TorBox", 13f).apply {
                    setTextColor(color(R.color.good))
                    setPadding(dp(8), 0, 0, 0)
                },
                weighted(),
            )
            body.addView(row, matchWrap(dp(12)))
            return
        }
        val expiry = loose.mapNotNull { dateOf(it.expiresAt) }.minOrNull()
        val text = if (expiry != null) "TorBox may remove this from ${expiry.shortText()}"
        else "TorBox removes files 30 days after they were last played"
        row.addView(label(text, 12f, dim = true), weighted())
        row.addView(
            pillButton(R.drawable.ic_lock, "Save permanently", color(R.color.raised), WHITE) {
                confirmSaveForever(title, loose.sumOf { it.size })
            },
            LinearLayout.LayoutParams(WRAP, WRAP).apply { leftMargin = dp(8) },
        )
        body.addView(row, matchWrap(dp(12)))
    }

    private fun confirmSaveForever(title: Title, bytes: Long) {
        AlertDialog.Builder(this)
            .setTitle("Save permanently?")
            .setMessage(
                "Puts it in AirLock, TorBox's permanent storage, using ${WatchRules.size(bytes)} of your space " +
                    "(Essential has 300 GB, Standard 500 GB, Pro 1 TB; the free plan has none). " +
                    "TorBox can still remove files for copyright or server reasons."
            )
            .setPositiveButton("Save") { _, _ ->
                toast("Saving…")
                app.library.saveForever(title) { message -> toast(message) }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun list(body: LinearLayout, title: Title, guide: Guide?, watched: Watched, next: UpNext?) {
        if (title.kind == Kind.FILM && title.videos.size == 1) {
            body.addView(section("Film"))
            body.addView(episodeRow(title, null, EpisodeRow(1, 1, null, title.videos), watched), matchWrap())
            return
        }
        if (title.kind != Kind.SERIES) {
            body.addView(section("Videos"))
            for (video in title.videos) {
                body.addView(episodeRow(title, null, EpisodeRow(video.season, video.episode, null, listOf(video)), watched), matchWrap())
            }
            return
        }

        val seasons = Library.seasonsToShow(title, guide)
        val shown = season?.takeIf { it in seasons } ?: next?.video?.season ?: title.seasons.first()
        season = shown

        val chips = horizontal()
        seasons.forEachIndexed { n, number ->
            val chip = chip(Library.seasonName(number), number == shown) {
                season = number
                render()
            }
            chips.addView(chip, LinearLayout.LayoutParams(WRAP, dp(38)).apply { if (n > 0) leftMargin = dp(8) })
        }
        val chipRow = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(chips)
        }
        body.addView(chipRow, matchWrap(dp(20)))
        chipRow.post {
            chips.getChildAt(seasons.indexOf(shown))?.let { chipRow.scrollTo((it.left - dp(24)).coerceAtLeast(0), 0) }
        }

        val rows = Library.episodes(title, shown, guide)
        body.addView(
            label("${rows.count { it.saved }} of ${rows.size} in your library", 12f, dim = true),
            matchWrap(dp(10)),
        )
        for (row in rows) body.addView(episodeRow(title, guide, row, watched), matchWrap())
    }

    private fun episodeRow(title: Title, guide: Guide?, row: EpisodeRow, watched: Watched): View {
        val video = Library.best(row.copies, watched)
        val entry = video?.let { watched.entryFor(it) }
        val name = row.guide?.name?.takeIf { it.isNotBlank() }
            ?: video?.name?.takeIf { it.isNotBlank() }
            ?: "Episode ${row.number}"
        val numbered = if (title.kind == Kind.SERIES && row.season != Video.EXTRAS) "${row.number}. $name" else name

        val box = vertical().apply { setPadding(0, dp(12), 0, dp(4)) }
        val line = horizontal()
        val thumbWidth = dp(124)
        val picture = row.guide?.image ?: if (video != null) app.library.backdrop(title) else null
        val thumb = artFrame(picture, "${title.key}${row.number}", "", thumbWidth)
        if (video != null && video.item.playable) {
            thumb.addView(
                icon(R.drawable.ic_play, WHITE).apply {
                    background = rounded(0x99000000.toInt(), 18)
                    setPadding(dp(7), dp(7), dp(7), dp(7))
                },
                FrameLayout.LayoutParams(dp(36), dp(36), Gravity.CENTER),
            )
        }
        if (entry != null && (entry.finished || entry.positionMs >= WatchRules.RESUME_AFTER_MS)) {
            val done = if (entry.finished) 1f else entry.progress
            thumb.addView(watchedLine(done), FrameLayout.LayoutParams(MATCH, dp(3), Gravity.BOTTOM))
        }
        line.addView(thumb, LinearLayout.LayoutParams(thumbWidth, dp(70)))

        val words = vertical().apply { setPadding(dp(10), 0, 0, 0) }
        words.addView(label(numbered, 14f, bold = true).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        })
        words.addView(label(episodeState(row, video), 12f, dim = true))
        line.addView(words, weighted())

        if (video != null && video.item.playable) {
            val kept = entry?.kept == true
            val done = entry != null && kept && entry.complete
            line.addView(
                iconButton(
                    if (done) R.drawable.ic_done else R.drawable.ic_download,
                    if (kept) "Kept: $name" else "Keep: $name",
                    color(if (kept) R.color.accent else R.color.text_dim),
                ) {
                    if (!kept) Playback.setKept(this, title, video, true) { render() }
                    else episodeOptions(title, row, video, watched)
                }
            )
        }
        box.addView(line, matchWrap())
        row.guide?.summary?.takeIf { it.isNotBlank() }?.let { text ->
            box.addView(
                label(text, 12f, dim = true).apply {
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                },
                matchWrap(dp(6)),
            )
        }

        if (video == null) {
            box.alpha = 0.5f
            box.tappable { toast("This episode isn't in your library yet. Tap + on the home screen to add a link for it.") }
        } else {
            box.tappable {
                if (video.item.playable || (entry != null && Nav.isOnPhone(this, entry))) {
                    Playback.play(this, title, video, ask = true)
                } else {
                    episodeOptions(title, row, video, watched)
                }
            }
            box.setOnLongClickListener {
                episodeOptions(title, row, video, watched)
                true
            }
        }
        return box
    }

    private fun episodeState(row: EpisodeRow, video: Video?): String {
        val parts = ArrayList<String>()
        row.guide?.runtime?.takeIf { it > 0 }?.let { parts.add("$it min") }
        if (video == null) {
            val airs = dateOf(row.guide?.airdate)
            parts.add(if (airs != null && airs.isAfter(LocalDate.now())) "Airs ${airs.shortText()}" else "Not in your library")
            return parts.joinToString(" · ")
        }
        val entry = app.history.findByFile(video.hash, video.path, video.file.size)
        when {
            entry == null -> {}
            entry.finished -> parts.add("✓ Watched")
            entry.positionMs >= WatchRules.RESUME_AFTER_MS -> parts.add("${WatchRules.duration(entry.remainingMs)} left")
        }
        when {
            entry != null && entry.complete && Nav.isOnPhone(this, entry) -> parts.add("On phone")
            entry != null && entry.kept -> {
                val progress = CloudDownloads.progress(this, entry.key, entry.fileIndex)
                val percent = progress?.takeIf { it.second > 0 }?.let { " ${it.first * 100 / it.second}%" } ?: ""
                parts.add("Downloading$percent")
            }
            video.item.fetching && video.item.playable ->
                parts.add("Downloading to ${Account.name(this)}: ${(video.item.progress * 100).toInt()}% · plays now")
            video.item.fetching -> parts.add("${Account.Name(this)} is fetching it: ${(video.item.progress * 100).toInt()}%")
            !video.item.ready -> parts.add("Expired in ${Account.name(this)}: tap to save again")
        }
        if (parts.isEmpty()) parts.add(WatchRules.size(video.file.size))
        return parts.joinToString(" · ")
    }

    private fun episodeOptions(title: Title, row: EpisodeRow, video: Video, watched: Watched) {
        val names = ArrayList<String>()
        val actions = ArrayList<() -> Unit>()
        fun option(text: String, action: () -> Unit) {
            names.add(text)
            actions.add(action)
        }
        val entry = watched.entryFor(video)
        if (video.item.playable) {
            option("Play") { Playback.play(this, title, video, ask = true) }
            option(if (entry?.kept == true) "Stop keeping for offline" else "Keep for offline") {
                Playback.setKept(this, title, video, entry?.kept != true) { render() }
            }
        } else if (video.item.gone) {
            option("Save to ${Account.name(this)} again") { Nav.openSource(this, Playback.magnetFor(video)) }
        }
        if (entry != null && (entry.kept || entry.complete)) {
            option("Delete from this phone") { HistoryActions.deleteFromPhone(this, entry) { render() } }
        }
        val finished = entry?.finished == true
        option(if (finished) "Mark as not watched" else "Mark as watched") {
            Playback.setWatched(this, title, video, !finished)
            render()
        }
        if (row.copies.size > 1) {
            for (copy in row.copies.filter { it.id != video.id && it.item.playable }) {
                option("Play other copy (${WatchRules.size(copy.file.size)})") { Playback.play(this, title, copy, ask = true) }
            }
        }
        AlertDialog.Builder(this)
            .setTitle(Library.fullName(title, video, app.library.guide(title)))
            .setItems(names.toTypedArray()) { _, which -> actions[which]() }
            .show()
    }

    // ---------------------------------------------------------------- artwork

    private fun menu(title: Title) {
        val names = ArrayList<String>()
        val actions = ArrayList<() -> Unit>()
        if (title.kind == Kind.SERIES && app.prefs.artwork) {
            names.add("Fix artwork and episode list")
            actions.add { fixMatch(title) }
        }
        names.add("Choose a picture from the phone")
        actions.add { pickPicture() }
        names.add("Use the automatic picture")
        actions.add { app.library.setPicture(title, null) }
        if (Account.isPc(this)) {
            names.add("Delete from your PC")
            actions.add { confirmDeleteFromPc(title) }
        }
        AlertDialog.Builder(this)
            .setItems(names.toTypedArray()) { _, which -> actions[which]() }
            .show()
    }

    private fun confirmDeleteFromPc(title: Title) {
        val bytes = title.items.sumOf { it.size }
        AlertDialog.Builder(this)
            .setTitle("Delete from your PC?")
            .setMessage(
                "Deletes “${app.library.nameOf(title)}” (${WatchRules.size(bytes)}) from your PC's disk. This can't be undone, " +
                    "but your watch history stays, and you can add it again with its link."
            )
            .setPositiveButton("Delete") { _, _ ->
                toast("Deleting…")
                app.library.deleteFromPc(title) { message ->
                    toast(message)
                    if (app.library.title(key) == null) finish()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun fixMatch(title: Title) {
        val input = EditText(this).apply {
            setText(title.name)
            inputType = InputType.TYPE_CLASS_TEXT
            setTextColor(color(R.color.text))
            setSingleLine()
        }
        val box = vertical(20)
        box.addView(label("The series' name, as TVmaze would list it:", 14f, dim = true))
        box.addView(input, matchWrap(dp(8)))
        AlertDialog.Builder(this)
            .setTitle("Which series is this?")
            .setView(box)
            .setPositiveButton("Look up") { _, _ -> lookUp(title, input.text.toString().trim()) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun lookUp(title: Title, query: String) {
        if (query.isEmpty()) return
        thread(isDaemon = true) {
            val found = try {
                app.library.searchShows(query).take(8)
            } catch (e: Exception) {
                null
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (found == null) {
                    toast("Couldn't reach TVmaze. Try again in a moment.")
                    return@runOnUiThread
                }
                val names = found.map { show ->
                    listOfNotNull(show.name, show.year?.toString(), show.network.takeIf { it.isNotBlank() }).joinToString(" · ")
                } + "None of these (no artwork)"
                AlertDialog.Builder(this)
                    .setTitle("Pick the right one")
                    .setItems(names.toTypedArray()) { _, which ->
                        season = null
                        app.library.chooseShow(title, found.getOrNull(which))
                    }
                    .show()
            }
        }
    }

    private fun pickPicture() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("image/*")
        try {
            startActivityForResult(intent, REQUEST_PICTURE)
        } catch (e: Exception) {
            toast("No file picker found on this phone.")
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_PICTURE || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        val title = app.library.title(key) ?: return
        thread(isDaemon = true) {
            val picture = try {
                Artwork.fromPhone(this, uri)
            } catch (e: Exception) {
                null
            }
            runOnUiThread {
                if (picture == null) toast("Couldn't read that picture.") else app.library.setPicture(title, picture)
            }
        }
    }

    private fun openLink(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (e: Exception) {
            toast("No browser found on this phone.")
        }
    }

    companion object {
        private const val WHITE = -0x1
        private const val BLACK = -0x1000000
        private const val REQUEST_PICTURE = 30
        private const val STATE_SEASON = "season"
        private const val EXTRA_KEY = "title_key"
        private const val EXTRA_SEASON = "title_season"

        /** @param season the season to open on; otherwise the one being watched. */
        fun intent(context: Context, key: String, season: Int? = null): Intent =
            Intent(context, TitleActivity::class.java).putExtra(EXTRA_KEY, key)
                .also { intent -> season?.let { intent.putExtra(EXTRA_SEASON, it) } }
    }
}
