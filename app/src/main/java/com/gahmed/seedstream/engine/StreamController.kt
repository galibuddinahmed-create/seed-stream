package com.gahmed.seedstream.engine

import org.libtorrent4j.Priority
import org.libtorrent4j.TorrentHandle
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile

/**
 * Streams one video file out of a torrent while it downloads.
 *
 * - The chosen file downloads; the torrent's other files are skipped (except subtitles and files
 *   you chose to Keep).
 * - The start and end of the file come first (players read the header and often the index there).
 * - A read-ahead window (about a minute of video) ahead of wherever the player is reading gets
 *   piece deadlines, so the fastest peers deliver those pieces first and in order.
 * - When the player jumps somewhere else, the window moves there and the old one is dropped.
 * - Everything else in the file keeps downloading at full speed in the background.
 */
class StreamController(
    private val engine: TorrentEngine,
    val key: String,
    val th: TorrentHandle,
    val fileIndex: Int,
) {
    private val files = th.torrentFile().files()

    val fileName: String = files.fileName(fileIndex)
    val filePath: String = files.filePath(fileIndex)
    val fileSize: Long = files.fileSize(fileIndex)
    val file = File(th.savePath(), filePath)
    val math = PieceMath(files.fileOffset(fileIndex), fileSize, files.pieceLength())

    /** Video bitrate in bytes/s; a guess (8 Mbit/s) until the player reports the length. */
    @Volatile var videoBytesPerSecond: Long = 1L * 1024 * 1024

    /** True while the player is waiting for a piece that hasn't arrived yet. */
    @Volatile var waiting = false
        private set

    /** The most recent byte the player asked for: where it is in the file. */
    @Volatile var readPosition = 0L
        private set

    @Volatile var stopped = false
        private set

    private val deadlined = HashSet<Int>()
    private var protectedPieces: Set<Int> = emptySet()
    private var windowHead = -1

    /** Call once, before the player starts reading. */
    fun start(subtitleFiles: Collection<Int>, keptFiles: Collection<Int>) {
        val n = files.numFiles()
        th.prioritizeFiles(Array(n) { i ->
            when (i) {
                fileIndex -> Priority.DEFAULT
                in subtitleFiles -> Priority.TOP_PRIORITY
                in keptFiles -> Priority.DEFAULT
                else -> Priority.IGNORE
            }
        })
        synchronized(this) {
            val header = math.headerPieces(maxOf(5 * PieceMath.MB, fileSize / 100))
            val footer = math.footerPieces(2 * PieceMath.MB)
            var order = 0
            for (p in header) th.setPieceDeadline(p, order++ * 25)
            for (p in footer) th.setPieceDeadline(p, 150 + order++ * 25)
            protectedPieces = (header.toSet() + footer.toSet())
            for (f in subtitleFiles) {
                if (files.fileSize(f) <= 0) continue
                for (p in files.pieceIndexAtFile(f)..files.lastPieceIndexAtFile(f)) th.setPieceDeadline(p, 300)
            }
            planWindow(0L, force = true)
        }
        th.resume()
    }

    /** The player is reading at [pos]: keep the read-ahead window in front of it. */
    @Synchronized
    fun onRead(pos: Long) {
        if (stopped) return
        val piece = math.pieceAt(pos)
        // Players peek at the end of the file for its index; don't drag the window there.
        if (piece in protectedPieces && pos > fileSize / 2 && windowHead in 0 until piece) return
        planWindow(pos, force = false)
    }

    private fun planWindow(pos: Long, force: Boolean) {
        val piece = math.pieceAt(pos)
        val window = math.piecesFor(pos, PieceMath.windowBytes(videoBytesPerSecond))
        val step = PieceMath.replanStep(window.last - window.first + 1)
        if (!force && windowHead >= 0 && piece >= windowHead && piece - windowHead < step) return
        windowHead = piece
        val wanted = HashSet<Int>()
        var order = 0
        for (p in window) {
            if (!th.havePiece(p)) {
                wanted.add(p)
                val ahead = (math.pieceStart(p) - pos).coerceAtLeast(0L)
                th.setPieceDeadline(p, PieceMath.deadlineMs(ahead, videoBytesPerSecond, order))
            }
            order++
        }
        // Drop the urgency of pieces from the old window (after a jump), but not the header/footer.
        for (old in deadlined) {
            if (old !in wanted && old !in protectedPieces && !th.havePiece(old)) th.resetPieceDeadline(old)
        }
        deadlined.clear()
        deadlined.addAll(wanted)
    }

    /**
     * Writes file bytes [start]..[end] to the player, waiting for each piece to arrive.
     * [peerGone] is checked while waiting so a connection the player dropped doesn't linger.
     */
    fun pump(start: Long, end: Long, out: OutputStream, peerGone: () -> Boolean) {
        val buffer = ByteArray(256 * 1024)
        var pos = start
        var raf: RandomAccessFile? = null
        try {
            while (pos <= end && !stopped) {
                readPosition = pos
                onRead(pos)
                val piece = math.pieceAt(pos)
                if (!th.havePiece(piece)) {
                    waiting = true
                    while (!stopped && !engine.waitForPiece(th, piece, 1_000)) {
                        if (peerGone()) return
                    }
                    waiting = false
                    if (stopped) return
                }
                if (raf == null) raf = RandomAccessFile(file, "r")
                val chunk = minOf(buffer.size.toLong(), end - pos + 1, math.pieceEnd(piece) - pos).toInt()
                raf.seek(pos)
                val read = raf.read(buffer, 0, chunk)
                if (read <= 0) throw IOException("Read past the end of ${file.name}")
                out.write(buffer, 0, read)
                pos += read
            }
            out.flush()
        } finally {
            waiting = false
            try {
                raf?.close()
            } catch (e: IOException) {
            }
        }
    }

    /** Bytes downloaded without a gap from where the player is reading. */
    fun bufferedAhead(): Long {
        val pos = readPosition
        var p = math.pieceAt(pos)
        if (!th.havePiece(p)) return 0
        while (p < math.lastPiece && th.havePiece(p + 1)) p++
        return (math.pieceEnd(p) - pos).coerceAtLeast(0L)
    }

    /** Which parts of the file are downloaded, split into [buckets] parts (for the bar under the seek bar). */
    fun downloadedMap(buckets: Int): BooleanArray {
        val pieces = th.status(TorrentHandle.QUERY_PIECES).pieces()
        val first = math.firstPiece
        val count = math.lastPiece - first + 1
        val n = minOf(buckets, count).coerceAtLeast(1)
        return BooleanArray(n) { b ->
            val from = first + (b.toLong() * count / n).toInt()
            val to = first + ((b + 1).toLong() * count / n).toInt() - 1
            (from..maxOf(from, to)).all { it < pieces.size() && pieces.getBit(it) }
        }
    }

    fun downloadedBytes(): Long = try {
        th.fileProgress(TorrentHandle.PIECE_GRANULARITY)[fileIndex]
    } catch (e: Exception) {
        0L
    }

    fun isComplete(): Boolean = downloadedBytes() >= fileSize

    /** Subtitle file inside the torrent, once it has fully downloaded. */
    fun completedFile(index: Int): File? = try {
        val size = files.fileSize(index)
        if (th.fileProgress(TorrentHandle.PIECE_GRANULARITY)[index] >= size) File(th.savePath(), files.filePath(index)) else null
    } catch (e: Exception) {
        null
    }

    fun stop() {
        synchronized(this) {
            stopped = true
            try {
                if (th.isValid()) th.clearPieceDeadlines()
            } catch (e: Exception) {
            }
        }
    }
}
