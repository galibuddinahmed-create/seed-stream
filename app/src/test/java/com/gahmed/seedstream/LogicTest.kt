package com.gahmed.seedstream

import com.gahmed.seedstream.engine.PieceMath
import com.gahmed.seedstream.engine.RangeHeader
import com.gahmed.seedstream.util.MediaFiles
import com.gahmed.seedstream.util.WatchRules
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PieceMathTest {

    private val mb = PieceMath.MB

    @Test
    fun mapsBytesToPiecesWithFileOffset() {
        // File starts 1.5 pieces into the torrent; 4 MB pieces.
        val m = PieceMath(fileOffset = 6 * mb, fileSize = 100 * mb, pieceLength = (4 * mb).toInt())
        assertEquals(1, m.firstPiece)
        assertEquals(1, m.pieceAt(0))
        assertEquals(2, m.pieceAt(2 * mb)) // torrent byte 8 MB
        assertEquals(26, m.lastPiece) // torrent byte 106 MB - 1
        assertEquals(2 * mb, m.pieceEnd(1)) // piece 1 ends at torrent byte 8 MB = file byte 2 MB
        assertEquals(0L, m.pieceStart(1))
        assertEquals(100 * mb, m.pieceEnd(26))
    }

    @Test
    fun clampsOutsideTheFile() {
        val m = PieceMath(0, 10 * mb, (1 * mb).toInt())
        assertEquals(0, m.pieceAt(-5))
        assertEquals(9, m.pieceAt(50 * mb))
        assertEquals(0..4, m.headerPieces(5 * mb))
        assertEquals(8..9, m.footerPieces(2 * mb))
        assertEquals(0..9, m.headerPieces(500 * mb))
    }

    @Test
    fun windowIsAMinuteOfVideoWithinLimits() {
        assertEquals(40 * mb, PieceMath.windowBytes(100_000)) // low bitrate: at least 40 MB
        assertEquals(60 * mb, PieceMath.windowBytes(mb)) // 1 MB/s: one minute
        assertEquals(200 * mb, PieceMath.windowBytes(50 * mb)) // 4K remux: at most 200 MB
    }

    @Test
    fun deadlinesGrowWithDistance() {
        val near = PieceMath.deadlineMs(0, mb, 0)
        val mid = PieceMath.deadlineMs(10 * mb, mb, 5)
        val far = PieceMath.deadlineMs(50 * mb, mb, 20)
        assertEquals(0, near)
        assertTrue(mid in 5_000..6_000) // 10 s of video away -> due in ~5 s
        assertTrue(far > mid)
        assertTrue(PieceMath.deadlineMs(Long.MAX_VALUE / 2000, 1, 0) <= 600_000)
    }

    @Test
    fun replanStepNeverZero() {
        assertEquals(1, PieceMath.replanStep(3))
        assertEquals(4, PieceMath.replanStep(64))
    }
}

class RangeHeaderTest {

    @Test
    fun noHeaderMeansWholeFile() {
        assertEquals(RangeHeader.Result.Full, RangeHeader.parse(null, 1000))
        assertEquals(RangeHeader.Result.Full, RangeHeader.parse("items=0-5", 1000))
    }

    @Test
    fun openAndClosedRanges() {
        assertEquals(RangeHeader.Result.Part(0, 999), RangeHeader.parse("bytes=0-", 1000))
        assertEquals(RangeHeader.Result.Part(100, 199), RangeHeader.parse("bytes=100-199", 1000))
        assertEquals(RangeHeader.Result.Part(900, 999), RangeHeader.parse("bytes=900-5000", 1000))
        assertEquals(RangeHeader.Result.Part(500, 999), RangeHeader.parse("bytes=500-, 0-1", 1000))
    }

    @Test
    fun suffixRanges() {
        assertEquals(RangeHeader.Result.Part(800, 999), RangeHeader.parse("bytes=-200", 1000))
        assertEquals(RangeHeader.Result.Part(0, 999), RangeHeader.parse("bytes=-5000", 1000))
    }

    @Test
    fun impossibleRanges() {
        assertEquals(RangeHeader.Result.Unsatisfiable, RangeHeader.parse("bytes=1000-", 1000))
        assertEquals(RangeHeader.Result.Unsatisfiable, RangeHeader.parse("bytes=50-10", 1000))
        assertEquals(RangeHeader.Result.Unsatisfiable, RangeHeader.parse("bytes=-0", 1000))
    }
}

class WatchRulesTest {

    private val min = 60_000L

    @Test
    fun finishedAt95PercentOrCredits() {
        assertFalse(WatchRules.isFinished(0, 100 * min))
        assertFalse(WatchRules.isFinished(50 * min, 100 * min))
        assertTrue(WatchRules.isFinished(95 * min, 100 * min))
        assertTrue(WatchRules.isFinished(99 * min, 100 * min)) // credits: < 2 min left
        assertFalse(WatchRules.isFinished(97 * min, 100 * min + 4 * min))
        // Short clip: the 2-minute credits rule doesn't apply
        assertFalse(WatchRules.isFinished(2 * min, 4 * min))
        assertFalse(WatchRules.isFinished(10, 0))
    }

    @Test
    fun resumeOffer() {
        assertFalse(WatchRules.shouldOfferResume(10_000, 100 * min)) // under 30 s
        assertTrue(WatchRules.shouldOfferResume(42 * min, 100 * min))
        assertFalse(WatchRules.shouldOfferResume(99 * min, 100 * min)) // finished
        assertEquals(0L, WatchRules.resumePoint(1_000))
        assertEquals(57_000L, WatchRules.resumePoint(60_000))
    }

    @Test
    fun formatting() {
        assertEquals("0:05", WatchRules.clock(5_000))
        assertEquals("4:05", WatchRules.clock(245_000))
        assertEquals("1:02:03", WatchRules.clock(3_723_000))
        assertEquals("40s", WatchRules.duration(40_000))
        assertEquals("12m", WatchRules.duration(12 * min))
        assertEquals("2h 05m", WatchRules.duration(125 * min))
        assertEquals("1.4 GB", WatchRules.size(1_400_000_000))
        assertEquals("12.3 MB/s", WatchRules.speed(12_300_000))
    }
}

class MediaFilesTest {

    @Test
    fun recognisesVideosAndSubtitles() {
        assertTrue(MediaFiles.isVideo("Sintel/sintel-1080p.mkv"))
        assertTrue(MediaFiles.isVideo("movie.MP4"))
        assertFalse(MediaFiles.isVideo("Film/Sample/sample.mkv"))
        assertFalse(MediaFiles.isVideo("Film/film-sample.mkv"))
        assertFalse(MediaFiles.isVideo("poster.jpg"))
        assertTrue(MediaFiles.isSubtitle("Sintel/Sintel.en.srt"))
        assertFalse(MediaFiles.isSubtitle("readme.txt"))
        assertEquals("video/x-matroska", MediaFiles.mimeType("a.mkv"))
        assertEquals("video/mp4", MediaFiles.mimeType("a.m4v"))
    }

    @Test
    fun cleansTitles() {
        assertEquals("Sintel 2010", MediaFiles.cleanTitle("Sintel.2010.1080p.mkv"))
        assertEquals("Big Buck Bunny", MediaFiles.cleanTitle("Big_Buck_Bunny_1080p_surround.avi"))
        assertEquals(
            "Show Name S01E02 Pilot",
            MediaFiles.cleanTitle("Show.Name.S01E02.Pilot.720p.WEB-DL.x264-GRP.mkv"),
        )
        assertEquals("Tears of Steel", MediaFiles.cleanTitle("[Blender] Tears of Steel [4K].mp4"))
        assertEquals("1080p", MediaFiles.cleanTitle("1080p.mkv")) // never empty
    }

    @Test
    fun sortsEpisodesNaturally() {
        val sorted = listOf("Ep 10.mkv", "Ep 2.mkv", "Ep 1.mkv", "ep 3.mkv").sortedWith(MediaFiles.naturalOrder)
        assertEquals(listOf("Ep 1.mkv", "Ep 2.mkv", "ep 3.mkv", "Ep 10.mkv"), sorted)
    }

    @Test
    fun picksSubtitlesForTheVideo() {
        val files = listOf(
            0 to "Sintel/sintel.mkv",
            1 to "Sintel/Sintel.en.srt",
            2 to "Sintel/Subs/Sintel.de.srt",
            3 to "Other/thing.srt",
            4 to "Sintel/poster.jpg",
        )
        assertEquals(listOf(1, 2), MediaFiles.matchingSubtitles("Sintel/sintel.mkv", files))

        // Huge season pack: only this episode's subtitles
        val pack = (1..50).flatMap { ep ->
            listOf(ep * 10 to "Show/Subs/Show.S01E%02d.en.srt".format(ep), ep * 10 + 1 to "Show/Subs/Show.S01E%02d.fr.srt".format(ep))
        }
        assertEquals(listOf(30, 31), MediaFiles.matchingSubtitles("Show/Show.S01E03.mkv", pack))
    }
}
