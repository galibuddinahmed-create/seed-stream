package com.gahmed.seedstream.library

import com.gahmed.seedstream.cloud.TbFile
import com.gahmed.seedstream.cloud.TbItem
import com.gahmed.seedstream.data.WatchEntry
import com.gahmed.seedstream.util.MediaFiles
import com.gahmed.seedstream.util.WatchRules

/** One video on the TorBox account, placed in a title (and, for series, a season and episode). */
data class Video(
    val hash: String,
    val item: TbItem,
    val file: TbFile,
    /** The file's path inside the torrent, safe to use as a path on the phone. */
    val path: String,
    val season: Int,
    val episode: Int,
    val lastEpisode: Int,
    val name: String,
) {
    val id: String get() = "$hash:${file.id}"
    val isExtra: Boolean get() = season == EXTRAS

    companion object {
        const val EXTRAS = -1
    }
}

enum class Kind { SERIES, FILM, COLLECTION }

/** One poster on the home screen: a series, a film, or a pack of unnumbered videos. */
data class Title(
    val key: String,
    /** Every key this title answers to (two spellings of one series share a title). */
    val keys: Set<String>,
    val name: String,
    val kind: Kind,
    val videos: List<Video>,
) {
    val addedAt: String get() = videos.maxOfOrNull { it.item.createdAt } ?: ""

    val items: List<TbItem> get() = videos.map { it.item }.distinctBy { it.id }

    /** Seasons in watching order: 1, 2, 3…, then specials (0), then extras. */
    val seasons: List<Int> get() = videos.map { it.season }.distinct().sortedWith(Library.seasonOrder)

    val episodeCount: Int
        get() = videos.filter { !it.isExtra }.flatMap { v -> (v.episode..v.lastEpisode).map { v.season to it } }.toSet().size
}

/** An episode as listed on a series page: from the guide, from TorBox, or both. */
data class EpisodeRow(val season: Int, val number: Int, val guide: GuideEpisode?, val copies: List<Video>) {
    val saved: Boolean get() = copies.isNotEmpty()
}

/** Looks up what's been watched for a video, whichever way it was played. */
class Watched(history: List<WatchEntry>) {

    private val byTorrent = history.groupBy { it.key }

    fun entryFor(video: Video): WatchEntry? {
        val rows = byTorrent[video.hash] ?: return null
        return rows.firstOrNull { it.filePath == video.path }
            ?: rows.firstOrNull { it.fileSize == video.file.size && MediaFiles.samePath(it.filePath, video.path) }
    }

    fun isFinished(video: Video): Boolean = entryFor(video)?.finished == true

    /** Really watched, not just opened or marked Keep. */
    fun started(video: Video): WatchEntry? =
        entryFor(video)?.takeIf { it.finished || it.positionMs >= WatchRules.RESUME_AFTER_MS }
}

/** What a title's big Play button should play. */
data class UpNext(val video: Video, val action: Action) {
    enum class Action { PLAY, RESUME, NEXT, AGAIN }
}

/** Organises a TorBox account into series, seasons, episodes and films. Pure Kotlin. */
object Library {

    val seasonOrder: Comparator<Int> = compareBy({ if (it > 0) 0 else if (it == 0) 1 else 2 }, { it })

    private val hexHash = Regex("[0-9a-f]{40}|[0-9a-f]{64}")

    private class Draft(val key: String, val name: String, val kind: Kind, val video: Video)

    /**
     * @param showIdOf the TV guide id for a name key, so two spellings of one series become one title.
     */
    fun build(items: List<TbItem>, showIdOf: (String) -> Int? = { null }): List<Title> {
        val drafts = items.flatMap(::draftsFor)
        return drafts
            .groupBy { d -> if (d.kind == Kind.SERIES) showIdOf(d.key)?.let { "guide:$it" } ?: d.key else d.key }
            .values
            .map { group ->
                val keys = group.map { it.key }.toSortedSet()
                val name = group.groupingBy { it.name }.eachCount().maxByOrNull { it.value }!!.key
                val videos = group.map { it.video }.sortedWith(
                    compareBy<Video, Int>(seasonOrder) { it.season }
                        .thenBy { it.episode }
                        .thenBy(MediaFiles.naturalOrder) { it.path }
                )
                Title(keys.first(), keys, name, group.first().kind, videos)
            }
            .sortedByDescending { it.addedAt }
    }

    private fun draftsFor(item: TbItem): List<Draft> {
        val hash = item.hash.lowercase()
        // The hash names a folder on the phone, so it must be a real one.
        if (!hexHash.matches(hash)) return emptyList()
        val files = item.files
            .filter { MediaFiles.isVideo(it.name) && MediaFiles.safePath(it.name).isNotEmpty() }
            .sortedWith { a, b -> MediaFiles.naturalCompare(a.name, b.name) }
        if (files.isEmpty()) return emptyList()

        val several = files.size > 1
        val parsed = files.associateWith { EpisodeParser.parse(it.name, item.name, several) }
        val episodes = parsed.values.filterNotNull()

        fun video(f: TbFile, season: Int, first: Int, last: Int, name: String) =
            Video(hash, item, f, MediaFiles.safePath(f.name), season, first, last, name)

        if (episodes.isNotEmpty()) {
            val mainShow = episodes.groupingBy { it.show }.eachCount().maxByOrNull { it.value }!!.key
            return files.mapNotNull { f ->
                val p = parsed[f]
                val show = p?.show ?: mainShow
                val key = EpisodeParser.normalise(show)
                if (key.isEmpty()) return@mapNotNull null
                val video = if (p != null) {
                    video(f, p.season, p.episode, p.lastEpisode, p.title)
                } else {
                    video(f, Video.EXTRAS, 1, 1, MediaFiles.cleanTitle(f.name))
                }
                Draft("series:$key", show, Kind.SERIES, video)
            }
        }

        val biggest = files.maxByOrNull { it.size }!!
        val isFilm = files.all { it === biggest || biggest.size > it.size * 3 }
        val key = "torrent:$hash"
        return if (isFilm) {
            val name = MediaFiles.cleanTitle(biggest.name)
            files.mapIndexed { n, f ->
                val season = if (f === biggest) 1 else Video.EXTRAS
                Draft(key, name, Kind.FILM, video(f, season, n + 1, n + 1, MediaFiles.cleanTitle(f.name)))
            }
        } else {
            val name = MediaFiles.cleanTitle(item.name.ifBlank { biggest.name })
            files.mapIndexed { n, f ->
                Draft(key, name, Kind.COLLECTION, video(f, 1, n + 1, n + 1, MediaFiles.cleanTitle(f.name)))
            }
        }
    }

    /** The copy to play when several torrents have the same episode. */
    fun best(copies: List<Video>, watched: Watched): Video? = copies.maxWithOrNull(
        compareBy<Video>(
            { it.item.playable },
            { it.item.ready },
            { watched.started(it)?.lastWatched ?: 0L },
            { it.item.airlocked },
            { it.file.size },
        )
    )

    /** Everything playable in watching order, one copy per episode (a double episode once). */
    fun watchOrder(title: Title, watched: Watched): List<Video> {
        val main = title.videos.filter { !it.isExtra && it.item.playable }
        val regular = main.filter { it.season > 0 }.ifEmpty { main }
        val order = regular.groupBy { it.season to it.episode }.values
            .mapNotNull { best(it, watched) }
            .sortedWith(compareBy<Video, Int>(seasonOrder) { it.season }.thenBy { it.episode })
        val result = ArrayList<Video>()
        for (video in order) {
            val previous = result.lastOrNull()
            // Skip a single episode that the double episode just before it already contains.
            if (previous != null && previous.season == video.season &&
                previous.lastEpisode > previous.episode && video.lastEpisode <= previous.lastEpisode
            ) continue
            result.add(video)
        }
        return result
    }

    fun upNext(title: Title, watched: Watched): UpNext? {
        val order = watchOrder(title, watched)
        val first = order.firstOrNull() ?: return null
        val latest = order.mapNotNull { v -> watched.started(v)?.let { v to it } }.maxByOrNull { it.second.lastWatched }
            ?: return UpNext(first, UpNext.Action.PLAY)
        if (!latest.second.finished) return UpNext(latest.first, UpNext.Action.RESUME)
        val rest = order.subList(order.indexOf(latest.first) + 1, order.size)
        val next = rest.firstOrNull { !watched.isFinished(it) } ?: return UpNext(first, UpNext.Action.AGAIN)
        return UpNext(next, UpNext.Action.NEXT)
    }

    /** The episode after [current], even when it lives in another torrent or the next season. */
    fun after(title: Title, current: Video, watched: Watched): Video? {
        if (title.kind == Kind.FILM || current.isExtra) return null
        return watchOrder(title, watched).firstOrNull {
            seasonOrder.compare(it.season, current.season) > 0 ||
                (it.season == current.season && it.episode > current.lastEpisode)
        }
    }

    fun seasonsToShow(title: Title, guide: Guide?): List<Int> =
        (title.seasons + guide?.episodes.orEmpty().map { it.season }).distinct().sortedWith(seasonOrder)

    /** Every episode of a season: the saved ones, and the guide's others (shown as not saved). */
    fun episodes(title: Title, season: Int, guide: Guide?): List<EpisodeRow> {
        val saved = title.videos.filter { it.season == season }
        // Extras and unnumbered packs have no real numbers: one row each.
        if (season == Video.EXTRAS || title.kind != Kind.SERIES) {
            return saved.map { EpisodeRow(season, it.episode, null, listOf(it)) }
        }
        val listed = guide?.episodes.orEmpty().filter { it.season == season }.associateBy { it.number }
        val numbers = (listed.keys + saved.flatMap { (it.episode..it.lastEpisode).toList() }).toSortedSet()
        return numbers.map { n -> EpisodeRow(season, n, listed[n], saved.filter { n in it.episode..it.lastEpisode }) }
    }

    fun seasonName(season: Int): String = when (season) {
        Video.EXTRAS -> "Extras"
        0 -> "Specials"
        else -> "Season $season"
    }

    /** "S2 E5", or "S1 E1–2" for a double episode. Empty for films and extras. */
    fun code(title: Title, video: Video): String {
        if (title.kind != Kind.SERIES || video.isExtra) return ""
        val numbers = if (video.lastEpisode > video.episode) "${video.episode}–${video.lastEpisode}" else "${video.episode}"
        return "S${video.season} E$numbers"
    }

    fun episodeName(video: Video, guide: Guide?): String =
        guide?.episodes?.firstOrNull { it.season == video.season && it.number == video.episode }?.name
            ?.takeIf { it.isNotBlank() } ?: video.name

    /** How a video is named in history and in the player. */
    fun fullName(title: Title, video: Video, guide: Guide?): String {
        if (title.kind != Kind.SERIES) return video.name.ifBlank { title.name }
        val show = guide?.show?.name ?: title.name
        return listOf(show, code(title, video), episodeName(video, guide)).filter { it.isNotBlank() }.joinToString(" · ")
    }
}
