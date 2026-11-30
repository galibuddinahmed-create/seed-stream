package com.gahmed.seedstream.ui

import android.content.Intent
import android.text.format.DateUtils
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import com.gahmed.seedstream.R
import com.gahmed.seedstream.app
import com.gahmed.seedstream.cloud.Account
import com.gahmed.seedstream.cloud.CloudDownloads
import com.gahmed.seedstream.data.WatchEntry
import com.gahmed.seedstream.library.Kind
import com.gahmed.seedstream.library.Library
import com.gahmed.seedstream.library.Title
import com.gahmed.seedstream.library.UpNext
import com.gahmed.seedstream.library.Watched
import com.gahmed.seedstream.util.Net
import com.gahmed.seedstream.util.WatchRules

/** Draws the four tabs of the home screen into a page. */
class HomePages(private val screen: MainActivity) {

    private val library = screen.app.library
    private val prefs = screen.app.prefs
    private val history = screen.app.history

    private val side = screen.dp(16)
    private val gap = screen.dp(8)

    /** How far each row was scrolled sideways, so a refresh doesn't jump back. */
    private val rowScroll = HashMap<String, Int>()

    private class Continue(
        val at: Long,
        val title: Title?,
        val next: UpNext?,
        val entry: WatchEntry?,
    )

    // ---------------------------------------------------------------- Home

    fun home(page: LinearLayout) {
        val titles = library.titles
        val rows = history.everything()
        val watched = Watched(rows)
        val continuing = continueList(titles, rows, watched)

        val featured = continuing.firstOrNull { it.title != null }?.title
            ?: titles.firstOrNull { it.kind == Kind.SERIES }
            ?: titles.firstOrNull()
        if (featured != null) {
            page.addView(hero(featured, watched))
        } else {
            page.addView(topBar(screen.getString(R.string.app_name), brand = true))
        }

        banners(page)
        fetching(page)

        if (featured == null) welcome(page)

        if (continuing.isNotEmpty()) row(page, "Continue watching", continuing.take(20).map(::continueCard))

        val series = titles.filter { it.kind == Kind.SERIES }
        if (series.isNotEmpty()) row(page, "Series", series.take(30).map { poster(it, watched, screen.dp(116)) })
        val films = titles.filter { it.kind != Kind.SERIES }
        if (films.isNotEmpty()) row(page, "Films & videos", films.take(30).map { poster(it, watched, screen.dp(116)) })
        // Only worth a row of its own once there's more than a screenful.
        if (titles.size > 6) row(page, "Recently added", titles.take(15).map { poster(it, watched, screen.dp(116)) })
        page.addView(View(screen), LinearLayout.LayoutParams(MATCH, screen.dp(88)))
    }

    private fun continueList(titles: List<Title>, rows: List<WatchEntry>, watched: Watched): List<Continue> {
        val list = ArrayList<Continue>()
        for (title in titles) {
            val latest = title.videos.mapNotNull { watched.started(it) }.maxByOrNull { it.lastWatched } ?: continue
            val next = Library.upNext(title, watched) ?: continue
            if (next.action == UpNext.Action.RESUME || next.action == UpNext.Action.NEXT) {
                list.add(Continue(latest.lastWatched, title, next, watched.entryFor(next.video)))
            }
        }
        // Videos watched from peers, or no longer in TorBox.
        for (entry in rows) {
            if (!WatchRules.shouldOfferResume(entry.positionMs, entry.durationMs) || entry.finished) continue
            if (library.video(entry.key, entry.filePath, entry.fileSize) != null) continue
            list.add(Continue(entry.lastWatched, null, null, entry))
        }
        return list.sortedByDescending { it.at }
    }

    private fun hero(title: Title, watched: Watched): View = with(screen) {
        val width = resources.displayMetrics.widthPixels
        val height = minOf((width * 1.02f).toInt(), dp(440))
        val frame = FrameLayout(this).apply { layoutParams = LinearLayout.LayoutParams(MATCH, height) }
        val name = library.nameOf(title)
        frame.addView(artFrame(library.backdrop(title), title.key, "", width, 0), FrameLayout.LayoutParams(MATCH, MATCH))
        frame.addView(scrim(), FrameLayout.LayoutParams(MATCH, MATCH))
        frame.addView(topBar(getString(R.string.app_name), brand = true), FrameLayout.LayoutParams(MATCH, WRAP, Gravity.TOP))

        val info = vertical().apply {
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(side, 0, side, dp(6))
        }
        info.addView(label(name, 30f, bold = true).apply {
            gravity = Gravity.CENTER
            maxLines = 2
            setShadowLayer(8f, 0f, 2f, 0xFF000000.toInt())
        })
        info.addView(oneLine(shortFacts(title), 13f).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, dp(12))
        })
        val buttons = horizontal()
        val next = Library.upNext(title, watched)
        if (next != null) {
            buttons.addView(
                pillButton(R.drawable.ic_play, playText(title, next), WHITE, BLACK) {
                    Playback.play(screen, title, next.video, ask = false)
                },
                weighted(1.25f),
            )
        }
        val details = if (title.kind == Kind.SERIES) "Episodes" else "Details"
        buttons.addView(
            pillButton(R.drawable.ic_info, details, color(R.color.raised), WHITE) { openTitle(title) },
            weighted().apply { leftMargin = if (next != null) gap else 0 },
        )
        info.addView(buttons, matchWrap())
        frame.addView(info, FrameLayout.LayoutParams(MATCH, WRAP, Gravity.BOTTOM))
        frame
    }

    private fun shortFacts(title: Title): String {
        val parts = ArrayList<String>()
        val show = library.guide(title)?.show
        show?.year?.let { parts.add(it.toString()) }
        show?.genres?.firstOrNull()?.let { parts.add(it) }
        when (title.kind) {
            Kind.SERIES -> parts.add(plural(title.episodeCount, "episode"))
            Kind.FILM -> parts.add(WatchRules.size(title.videos.maxOf { it.file.size }))
            Kind.COLLECTION -> parts.add(plural(title.videos.size, "video"))
        }
        return parts.joinToString(" · ")
    }

    private fun continueCard(item: Continue): View = with(screen) {
        val width = dp(228)
        val height = width * 9 / 16
        val title = item.title
        val next = item.next
        val entry = item.entry
        val name = if (title != null) library.nameOf(title) else entry?.title.orEmpty()
        val card = vertical().apply { layoutParams = LinearLayout.LayoutParams(width, WRAP) }

        val picture = if (title != null && next != null) {
            val guide = library.guide(title)
            guide?.episodes?.firstOrNull { it.season == next.video.season && it.number == next.video.episode }?.image
                ?: library.backdrop(title)
        } else null
        val art = artFrame(picture, title?.key ?: name, name, width)
        art.addView(
            icon(R.drawable.ic_play, WHITE).apply {
                background = rounded(0x99000000.toInt(), 22)
                setPadding(dp(9), dp(9), dp(9), dp(9))
            },
            FrameLayout.LayoutParams(dp(44), dp(44), Gravity.CENTER),
        )
        val resuming = next == null || next.action == UpNext.Action.RESUME
        if (resuming && entry != null) {
            art.addView(watchedLine(entry.progress), FrameLayout.LayoutParams(MATCH, dp(4), Gravity.BOTTOM))
        }
        card.addView(art, LinearLayout.LayoutParams(MATCH, height))
        card.addView(oneLine(name, 14f, bold = true).apply { setPadding(0, dp(6), 0, 0) })
        val detail = ArrayList<String>()
        if (title != null && next != null) {
            Library.code(title, next.video).takeIf { it.isNotEmpty() }?.let { detail.add(it) }
        }
        if (resuming && entry != null) detail.add("${WatchRules.duration(entry.remainingMs)} left") else detail.add("Next up")
        card.addView(oneLine(detail.joinToString(" · "), 12f, dim = true))
        card.contentDescription = "Continue $name"
        card.tappable {
            if (title != null && next != null) Playback.play(screen, title, next.video, ask = false)
            else if (entry != null) HistoryActions.play(screen, entry, ask = false)
        }
        card.setOnLongClickListener {
            if (title != null) openTitle(title) else if (entry != null) HistoryActions.options(screen, entry) { render() }
            true
        }
        card
    }

    private fun fetching(page: LinearLayout) {
        val items = library.fetching
        if (items.isEmpty()) return
        with(screen) {
            page.addView(sectionTitle(if (Account.isPc(screen)) "Downloading on your PC" else "TorBox is fetching"))
            for (item in items.take(6)) {
                val card = card()
                card.addView(oneLine(item.name.ifBlank { "New torrent" }, 14f, bold = true))
                card.addView(watchedLine(item.progress.toFloat()), LinearLayout.LayoutParams(MATCH, dp(4)).apply {
                    topMargin = gap
                    bottomMargin = gap
                })
                val state = when {
                    item.stalled -> "Nobody is sharing it right now"
                    item.speed > 0 -> "${(item.progress * 100).toInt()}% · ${WatchRules.speed(item.speed)}"
                    else -> "${(item.progress * 100).toInt()}%"
                }
                card.addView(oneLine(if (item.playable) "$state · you can watch it already" else "$state · appears here when ready", 12f, dim = true))
                page.addView(card, sideMargins(gap))
            }
        }
    }

    private fun welcome(page: LinearLayout) = with(screen) {
        val box = vertical(28).apply { gravity = Gravity.CENTER_HORIZONTAL }
        when {
            prefs.cloudKey.isBlank() -> {
                box.addView(label("Your own streaming library", 22f, bold = true).apply { gravity = Gravity.CENTER })
                box.addView(
                    label(
                        "Keep your library on your own PC with Seed Stream Server, or in a TorBox account. " +
                            "Everything in it appears here: series with artwork, seasons and episodes, plus your films.",
                        15f, dim = true,
                    ).apply { gravity = Gravity.CENTER },
                    matchWrap(dp(10)),
                )
                box.addView(primaryButton("Connect TorBox") { openSettings(SettingsActivity.SHOW_TORBOX) }, matchWrap(dp(18)))
                box.addView(flatButton("Connect my PC") { openSettings(SettingsActivity.SHOW_PC) }, matchWrap(dp(4)))
            }
            !library.loaded || library.syncing -> {
                box.addView(label("Opening your library…", 16f, dim = true).apply { gravity = Gravity.CENTER })
            }
            else -> {
                box.addView(label("Your library is empty", 22f, bold = true).apply { gravity = Gravity.CENTER })
                box.addView(
                    label(
                        "Tap + and paste a magnet link, or open a .torrent file. It's saved to ${Account.name(screen)} and shows " +
                            "up here, sorted into series and episodes.",
                        15f, dim = true,
                    ).apply { gravity = Gravity.CENTER },
                    matchWrap(dp(10)),
                )
                box.addView(primaryButton("Add a link") { showAdd() }, matchWrap(dp(18)))
            }
        }
        page.addView(box, matchWrap(dp(40)))
    }

    private fun banners(page: LinearLayout) {
        if (prefs.cloudKey.isBlank()) return
        with(screen) {
            val problem = library.problem
            if (problem != null) {
                page.addView(banner("$problem\nShowing the copy saved on your phone. Tap to try again.") {
                    library.refresh(force = true)
                }, sideMargins(gap))
            } else if (!Net.allowed(this, prefs)) {
                page.addView(banner("Not on Wi-Fi, so your library isn't updating. Videos kept on the phone still play.") {
                    openSettings()
                }, sideMargins(gap))
            }
            val notice = prefs.libraryNotice
            if (notice.isNotBlank()) {
                page.addView(banner("$notice\nTap to dismiss.") {
                    prefs.libraryNotice = ""
                    render()
                }, sideMargins(gap))
            }
        }
    }

    private fun banner(text: String, onTap: () -> Unit): View = screen.card().apply {
        addView(screen.label(text, 13f))
        tappable(onClick = onTap)
    }

    // ---------------------------------------------------------------- Series, Films

    fun grid(page: LinearLayout, heading: String, series: Boolean) {
        page.addView(topBar(heading))
        banners(page)
        val titles = library.titles
            .filter { (it.kind == Kind.SERIES) == series }
            .sortedBy { library.nameOf(it).lowercase().removePrefix("the ") }
        if (titles.isEmpty()) {
            val what = if (series) "series" else "films"
            page.addView(
                screen.label("No $what yet. Anything you add with + is saved to ${Account.name(screen)} and sorted for you.", 15f, dim = true)
                    .apply { setPadding(side, screen.dp(32), side, 0) }
            )
            return
        }
        val watched = Watched(history.everything())
        val width = screen.resources.displayMetrics.widthPixels - 2 * side
        val columns = (width / screen.dp(150)).coerceAtLeast(3)
        val posterWidth = (width - gap * (columns - 1)) / columns
        for (line in titles.chunked(columns)) {
            val row = screen.horizontal().apply {
                gravity = Gravity.TOP
                setPadding(side, 0, side, screen.dp(14))
            }
            line.forEachIndexed { n, title ->
                row.addView(
                    poster(title, watched, posterWidth),
                    LinearLayout.LayoutParams(posterWidth, WRAP).apply { if (n > 0) leftMargin = gap },
                )
            }
            page.addView(row)
        }
        page.addView(View(screen), LinearLayout.LayoutParams(MATCH, screen.dp(88)))
    }

    private fun poster(title: Title, watched: Watched, width: Int): View = with(screen) {
        val name = library.nameOf(title)
        val column = vertical().apply { layoutParams = LinearLayout.LayoutParams(width, WRAP) }
        val art = artFrame(library.poster(title), title.key, name, width)
        val unwatched = title.videos.filter { !it.isExtra && !watched.isFinished(it) }
            .distinctBy { it.season to it.episode }.size
        if (title.kind == Kind.SERIES && unwatched > 0) {
            art.addView(
                label("$unwatched", 11f, bold = true).apply {
                    gravity = Gravity.CENTER
                    minWidth = dp(22)
                    setPadding(dp(5), dp(2), dp(5), dp(2))
                    background = rounded(color(R.color.accent), 4)
                    setTextColor(WHITE)
                },
                FrameLayout.LayoutParams(WRAP, WRAP, Gravity.TOP or Gravity.END).apply {
                    topMargin = dp(5)
                    marginEnd = dp(5)
                },
            )
        }
        column.addView(art, LinearLayout.LayoutParams(MATCH, width * 3 / 2))
        column.addView(oneLine(name, 12f, dim = true).apply { setPadding(0, dp(5), 0, 0) })
        column.contentDescription = name
        column.tappable { openTitle(title) }
        column
    }

    // ---------------------------------------------------------------- My stuff

    fun mine(page: LinearLayout) {
        page.addView(topBar("My stuff"))
        with(screen) {
            val stats = history.stats()
            val tiles = horizontal().apply { setPadding(side, gap, side, 0) }
            listOf("Today" to stats.todayMs, "Last 7 days" to stats.weekMs, "All time" to stats.allMs)
                .forEachIndexed { n, (name, ms) ->
                    val tile = card().apply {
                        gravity = Gravity.CENTER
                        addView(oneLine(WatchRules.duration(ms), 18f, bold = true))
                        addView(oneLine(name, 12f, dim = true))
                    }
                    tiles.addView(tile, weighted().apply { if (n > 0) leftMargin = gap })
                }
            page.addView(tiles)
            page.addView(label("Time watched", 12f, dim = true).apply { setPadding(side, dp(6), side, 0) })

            val rows = history.all()
            val onPhone = rows.filter { it.kept || (it.complete && Nav.isOnPhone(this, it)) }
            if (onPhone.isNotEmpty()) {
                page.addView(sectionTitle("On this phone"))
                for (entry in onPhone) page.addView(historyRow(entry), sideMargins(gap))
            }
            val seen = rows.filter { it.watchedMs > 0 || it.finished || it.positionMs > 0 }
            page.addView(sectionTitle("History"))
            if (seen.isEmpty()) {
                page.addView(label("What you watch shows up here.", 14f, dim = true).apply { setPadding(side, 0, side, 0) })
            }
            for (entry in seen) page.addView(historyRow(entry), sideMargins(gap))
            page.addView(View(this), LinearLayout.LayoutParams(MATCH, dp(88)))
        }
    }

    private fun historyRow(e: WatchEntry): View = with(screen) {
        val card = card()
        card.addView(label(e.title, 15f, bold = true))
        val parts = ArrayList<String>()
        if (e.watchedMs > 0) parts.add("Watched ${WatchRules.duration(e.watchedMs)}")
        when {
            e.finished -> parts.add("✓ Finished")
            e.durationMs > 0 -> parts.add("${(e.progress * 100).toInt()}%")
        }
        if (e.kept) parts.add(keepStatus(e)) else if (e.complete && Nav.isOnPhone(this, e)) parts.add("On phone")
        parts.add(
            DateUtils.getRelativeTimeSpanString(e.lastWatched, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS).toString()
        )
        card.addView(label(parts.joinToString(" · "), 13f, dim = true))
        card.tappable { HistoryActions.play(screen, e) }
        card.setOnLongClickListener {
            HistoryActions.options(screen, e) { render() }
            true
        }
        card
    }

    private fun keepStatus(e: WatchEntry): String {
        if (e.complete) return "Kept on phone"
        val (done, total) = CloudDownloads.progress(screen, e.key, e.fileIndex) ?: return "Keeping… downloading"
        return if (total > 0) "Keeping… ${done * 100 / total}%" else "Keeping… starting"
    }

    // ---------------------------------------------------------------- shared

    private fun topBar(text: String, brand: Boolean = false): LinearLayout = with(screen) {
        horizontal().apply {
            setPadding(side, dp(4), dp(4), dp(4))
            addView(
                oneLine(text, 22f, bold = true).apply { if (brand) setTextColor(color(R.color.accent)) },
                weighted(),
            )
            if (prefs.cloudKey.isNotBlank()) {
                addView(iconButton(R.drawable.ic_refresh, "Refresh library") {
                    library.refresh(force = true)
                    toast("Updating your library…")
                })
            }
            addView(iconButton(R.drawable.ic_settings, "Settings") { openSettings() })
        }
    }

    private fun sectionTitle(text: String): View = screen.label(text, 18f, bold = true).apply {
        setPadding(side, screen.dp(20), side, screen.dp(8))
    }

    private fun row(page: LinearLayout, heading: String, cards: List<View>) {
        page.addView(sectionTitle(heading))
        val strip = screen.horizontal().apply {
            gravity = Gravity.TOP
            setPadding(side, 0, side, 0)
        }
        cards.forEachIndexed { n, card ->
            (card.layoutParams as LinearLayout.LayoutParams).leftMargin = if (n > 0) gap else 0
            strip.addView(card)
        }
        val scroller = HorizontalScrollView(screen).apply {
            isHorizontalScrollBarEnabled = false
            addView(strip)
            setOnScrollChangeListener { _, x, _, _, _ -> rowScroll[heading] = x }
        }
        page.addView(scroller, matchWrap())
        rowScroll[heading]?.let { x -> scroller.post { scroller.scrollTo(x, 0) } }
    }

    private fun sideMargins(top: Int) = matchWrap(top).apply {
        leftMargin = side
        rightMargin = side
    }

    private fun openTitle(title: Title) {
        screen.startActivity(TitleActivity.intent(screen, title.key))
    }

    private fun openSettings(show: String? = null) {
        screen.startActivity(Intent(screen, SettingsActivity::class.java).putExtra(SettingsActivity.EXTRA_SHOW, show))
    }

    companion object {
        private const val WHITE = -0x1
        private const val BLACK = -0x1000000

        fun plural(count: Int, word: String) = if (count == 1) "1 $word" else "$count ${word}s"

        /** "Resume S1 E3", "Play", "Next: S2 E1". */
        fun playText(title: Title, next: UpNext): String {
            val code = Library.code(title, next.video)
            val word = when (next.action) {
                UpNext.Action.PLAY -> "Play"
                UpNext.Action.RESUME -> "Resume"
                UpNext.Action.NEXT -> if (code.isEmpty()) "Play next" else "Play"
                UpNext.Action.AGAIN -> "Watch again"
            }
            val showCode = code.isNotEmpty() && next.action != UpNext.Action.AGAIN
            return if (showCode) "$word $code" else word
        }
    }
}
