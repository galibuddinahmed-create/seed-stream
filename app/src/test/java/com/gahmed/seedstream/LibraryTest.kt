package com.gahmed.seedstream

import com.gahmed.seedstream.cloud.TbFile
import com.gahmed.seedstream.cloud.TbItem
import com.gahmed.seedstream.cloud.TorBoxApi
import com.gahmed.seedstream.data.WatchEntry
import com.gahmed.seedstream.library.EpisodeParser
import com.gahmed.seedstream.library.Guide
import com.gahmed.seedstream.library.GuideCache
import com.gahmed.seedstream.library.GuideEpisode
import com.gahmed.seedstream.library.GuideShow
import com.gahmed.seedstream.library.Kind
import com.gahmed.seedstream.library.Library
import com.gahmed.seedstream.library.ParsedEpisode
import com.gahmed.seedstream.library.TvMaze
import com.gahmed.seedstream.library.UpNext
import com.gahmed.seedstream.library.Video
import com.gahmed.seedstream.library.Watched
import com.gahmed.seedstream.util.MediaFiles
import com.gahmed.seedstream.util.WatchRules
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EpisodeParserTest {

    private fun parse(path: String, torrent: String = "", several: Boolean = false): ParsedEpisode? =
        EpisodeParser.parse(path, torrent, several)

    private fun check(expected: String, p: ParsedEpisode?) =
        assertEquals(expected, p?.let { "${it.show}|${it.season}|${it.episode}-${it.lastEpisode}" })

    @Test
    fun standardNumbering() {
        check("Pioneer One|1|2-2", parse("Pioneer.One.S01E02.720p.x264-GRP.mkv"))
        check("Pioneer One|1|2-2", parse("Pioneer One - s1e2 - The Man.mp4"))
        check("Pioneer One|1|2-2", parse("pioneer/Pioneer_One_S01.E02.mkv"))
        check("Some Show|12|104-104", parse("Some Show S12 E104.mkv"))
        check("Big Dig|2019|5-5", parse("Big.Dig.S2019E05.mkv"))
        assertEquals("The Man", parse("Pioneer One - S01E02 - The Man (720p).mp4")?.title)
    }

    @Test
    fun doubleEpisodes() {
        check("Some Show|1|1-2", parse("Some.Show.S01E01E02.mkv"))
        check("Some Show|1|1-2", parse("Some.Show.S01E01-E02.mkv"))
        check("Some Show|1|1-2", parse("Some.Show.S01E01-02.mkv"))
        check("Some Show|1|1-1", parse("Some.Show.S01E01-720p.mkv"))
    }

    @Test
    fun otherStyles() {
        check("Old Show|3|7-7", parse("Old Show 3x07.avi"))
        check("Old Show|2|4-4", parse("Old Show Season 2 Episode 4.avi"))
        check("Old Show|1|5-5", parse("[Group] Old Show - 05 (1080p).mkv"))
        check("Old Show|1|3-3", parse("Old Show/Old Show Episode 3.mp4", several = true))
    }

    @Test
    fun namesFromFolders() {
        check("Open Series|2|1-1", parse("Open Series/Season 2/01 - Start.mkv", several = true))
        assertEquals("Start", parse("Open Series/Season 2/01 - Start.mkv", several = true)?.title)
        check("Open Series|1|2-2", parse("Open Series S01 1080p/S01E02.mkv", several = true))
        check("Open Series|1|2-2", parse("Season 1/E02.mkv", "Open Series Complete Series", several = true))
        check("Open Series|0|1-1", parse("Open Series/Specials/01.mkv", several = true))
        check("Open Series|4|9-9", parse("09.mkv", "Open.Series.Season.4.720p", several = true))
    }

    @Test
    fun namesThatLookLikeTags() {
        check("The Proper Extended Family|1|1-1", parse("The.Proper.Extended.Family.S01E01.mkv"))
        check("1923|1|1-1", parse("1923.S01E01.mkv"))
        check("Open Series|1|1-1", parse("www.example.org - Open Series S01E01.mkv"))
        check("Open Series 2010|1|1-1", parse("Open Series (2010) S01E01.mkv"))
        // A year after the word "Series" or "Season" isn't a season number
        check("Open Series 2010|1|1-1", parse("Open.Series.2010.S01E01.mkv"))
        check("Open Series 2010|2|3-3", parse("Season 2/03.mkv", "Open Series 2010 Season 2", several = true))
    }

    @Test
    fun filmsAreNotEpisodes() {
        assertNull(parse("Sintel.2010.1080p.mkv"))
        assertNull(parse("Tears of Steel 1920x1080.mp4"))
        assertNull(parse("Big Buck Bunny 5.1x264.mkv"))
        assertNull(parse("Space Film Episode 4.mkv")) // one film with "Episode" in its name
        assertNull(parse("Blade of Grass 2049.mkv"))
        assertNull(parse("Holiday Videos/beach.mp4", several = true))
    }

    @Test
    fun normalisedNames() {
        assertEquals("shows and tales", EpisodeParser.normalise("Shows & Tales"))
        assertEquals("pokemon its here", EpisodeParser.normalise("Pokémon: It’s Here"))
    }
}

class LibraryTest {

    private var nextId = 0

    private fun item(
        name: String,
        vararg files: Pair<String, Long>,
        ready: Boolean = true,
        airlocked: Boolean = false,
        created: String = "2026-11-01",
    ): TbItem {
        val id = ++nextId
        return TbItem(
            id = id, hash = id.toString().padStart(40, '0'), name = name, size = files.sumOf { it.second },
            finished = ready, present = ready, progress = 1.0, speed = 0, etaSeconds = 0, seeds = 0,
            state = if (ready) "cached" else "downloading",
            files = files.mapIndexed { n, f -> TbFile(n, f.first, f.first.substringAfterLast('/'), f.second) },
            airlocked = airlocked, createdAt = created,
        )
    }

    private fun seen(v: Video, position: Long, finished: Boolean, at: Long) = WatchEntry(
        key = v.hash, fileIndex = 1_000_000 + v.file.id, title = "", torrentName = "", filePath = v.path,
        fileSize = v.file.size, source = "", positionMs = position, durationMs = 3_000_000, watchedMs = position,
        firstWatched = at, lastWatched = at, finished = finished, kept = false, complete = false,
    )

    private val nobody = Watched(emptyList())

    @Test
    fun seriesAcrossTorrentsBecomeOneTitle() {
        val titles = Library.build(
            listOf(
                item("Open Series S01", "Open Series S01/Open.Series.S01E01.mkv" to 500L, "Open Series S01/Open.Series.S01E02.mkv" to 500L),
                item("open series s01e03", "open series s01e03.mkv" to 510L),
                item("Open.Series.S02E01", "Open.Series.S02E01.mkv" to 520L),
            )
        )
        val show = titles.single()
        assertEquals(Kind.SERIES, show.kind)
        assertEquals("Open Series", show.name)
        assertEquals(listOf(1, 2), show.seasons)
        assertEquals(4, show.episodeCount)
    }

    @Test
    fun twoSpellingsMergeThroughTheGuide() {
        val items = listOf(
            item("a", "The Open Series S01E01.mkv" to 1L),
            item("b", "Open Series 2010 S01E02.mkv" to 1L),
        )
        assertEquals(2, Library.build(items).size)
        val merged = Library.build(items) { 77 }.single()
        assertEquals(setOf("series:the open series", "series:open series 2010"), merged.keys)
    }

    @Test
    fun filmsPacksAndExtras() {
        val titles = Library.build(
            listOf(
                item("Sintel", "Sintel/Sintel.2010.1080p.mkv" to 900L, "Sintel/making-of.mp4" to 100L, "Sintel/Sintel.en.srt" to 1L),
                item("Holiday Videos", "Holiday Videos/beach.mp4" to 100L, "Holiday Videos/hills.mp4" to 120L),
                item("Open Series", "Open Series/S01E01.mkv" to 400L, "Open Series/Behind the scenes.mkv" to 90L),
                item("Just a picture", "poster.jpg" to 5L),
            )
        ).associateBy { it.kind }
        assertEquals(3, titles.size)
        assertEquals("Sintel 2010", titles.getValue(Kind.FILM).name)
        assertEquals(2, titles.getValue(Kind.COLLECTION).videos.size)
        val series = titles.getValue(Kind.SERIES)
        assertEquals(listOf(1, Video.EXTRAS), series.seasons)
        assertEquals(1, series.episodeCount)
    }

    @Test
    fun unsafeItemsStayOut() {
        val bad = item("x", "Open Series S01E01.mkv" to 1L).copy(hash = "")
        assertTrue(Library.build(listOf(bad)).isEmpty())
        val climbing = Library.build(listOf(item("y", "../../Open Series S01E01.mkv" to 1L))).single().videos.single()
        assertEquals("Open Series S01E01.mkv", climbing.path)
    }

    @Test
    fun nextGoesAcrossTorrentsAndSeasons() {
        val show = Library.build(
            listOf(
                item("s1", "S/Open Series S01E01.mkv" to 1L, "S/Open Series S01E02.mkv" to 1L),
                item("s2", "Open Series S02E01.mkv" to 1L),
                item("special", "Open Series S00E01.mkv" to 1L),
            )
        ).single()
        val (e1, e2, s2) = Library.watchOrder(show, nobody)
        assertEquals(3, Library.watchOrder(show, nobody).size) // the special isn't in the normal order
        assertEquals(e2, Library.after(show, e1, nobody))
        assertEquals(s2, Library.after(show, e2, nobody))
        assertNull(Library.after(show, s2, nobody))
    }

    @Test
    fun doubleEpisodeIsWatchedOnce() {
        val show = Library.build(
            listOf(
                item("double", "Open Series S01E01E02.mkv" to 2L),
                item("single", "Open Series S01E02.mkv" to 1L),
                item("three", "Open Series S01E03.mkv" to 1L),
            )
        ).single()
        val order = Library.watchOrder(show, nobody)
        assertEquals(listOf(1, 3), order.map { it.episode })
        assertEquals(3, Library.after(show, order[0], nobody)?.episode)
    }

    @Test
    fun upNextFollowsWatching() {
        val show = Library.build(
            listOf(item("s", "S/Open Series S01E01.mkv" to 1L, "S/Open Series S01E02.mkv" to 1L, "S/Open Series S01E03.mkv" to 1L))
        ).single()
        val (e1, e2, e3) = show.videos
        fun next(vararg rows: WatchEntry) = Library.upNext(show, Watched(rows.toList()))

        assertEquals(UpNext(e1, UpNext.Action.PLAY), next())
        assertEquals(UpNext(e2, UpNext.Action.RESUME), next(seen(e1, 3_000_000, true, 1), seen(e2, 600_000, false, 2)))
        assertEquals(UpNext(e2, UpNext.Action.NEXT), next(seen(e1, 3_000_000, true, 1)))
        assertEquals(UpNext(e3, UpNext.Action.NEXT), next(seen(e2, 3_000_000, true, 1)))
        assertEquals(UpNext(e1, UpNext.Action.AGAIN), next(seen(e3, 3_000_000, true, 1)))
        // Only opened for a moment, or just marked Keep: not "watching"
        assertEquals(UpNext(e1, UpNext.Action.PLAY), next(seen(e3, 2_000, false, 9)))
    }

    @Test
    fun theReadyAndWatchedCopyWins() {
        val show = Library.build(
            listOf(
                item("small", "Open Series S01E01 480p.mkv" to 100L),
                item("big", "Open Series S01E01 1080p.mkv" to 900L),
                item("fetching", "Open Series S01E01 2160p.mkv" to 5_000L, ready = false),
            )
        ).single()
        assertEquals(900L, Library.best(show.videos, nobody)?.file?.size)
        val small = show.videos.first { it.file.size == 100L }
        assertEquals(small, Library.best(show.videos, Watched(listOf(seen(small, 90_000, false, 5)))))
    }

    @Test
    fun watchedFromPeersCountsInTheLibrary() {
        val video = Library.build(listOf(item("s", "TorBox Name/Open Series S01E01.mkv" to 9L))).single().videos.single()
        val peers = seen(video, 80_000, false, 1).copy(fileIndex = 3, filePath = "Peer Name/Open Series S01E01.mkv")
        assertEquals(peers, Watched(listOf(peers)).entryFor(video))
    }

    @Test
    fun everyEpisodeIsListed() {
        val show = Library.build(listOf(item("s", "Open Series S01E02.mkv" to 1L, "Open Series S03E01.mkv" to 1L))).single()
        val info = GuideShow(1, "Open Series", "", 2010, emptyList(), "Ended", "", "", 1, null, null)
        val guide = Guide(
            info,
            listOf(1 to 1, 1 to 2, 1 to 3, 2 to 1).map { (s, e) -> GuideEpisode(s, e, "Part $e", "", "", 40, null) },
        )
        assertEquals(listOf(1, 2, 3), Library.seasonsToShow(show, guide))
        assertEquals(listOf(false, true, false), Library.episodes(show, 1, guide).map { it.saved })
        assertEquals(listOf(false), Library.episodes(show, 2, guide).map { it.saved })
        assertEquals(listOf(true), Library.episodes(show, 3, guide).map { it.saved })
        assertEquals("Open Series · S1 E2 · Part 2", Library.fullName(show, show.videos[0], guide))
        assertEquals(guide, GuideCache.read(GuideCache.write(GuideCache.Saved(guide, 5))).guide)
    }

    @Test
    fun libraryCopyReadsBack() {
        val original = item("Open Series", "Open Series S01E01.mkv" to 7L, airlocked = true)
            .copy(expiresAt = "2026-12-22T00:00:00Z", otherHashes = listOf("ab"))
        assertEquals(original, TorBoxApi.parseItem(JSONObject(original.toJson().toString())))
    }

    @Test
    fun movingIntoStorageIsNotExpired() {
        val base = item("x", "x.mkv" to 1L).copy(present = false, state = "uploading")
        assertFalse(base.copy(active = true).gone)
        assertTrue(base.copy(active = true).fetching)
        assertTrue(base.copy(active = false).gone)
        assertTrue(base.copy(finished = false, state = "expired").gone)
    }
}

class TvMazeTest {

    private fun show(id: Int, name: String, year: Int?, weight: Int = 50) =
        GuideShow(id, name, "", year, emptyList(), "Ended", "", "", weight, null, null)

    @Test
    fun onlyConfidentMatches() {
        val results = listOf(show(1, "The Open Series", 1975, 20), show(2, "Open Series", 2010, 90), show(3, "Open Series Stories", 2012))
        assertEquals(2, TvMaze.choose("open series", results)?.id)
        assertEquals(1, TvMaze.choose("Open Series 1975", results)?.id)
        assertEquals(2, TvMaze.choose("Open Series US", results)?.id)
        assertNull(TvMaze.choose("Open", results))
        assertNull(TvMaze.choose("Open Series 1999", results))
        assertEquals(4, TvMaze.choose("Space 1999", listOf(show(4, "Space: 1999", 1975)))?.id)
    }

    @Test
    fun searches() {
        assertEquals(listOf("Open Series 2010", "Open Series"), TvMaze.queries("Open Series 2010"))
        assertEquals(listOf("Open Series"), TvMaze.queries("Open Series"))
    }

    @Test
    fun reading() {
        val parsed = TvMaze.parseShow(
            JSONObject(
                """{"id":4908,"name":"Pioneer One","url":"https://x","premiered":"2010-06-16","genres":["Drama"],
                "status":"Ended","network":null,"webChannel":{"name":"Pioneer One TV"},"weight":76,
                "summary":"<p>A relic &amp; a mystery.</p>","image":null}"""
            )
        )
        assertEquals(2010, parsed.year)
        assertEquals("Pioneer One TV", parsed.network)
        assertEquals("A relic & a mystery.", parsed.summary)
        assertNull(parsed.poster)

        val episodes = TvMaze.parseEpisodes(
            JSONArray("""[{"season":1,"number":1,"name":"Earthfall","runtime":32},{"season":1,"number":null,"name":"Special"}]""")
        )
        assertEquals(listOf("Earthfall"), episodes.map { it.name })

        val images = JSONArray(
            """[{"type":"poster","resolutions":{"original":{"url":"p"}}},
            {"type":"background","main":false,"resolutions":{"original":{"url":"first"}}},
            {"type":"background","main":true,"resolutions":{"original":{"url":"main"}}}]"""
        )
        assertEquals("main", TvMaze.pickBackdrop(images))
    }
}

class SeriesFilesTest {

    @Test
    fun samePath() {
        assertTrue(MediaFiles.samePath("A/Season 1/01.mkv", "B/Season 1/01.mkv"))
        assertTrue(MediaFiles.samePath("01.mkv", "A/01.mkv"))
        assertFalse(MediaFiles.samePath("A/Season 1/01.mkv", "A/Season 2/01.mkv"))
        assertFalse(MediaFiles.samePath("01.mkv", "02.mkv"))
    }

    @Test
    fun onlyThisEpisodesSubtitles() {
        val files = listOf(
            0 to "S/Show.S01E01.en.srt",
            1 to "S/Show.S01E02.en.srt",
            2 to "S/commentary.srt",
        )
        assertEquals(listOf(1, 2), MediaFiles.matchingSubtitles("S/Show.S01E02.mkv", files))
    }

    @Test
    fun droppedConnectionIsNotFinished() {
        assertTrue(WatchRules.endedEarly(600_000, 3_000_000))
        assertFalse(WatchRules.endedEarly(2_990_000, 3_000_000))
        assertFalse(WatchRules.endedEarly(5, 0))
    }
}
