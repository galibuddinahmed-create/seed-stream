package com.gahmed.seedstream.cloud

import com.gahmed.seedstream.data.HistoryDb
import com.gahmed.seedstream.util.MediaFiles

/** Turning a TorBox download's file list into videos, subtitles and episode order. Pure Kotlin. */
object CloudFiles {

    /** Videos in playing order (Episode 2 before Episode 10). */
    fun videos(item: TbItem): List<TbFile> =
        item.files.filter { MediaFiles.isVideo(it.name) }
            .sortedWith { a, b -> MediaFiles.naturalCompare(a.name, b.name) }

    /** Subtitle files that belong to [video] (same folder, or this episode's name in big packs). */
    fun subtitlesFor(video: TbFile, item: TbItem): List<TbFile> {
        val ids = MediaFiles.matchingSubtitles(video.name, item.files.map { it.id to it.name }).toSet()
        return item.files.filter { it.id in ids }
    }

    fun next(video: TbFile, item: TbItem): TbFile? {
        val list = videos(item)
        val here = list.indexOfFirst { it.id == video.id }
        return if (here >= 0) list.getOrNull(here + 1) else null
    }

    /** History number for a video played from the cloud: its existing row, else a cloud-only number. */
    fun historyIndex(existingIndex: Int?, fileId: Int): Int = existingIndex ?: (HistoryDb.CLOUD_INDEX_BASE + fileId)

    /** Finds the TorBox file for a history row: by its cloud number, else by path and size. */
    fun fileFor(item: TbItem, historyIndex: Int, path: String?, size: Long?): TbFile? {
        if (historyIndex >= HistoryDb.CLOUD_INDEX_BASE) {
            item.files.firstOrNull { it.id == historyIndex - HistoryDb.CLOUD_INDEX_BASE }?.let { return it }
        }
        if (path.isNullOrBlank()) return null
        val sameSize = item.files.filter { size == null || it.size == size }
        return sameSize.firstOrNull { MediaFiles.samePath(it.name, path) }
            ?: sameSize.singleOrNull { it.shortName == path.substringAfterLast('/') }
    }
}
