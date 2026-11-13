package com.gahmed.seedstream.engine

/**
 * Maps byte positions inside one video file to torrent pieces, and works out how urgently each
 * piece ahead of the playhead is needed. Pure Kotlin so it can be unit-tested.
 *
 * [fileOffset] is where the file starts inside the whole torrent (files are laid end to end).
 */
class PieceMath(val fileOffset: Long, val fileSize: Long, val pieceLength: Int) {

    val firstPiece: Int = pieceAt(0)
    val lastPiece: Int = pieceAt(fileSize - 1)

    /** The piece holding file byte [pos] (clamped to the file). */
    fun pieceAt(pos: Long): Int {
        val clamped = pos.coerceIn(0L, (fileSize - 1).coerceAtLeast(0L))
        return ((fileOffset + clamped) / pieceLength).toInt()
    }

    /** First file byte that is NOT in [piece] (clamped to the file size). */
    fun pieceEnd(piece: Int): Long =
        ((piece + 1).toLong() * pieceLength - fileOffset).coerceIn(0L, fileSize)

    /** First file byte of [piece] (0 for the piece the file starts in). */
    fun pieceStart(piece: Int): Long =
        (piece.toLong() * pieceLength - fileOffset).coerceIn(0L, fileSize)

    /** Pieces covering [bytes] bytes starting at file byte [from]. */
    fun piecesFor(from: Long, bytes: Long): IntRange =
        pieceAt(from)..pieceAt(from + bytes.coerceAtLeast(1L) - 1)

    /** Pieces covering the first [bytes] of the file (where MKV/MP4 keep their headers). */
    fun headerPieces(bytes: Long): IntRange = piecesFor(0, bytes.coerceAtMost(fileSize))

    /** Pieces covering the last [bytes] of the file (where many MP4/MKV keep their index). */
    fun footerPieces(bytes: Long): IntRange = pieceAt(fileSize - bytes.coerceAtMost(fileSize))..lastPiece

    companion object {
        const val MB = 1024L * 1024L

        /** How far ahead to fetch: about 60 s of video, never less than 40 MB or more than 200 MB. */
        fun windowBytes(videoBytesPerSecond: Long): Long =
            (videoBytesPerSecond * 60).coerceIn(40 * MB, 200 * MB)

        /**
         * Deadline (ms from now) for a piece starting [aheadBytes] after the playhead. It's due
         * at half the time the player needs to reach it, which leaves room for slow peers, plus a
         * small step per piece ([order]) so pieces arrive in playing order.
         */
        fun deadlineMs(aheadBytes: Long, videoBytesPerSecond: Long, order: Int): Int {
            val playMs = aheadBytes.coerceAtLeast(0L) * 1000L / videoBytesPerSecond.coerceAtLeast(1L)
            return (playMs / 2 + order * 20L).coerceIn(0L, 600_000L).toInt()
        }

        /** Re-plan the read-ahead window only after the playhead moved this many pieces. */
        fun replanStep(windowPieces: Int): Int = (windowPieces / 16).coerceAtLeast(1)
    }
}
