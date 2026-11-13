package com.gahmed.seedstream.data

import android.system.Os
import android.util.Log
import com.gahmed.seedstream.engine.TorrentEngine
import java.io.File

/**
 * Videos you didn't Keep live in a cache with a size limit; when it's over the limit the ones you
 * watched longest ago are deleted. Kept videos and anything currently in use are never touched.
 */
object Storage {

    private const val TAG = "Storage"

    /** Space really used on the phone (torrent files are "sparse": unfilled parts take no space). */
    fun diskUsage(f: File): Long {
        if (!f.exists()) return 0L
        if (f.isFile) {
            return try {
                Os.stat(f.absolutePath).st_blocks * 512L
            } catch (e: Exception) {
                f.length()
            }
        }
        return f.listFiles()?.sumOf { diskUsage(it) } ?: 0L
    }

    data class Usage(val totalBytes: Long, val keptBytes: Long)

    fun usage(engine: TorrentEngine, history: HistoryDb): Usage {
        val kept = history.keptKeys()
        var total = 0L
        var keptBytes = 0L
        for (dir in engine.torrentsDir.listFiles().orEmpty()) {
            val size = diskUsage(dir)
            total += size
            if (dir.name in kept) keptBytes += size
        }
        return Usage(total, keptBytes)
    }

    /** Deletes the oldest videos you didn't Keep until the cache fits [limitBytes]. Worker thread. */
    fun trim(engine: TorrentEngine, history: HistoryDb, limitBytes: Long) {
        try {
            val kept = history.keptKeys()
            val active = engine.activeKeys()
            val dirs = engine.torrentsDir.listFiles().orEmpty().filter { it.isDirectory }
            data class Item(val dir: File, val size: Long, val lastUsed: Long)
            val items = dirs.map { Item(it, diskUsage(it), history.lastWatched(it.name) ?: it.lastModified()) }
            var total = items.sumOf { it.size }
            if (total <= limitBytes) return
            for (item in items.filter { it.dir.name !in kept && it.dir.name !in active }.sortedBy { it.lastUsed }) {
                if (total <= limitBytes) break
                item.dir.deleteRecursively()
                engine.forgetResume(item.dir.name)
                history.clearComplete(item.dir.name)
                total -= item.size
            }
        } catch (e: Exception) {
            Log.w(TAG, "Cache clean-up failed", e)
        }
    }

    /** Deletes every video you didn't Keep that isn't in use. Worker thread. */
    fun deleteUnkept(engine: TorrentEngine, history: HistoryDb) = trim(engine, history, 0L)
}
