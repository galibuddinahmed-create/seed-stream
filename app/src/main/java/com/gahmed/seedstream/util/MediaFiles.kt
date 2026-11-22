package com.gahmed.seedstream.util

/** Recognising videos and subtitles inside a torrent, and making file names readable. Pure Kotlin. */
object MediaFiles {

    private val videoExtensions = setOf(
        "mkv", "mp4", "m4v", "avi", "mov", "wmv", "webm", "ts", "m2ts", "mts",
        "mpg", "mpeg", "flv", "3gp", "ogv", "vob", "divx",
    )
    private val subtitleExtensions = setOf("srt", "ass", "ssa", "vtt", "sub")

    fun extension(name: String): String {
        val base = name.substringAfterLast('/')
        val dot = base.lastIndexOf('.')
        return if (dot <= 0 || dot == base.length - 1) "" else base.substring(dot + 1).lowercase()
    }

    fun isVideo(name: String): Boolean {
        if (extension(name) !in videoExtensions) return false
        // Release groups often add a tiny "sample" clip next to the real film.
        return !Regex("(^|[/._ -])sample([/._ -]|$)", RegexOption.IGNORE_CASE).containsMatchIn(name.substringAfterLast('/'))
    }

    fun isSubtitle(name: String): Boolean = extension(name) in subtitleExtensions

    fun mimeType(name: String): String = when (extension(name)) {
        "mkv" -> "video/x-matroska"
        "mp4", "m4v" -> "video/mp4"
        "avi", "divx" -> "video/x-msvideo"
        "webm" -> "video/webm"
        "mov" -> "video/quicktime"
        "ts", "m2ts", "mts" -> "video/mp2t"
        "mpg", "mpeg", "vob" -> "video/mpeg"
        "wmv" -> "video/x-ms-wmv"
        "flv" -> "video/x-flv"
        "3gp" -> "video/3gpp"
        "ogv" -> "video/ogg"
        else -> "application/octet-stream"
    }

    private val junkTags = Regex(
        "\\b(2160p|1080p|1080i|720p|576p|480p|4k|uhd|x264|x265|h\\.?264|h\\.?265|hevc|avc|xvid|divx|" +
            "web-?dl|web-?rip|bluray|blu-ray|brrip|bdrip|bdremux|remux|hdtv|dvdrip|dvdscr|hdrip|" +
            "10bit|8bit|hdr10|hdr|dv|aac|ac3|dts|ddp?5\\.1|atmos|proper|repack|extended|unrated|imax)\\b",
        RegexOption.IGNORE_CASE,
    )

    /** The text up to the first quality / release tag. */
    fun cutAtTags(text: String): String = junkTags.find(text)?.let { text.substring(0, it.range.first) } ?: text

    /** A path from a torrent, made safe to use inside the app's folder (no "..", no empty parts). */
    fun safePath(path: String): String =
        path.split('/').filter { it.isNotBlank() && it != "." && it != ".." }.joinToString("/")

    /**
     * Whether two paths inside one torrent are the same file seen two ways: peers and TorBox can
     * differ in the torrent's top folder, and only in that.
     */
    fun samePath(a: String, b: String): Boolean {
        if (a == b || a.endsWith("/$b") || b.endsWith("/$a")) return true
        val pa = a.split('/')
        val pb = b.split('/')
        return pa.size > 1 && pa.size == pb.size && pa.drop(1) == pb.drop(1)
    }

    /** "Show.Name.S01E02.Pilot.720p.WEB-DL.x264-GRP.mkv" -> "Show Name S01E02 Pilot". */
    fun cleanTitle(fileName: String): String {
        val name = fileName.substringAfterLast('/')
        val base = if (extension(name).isNotEmpty()) name.substringBeforeLast('.') else name
        var s = base.replace(Regex("\\[[^\\]]*\\]"), " ")
            .replace('.', ' ')
            .replace('_', ' ')
        junkTags.find(s)?.let { s = s.substring(0, it.range.first) }
        s = s.replace(Regex("\\s+"), " ").trim().trimEnd('-', '(', '[', ' ').trim()
        return s.ifEmpty { base }
    }

    /** Compares "Episode 2" before "Episode 10", the way people expect. */
    val naturalOrder: Comparator<String> = Comparator { a, b -> naturalCompare(a, b) }

    fun naturalCompare(a: String, b: String): Int {
        var i = 0
        var j = 0
        while (i < a.length && j < b.length) {
            val ca = a[i]
            val cb = b[j]
            if (ca.isDigit() && cb.isDigit()) {
                var ei = i
                while (ei < a.length && a[ei].isDigit()) ei++
                var ej = j
                while (ej < b.length && b[ej].isDigit()) ej++
                val na = a.substring(i, ei).trimStart('0')
                val nb = b.substring(j, ej).trimStart('0')
                if (na.length != nb.length) return na.length - nb.length
                val c = na.compareTo(nb)
                if (c != 0) return c
                i = ei
                j = ej
            } else {
                val c = ca.lowercaseChar().compareTo(cb.lowercaseChar())
                if (c != 0) return c
                i++
                j++
            }
        }
        return (a.length - i) - (b.length - j)
    }

    /**
     * Picks the subtitle files that belong to [videoPath] out of everything in the torrent
     * ([files] = index to path). Same folder (or a sub-folder such as "Subs") counts; in big
     * season packs only files mentioning the episode's own name are kept.
     */
    fun matchingSubtitles(videoPath: String, files: List<Pair<Int, String>>, limit: Int = 40): List<Int> {
        val dir = videoPath.substringBeforeLast('/', "")
        val prefix = if (dir.isEmpty()) "" else "$dir/"
        val candidates = files.filter { (_, path) -> isSubtitle(path) && path.startsWith(prefix) }
        val tag = Regex("s(\\d{1,2})[ ._-]?e(\\d{1,3})", RegexOption.IGNORE_CASE)
        fun episodeOf(text: String): Pair<Int, Int>? =
            tag.find(text)?.let { it.groupValues[1].toInt() to it.groupValues[2].toInt() }

        val mine = episodeOf(videoPath.substringAfterLast('/'))
        if (candidates.size <= limit) {
            if (mine == null) return candidates.map { it.first }
            // In a season pack, leave out the other episodes' subtitles.
            return candidates
                .filter { (_, path) -> episodeOf(path.removePrefix(prefix)).let { it == null || it == mine } }
                .map { it.first }
        }
        val videoBase = videoPath.substringAfterLast('/').substringBeforeLast('.').lowercase()
        val episode = Regex("s\\d{1,2}e\\d{1,3}", RegexOption.IGNORE_CASE).find(videoBase)?.value?.lowercase()
        return candidates.filter { (_, path) ->
            val p = path.lowercase()
            p.contains(videoBase) || (episode != null && p.contains(episode))
        }.take(limit).map { it.first }
    }
}
