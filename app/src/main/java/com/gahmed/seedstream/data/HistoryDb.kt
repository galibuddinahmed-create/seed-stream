package com.gahmed.seedstream.data

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.gahmed.seedstream.util.MediaFiles
import com.gahmed.seedstream.util.WatchRules
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/** One video you've watched (a file inside a torrent). */
data class WatchEntry(
    val key: String,
    val fileIndex: Int,
    val title: String,
    val torrentName: String,
    /** Path of the file inside the torrent's folder. */
    val filePath: String,
    val fileSize: Long,
    /** Magnet link or saved .torrent path, to open it again. */
    val source: String,
    val positionMs: Long,
    val durationMs: Long,
    /** Time actually spent playing it (not paused or buffering), across every viewing. */
    val watchedMs: Long,
    val firstWatched: Long,
    val lastWatched: Long,
    val finished: Boolean,
    /** You chose to keep it on the phone for offline viewing. */
    val kept: Boolean,
    /** The whole file is downloaded. */
    val complete: Boolean,
) {
    val remainingMs: Long get() = (durationMs - positionMs).coerceAtLeast(0L)
    val progress: Float get() = if (durationMs > 0) (positionMs.toFloat() / durationMs).coerceIn(0f, 1f) else 0f
}

data class WatchStats(val todayMs: Long, val weekMs: Long, val allMs: Long)

/** Watch history, resume positions and time watched, in a small database on the phone. */
class HistoryDb(context: Context) : SQLiteOpenHelper(context, "history.db", null, 2) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE history(
                hash TEXT NOT NULL,
                file_index INTEGER NOT NULL,
                title TEXT NOT NULL,
                torrent_name TEXT NOT NULL DEFAULT '',
                file_path TEXT NOT NULL DEFAULT '',
                file_size INTEGER NOT NULL DEFAULT 0,
                source TEXT NOT NULL DEFAULT '',
                position_ms INTEGER NOT NULL DEFAULT 0,
                duration_ms INTEGER NOT NULL DEFAULT 0,
                watched_ms INTEGER NOT NULL DEFAULT 0,
                first_watched INTEGER NOT NULL DEFAULT 0,
                last_watched INTEGER NOT NULL DEFAULT 0,
                finished INTEGER NOT NULL DEFAULT 0,
                kept INTEGER NOT NULL DEFAULT 0,
                complete INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY(hash, file_index)
            )
            """.trimIndent()
        )
        db.execSQL("CREATE TABLE watch_days(day TEXT PRIMARY KEY, ms INTEGER NOT NULL)")
        createCloudDownloads(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) createCloudDownloads(db)
    }

    private fun createCloudDownloads(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS cloud_downloads(download_id INTEGER PRIMARY KEY, hash TEXT NOT NULL, file_index INTEGER NOT NULL)"
        )
    }

    // ---------------------------------------------------------------- one row per video

    /** The row for this video, found by its path and size (however it was first played). */
    fun findByFile(key: String, path: String, size: Long): WatchEntry? {
        val rows = forTorrent(key)
        return rows.firstOrNull { it.filePath == path }
            ?: rows.firstOrNull { it.fileSize == size && MediaFiles.samePath(it.filePath, path) }
    }

    /**
     * Peer playback numbers files the way the torrent does. If this video was first watched from
     * the cloud (cloud-only number), move its row to the torrent's number. Returns [engineIndex].
     */
    fun resolveEngineIndex(key: String, engineIndex: Int, path: String, size: Long): Int {
        if (get(key, engineIndex) != null) return engineIndex
        val other = findByFile(key, path, size) ?: return engineIndex
        if (other.fileIndex != engineIndex) {
            val db = writableDatabase
            db.execSQL(
                "UPDATE history SET file_index=? WHERE $WHERE",
                arrayOf<Any>(engineIndex, key, other.fileIndex),
            )
            db.execSQL(
                "UPDATE cloud_downloads SET file_index=? WHERE hash=? AND file_index=?",
                arrayOf<Any>(engineIndex, key, other.fileIndex),
            )
        }
        return engineIndex
    }

    // ---------------------------------------------------------------- cloud Keep downloads

    fun addCloudDownload(downloadId: Long, key: String, fileIndex: Int) {
        writableDatabase.execSQL(
            "INSERT OR REPLACE INTO cloud_downloads(download_id, hash, file_index) VALUES(?, ?, ?)",
            arrayOf<Any>(downloadId, key, fileIndex),
        )
    }

    fun cloudDownloadFor(key: String, fileIndex: Int): Long? =
        readableDatabase.rawQuery(
            "SELECT download_id FROM cloud_downloads WHERE hash=? AND file_index=?",
            arrayOf(key, fileIndex.toString()),
        ).use { c -> if (c.moveToFirst()) c.getLong(0) else null }

    fun cloudDownloads(): List<Triple<Long, String, Int>> =
        readableDatabase.rawQuery("SELECT download_id, hash, file_index FROM cloud_downloads", null).use { c ->
            val list = ArrayList<Triple<Long, String, Int>>()
            while (c.moveToNext()) list.add(Triple(c.getLong(0), c.getString(1), c.getInt(2)))
            list
        }

    fun removeCloudDownload(downloadId: Long) {
        writableDatabase.execSQL("DELETE FROM cloud_downloads WHERE download_id=?", arrayOf<Any>(downloadId))
    }

    /** Records that you opened this video (creates it the first time). */
    fun touch(
        key: String, fileIndex: Int, title: String, torrentName: String,
        filePath: String, fileSize: Long, source: String,
    ) {
        val now = System.currentTimeMillis()
        val db = writableDatabase
        val values = ContentValues().apply {
            put("title", title)
            put("torrent_name", torrentName)
            put("file_path", filePath)
            put("file_size", fileSize)
            if (source.isNotBlank()) put("source", source)
            put("last_watched", now)
        }
        val updated = db.update("history", values, WHERE, arrayOf(key, fileIndex.toString()))
        if (updated == 0) {
            values.put("hash", key)
            values.put("file_index", fileIndex)
            values.put("first_watched", now)
            if (!values.containsKey("source")) values.put("source", source)
            db.insert("history", null, values)
        }
    }

    /** Saves where you are, and adds [watchedDeltaMs] of playing time to the totals. */
    fun savePosition(key: String, fileIndex: Int, positionMs: Long, durationMs: Long, watchedDeltaMs: Long) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            if (positionMs > 0 && durationMs > 0) {
                db.execSQL(
                    "UPDATE history SET position_ms=?, duration_ms=?, finished=?, watched_ms=watched_ms+?, last_watched=? WHERE $WHERE",
                    arrayOf<Any>(
                        positionMs, durationMs, if (WatchRules.isFinished(positionMs, durationMs)) 1 else 0,
                        watchedDeltaMs.coerceAtLeast(0L), System.currentTimeMillis(), key, fileIndex,
                    ),
                )
            } else if (watchedDeltaMs > 0) {
                db.execSQL(
                    "UPDATE history SET watched_ms=watched_ms+? WHERE $WHERE",
                    arrayOf<Any>(watchedDeltaMs, key, fileIndex),
                )
            }
            if (watchedDeltaMs > 0) addToDay(db, watchedDeltaMs)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun addToDay(db: SQLiteDatabase, ms: Long) {
        val day = dayKey(System.currentTimeMillis())
        db.execSQL("INSERT OR IGNORE INTO watch_days(day, ms) VALUES(?, 0)", arrayOf<Any>(day))
        db.execSQL("UPDATE watch_days SET ms = ms + ? WHERE day = ?", arrayOf<Any>(ms, day))
    }

    /** The video played to the end. */
    fun markFinished(key: String, fileIndex: Int) {
        writableDatabase.execSQL(
            "UPDATE history SET finished=1, position_ms=CASE WHEN duration_ms>0 THEN duration_ms ELSE position_ms END, last_watched=? WHERE $WHERE",
            arrayOf<Any>(System.currentTimeMillis(), key, fileIndex),
        )
    }

    /** "Mark as watched" / "Mark as not watched". */
    fun setWatched(key: String, fileIndex: Int, watched: Boolean) {
        writableDatabase.execSQL(
            if (watched) "UPDATE history SET finished=1, position_ms=duration_ms, last_watched=? WHERE $WHERE"
            else "UPDATE history SET finished=0, position_ms=0, last_watched=? WHERE $WHERE",
            arrayOf<Any>(System.currentTimeMillis(), key, fileIndex),
        )
    }

    /** "Start over" on a video: back to the beginning. */
    fun restart(key: String, fileIndex: Int) {
        writableDatabase.execSQL(
            "UPDATE history SET position_ms=0, finished=0 WHERE $WHERE",
            arrayOf<Any>(key, fileIndex),
        )
    }

    fun setKept(key: String, fileIndex: Int, kept: Boolean) {
        writableDatabase.execSQL(
            "UPDATE history SET kept=? WHERE $WHERE",
            arrayOf<Any>(if (kept) 1 else 0, key, fileIndex),
        )
    }

    fun setComplete(key: String, fileIndex: Int) {
        writableDatabase.execSQL("UPDATE history SET complete=1 WHERE $WHERE", arrayOf<Any>(key, fileIndex))
    }

    /** This one video was deleted from the phone. */
    fun clearDownload(key: String, fileIndex: Int) {
        writableDatabase.execSQL("UPDATE history SET complete=0, kept=0 WHERE $WHERE", arrayOf<Any>(key, fileIndex))
    }

    /** The torrent's files were deleted. */
    fun clearComplete(key: String) {
        writableDatabase.execSQL("UPDATE history SET complete=0, kept=0 WHERE hash=?", arrayOf<Any>(key))
    }

    fun get(key: String, fileIndex: Int): WatchEntry? =
        query("SELECT * FROM history WHERE $WHERE", key, fileIndex.toString()).firstOrNull()

    fun forTorrent(key: String): List<WatchEntry> =
        query("SELECT * FROM history WHERE hash=?", key)

    /** Started but not finished, most recent first. */
    fun continueWatching(limit: Int = 20): List<WatchEntry> =
        query("SELECT * FROM history WHERE finished=0 AND position_ms>=30000 ORDER BY last_watched DESC LIMIT $limit")

    /** Every row, for working out what's watched across the whole library. */
    fun everything(): List<WatchEntry> = query("SELECT * FROM history")

    fun all(limit: Int = 300): List<WatchEntry> =
        query("SELECT * FROM history ORDER BY last_watched DESC LIMIT $limit")

    /** Files of this torrent that the phone's own torrent engine should finish for Keep. */
    fun peerKeptUnfinished(key: String): List<WatchEntry> = query("$PEER_KEPT AND hash=?", key)

    /** Peer-downloaded kept files that haven't finished: (key, source), one per torrent. Cloud ones are separate. */
    fun keptUnfinishedSources(): List<Pair<String, String>> =
        query("$PEER_KEPT AND source<>''")
            .distinctBy { it.key }
            .map { it.key to it.source }

    fun keptKeys(): Set<String> = query("SELECT * FROM history WHERE kept=1").map { it.key }.toSet()

    fun lastWatched(key: String): Long? {
        readableDatabase.rawQuery("SELECT MAX(last_watched) FROM history WHERE hash=?", arrayOf(key)).use { c ->
            return if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else null
        }
    }

    fun remove(key: String, fileIndex: Int) {
        writableDatabase.delete("history", WHERE, arrayOf(key, fileIndex.toString()))
    }

    fun clearAll() {
        val db = writableDatabase
        db.delete("history", null, null)
        db.delete("watch_days", null, null)
        db.delete("cloud_downloads", null, null)
    }

    /** Time watched today, in the last 7 days, and ever. */
    fun stats(): WatchStats {
        val now = System.currentTimeMillis()
        val today = dayKey(now)
        val weekStart = Calendar.getInstance().apply {
            timeInMillis = now
            add(Calendar.DAY_OF_YEAR, -6)
        }.timeInMillis
        val db = readableDatabase
        fun sum(sql: String, vararg args: String): Long =
            db.rawQuery(sql, args).use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else 0L }
        return WatchStats(
            todayMs = sum("SELECT SUM(ms) FROM watch_days WHERE day=?", today),
            weekMs = sum("SELECT SUM(ms) FROM watch_days WHERE day>=?", dayKey(weekStart)),
            allMs = sum("SELECT SUM(ms) FROM watch_days"),
        )
    }

    private fun query(sql: String, vararg args: String): List<WatchEntry> {
        readableDatabase.rawQuery(sql, args).use { c ->
            val list = ArrayList<WatchEntry>(c.count)
            while (c.moveToNext()) list.add(read(c))
            return list
        }
    }

    private fun read(c: Cursor): WatchEntry {
        fun s(name: String) = c.getString(c.getColumnIndexOrThrow(name)) ?: ""
        fun l(name: String) = c.getLong(c.getColumnIndexOrThrow(name))
        return WatchEntry(
            key = s("hash"),
            fileIndex = l("file_index").toInt(),
            title = s("title"),
            torrentName = s("torrent_name"),
            filePath = s("file_path"),
            fileSize = l("file_size"),
            source = s("source"),
            positionMs = l("position_ms"),
            durationMs = l("duration_ms"),
            watchedMs = l("watched_ms"),
            firstWatched = l("first_watched"),
            lastWatched = l("last_watched"),
            finished = l("finished") != 0L,
            kept = l("kept") != 0L,
            complete = l("complete") != 0L,
        )
    }

    companion object {
        private const val WHERE = "hash=? AND file_index=?"

        /** Videos first watched from the cloud get numbers from here up (TorBox file id + this). */
        const val CLOUD_INDEX_BASE = 1_000_000

        fun isCloudIndex(index: Int) = index >= CLOUD_INDEX_BASE

        /**
         * Kept files for the torrent engine. A file the download manager is fetching from TorBox
         * mustn't be here as well, or both would write into the same file.
         */
        private const val PEER_KEPT = "SELECT * FROM history WHERE kept=1 AND complete=0 " +
            "AND file_index<$CLOUD_INDEX_BASE AND NOT EXISTS (SELECT 1 FROM cloud_downloads d " +
            "WHERE d.hash=history.hash AND d.file_index=history.file_index)"

        fun dayKey(timeMs: Long): String = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(timeMs))
    }
}
