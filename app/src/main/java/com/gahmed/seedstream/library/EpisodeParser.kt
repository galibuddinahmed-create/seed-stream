package com.gahmed.seedstream.library

import com.gahmed.seedstream.util.MediaFiles
import java.text.Normalizer

/** What a file's name says: which show, season and episode(s). */
data class ParsedEpisode(
    val show: String,
    val season: Int,
    val episode: Int,
    /** Same as [episode], except for double episodes such as S01E01E02. */
    val lastEpisode: Int,
    val title: String,
)

/** Reads show, season and episode numbers out of file and folder names. Pure Kotlin. */
object EpisodeParser {

    private val i = RegexOption.IGNORE_CASE

    /** S01E02, s1.e2, S01E01E02, S01E01-E02, S01E01-02, S2019E05 */
    private val seasonEpisode = Regex(
        "(?<![\\p{L}\\d])s((?:19|20)\\d\\d|\\d{1,2})[ -]*e(\\d{1,3})(?!\\d)" +
            "((?:[ -]*e\\d{1,3}(?!\\d))+|-\\d{1,3}(?![\\p{L}\\d]))?",
        i,
    )

    /** 1x02, but not 1920x1080 or 1x264 */
    private val crossed = Regex("(?<![\\p{L}\\d])(\\d{1,2})x(?!26[45])(\\d{2,3})(?![\\p{L}\\d])", i)

    /** Season 1 Episode 2 */
    private val spelledOut = Regex("(?<![\\p{L}\\d])season *(\\d{1,2})[ ,-]*(?:episode|ep) *(\\d{1,3})(?!\\d)", i)

    /** Episode 2, Ep 2, E02 (the season then comes from the folder) */
    private val episodeOnly = Regex("(?<![\\p{L}\\d])(?:episode ?|ep ?|e)(\\d{1,3})(?![\\p{L}\\d])", i)

    /** [Group] Show - 05 (1080p) */
    private val dashNumber = Regex(" - (\\d{1,3})(?:v\\d)?(?= *[\\[(]| *$| +(?:2160|1080|720|480)p)", i)

    /** 02 - Title, inside a season folder */
    private val leadingNumber = Regex("^(\\d{1,3})(?![\\p{L}\\d])")

    private val seasonName = Regex(
        "(?<![\\p{L}\\d])(?:season|series) *(\\d{1,2})(?!\\d)|(?<![\\p{L}\\d])s(\\d{1,2})(?![\\p{L}\\d])",
        i,
    )
    private val severalSeasons = Regex(
        "(?<![\\p{L}\\d])(?:seasons? *\\d{1,2} *(?:-|to|&) *(?:season *)?\\d{1,2}(?!\\d)|s\\d{1,2} *- *s\\d{1,2})",
        i,
    )
    private val specialsFolder = Regex("^specials?$", i)

    // Android's regex engine, unlike desktop Java's, rejects a bare } or ]: always escape them.
    /** Where a folder or torrent name stops being the show's name. */
    private val nameEnds = Regex(
        "(?<![\\p{L}\\d])(?:seasons? *\\d{1,2}(?!\\d)|s\\d{1,2}(?:e\\d{1,3})?(?![\\p{L}\\d])|series *\\d{1,2}(?!\\d)|" +
            "(?:the )?complete (?:series|seasons?|collection|pack)|complete *$)",
        i,
    )
    private val notAName = Regex(
        "^(?:seasons?|series|specials?|extras?|videos?|downloads?|complete|episodes?|tv|shows?)?[ \\d-]*$",
        i,
    )
    private val sitePrefix = Regex("^www\\.[^ ]+ *-+ *", i)
    private val leadingTags = Regex("^(?: *(?:\\[[^\\]]*\\]|\\{[^\\}]*\\}))+ *")

    /**
     * @param path the file's path inside the torrent.
     * @param severalVideos whether the torrent holds more than one video. Vague numbering such as
     *   "Episode 4" only counts then, so a single film with "Episode 4" in its title stays a film.
     * @return null when it doesn't look like an episode.
     */
    fun parse(path: String, torrentName: String, severalVideos: Boolean): ParsedEpisode? {
        val parts = path.split('/').filter { it.isNotBlank() }
        val file = parts.lastOrNull() ?: return null
        val base = if (MediaFiles.extension(file).isEmpty()) file else file.substringBeforeLast('.')
        val grouped = base.trimStart().startsWith("[")
        val name = spaced(withoutPrefixes(base))
        val folders = parts.dropLast(1).map(::spaced).asReversed() // nearest first
        val folderSeason = seasonFromFolders(folders)

        fun result(match: MatchResult, season: Int, first: Int, last: Int = first): ParsedEpisode? {
            val show = showBefore(name.substring(0, match.range.first))
                ?: showFromFolders(folders + spaced(withoutPrefixes(torrentName)))
                ?: return null
            val lastInRange = if (last in first..(first + 9)) last else first
            return ParsedEpisode(show, season, first, lastInRange, titleAfter(name.substring(match.range.last + 1)))
        }

        seasonEpisode.find(name)?.let { m ->
            val first = m.groupValues[2].toInt()
            val last = Regex("\\d+").findAll(m.groupValues[3]).lastOrNull()?.value?.toInt() ?: first
            return result(m, m.groupValues[1].toInt(), first, last)
        }
        (spelledOut.find(name) ?: crossed.find(name))?.let { m ->
            return result(m, m.groupValues[1].toInt(), m.groupValues[2].toInt())
        }

        val season = folderSeason ?: seasonIn(spaced(torrentName))
        if (severalVideos || season != null) {
            episodeOnly.find(name)?.let { return result(it, season ?: 1, it.groupValues[1].toInt()) }
        }
        if (severalVideos || grouped) {
            dashNumber.find(name)?.let {
                if (it.range.first > 0) return result(it, season ?: 1, it.groupValues[1].toInt())
            }
        }
        if (season != null && severalVideos) {
            leadingNumber.find(name)?.let { return result(it, season, it.groupValues[1].toInt()) }
        }
        return null
    }

    /** For comparing names: "Shows & Tales: Part-2" and "shows and tales part 2" are the same. */
    fun normalise(name: String): String =
        Normalizer.normalize(name, Normalizer.Form.NFD)
            .replace(Regex("\\p{Mn}+"), "")
            .lowercase()
            .replace("&", " and ")
            .replace(Regex("['’`]"), "")
            .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
            .trim()

    private fun withoutPrefixes(s: String) = s.trim().replace(sitePrefix, "").replace(leadingTags, "")

    private fun spaced(s: String) = s.replace(Regex("[._]"), " ").replace(Regex("\\s+"), " ").trim()

    private fun seasonIn(text: String): Int? {
        if (severalSeasons.containsMatchIn(text)) return null
        val m = seasonName.find(text) ?: return null
        return m.groupValues[1].ifEmpty { m.groupValues[2] }.toInt()
    }

    private fun seasonFromFolders(folders: List<String>): Int? {
        for (folder in folders) {
            if (specialsFolder.matches(folder)) return 0
            seasonIn(folder)?.let { return it }
        }
        return null
    }

    /**
     * The text in front of the episode number. Release tags hardly ever appear there, and words
     * such as "Proper" or "Extended" can be part of a real name, so nothing is cut at those.
     */
    private fun showBefore(text: String): String? {
        val cut = nameEnds.find(text)?.takeIf { it.range.first > 0 }?.let { text.substring(0, it.range.first) } ?: text
        val name = tidy(cut)
        if (name.isEmpty()) return null
        // A number alone can be a real show name here ("1923.S01E01"); "Season 1" can't.
        return if (notAName.matches(name) && !name.all { it.isDigit() }) null else name
    }

    private fun showFromFolders(candidates: List<String>): String? {
        for (candidate in candidates) {
            val plain = candidate.replace(leadingTags, "")
            val cut = nameEnds.find(plain)?.let { plain.substring(0, it.range.first) } ?: plain
            val name = tidy(MediaFiles.cutAtTags(cut))
            if (name.isNotEmpty() && !notAName.matches(name)) return name
        }
        return null
    }

    private fun tidy(s: String): String = s
        .replace(Regex("\\[[^\\]]*\\]"), " ")
        .replace(Regex("[()\\[\\]\\{\\}]"), " ")
        .replace(Regex("\\s+"), " ")
        .trim(' ', '-', '–', ':', ',', '~', '+')

    private fun titleAfter(text: String): String {
        val cut = MediaFiles.cutAtTags(text.replace(Regex("\\[[^\\]]*\\]"), " "))
        return tidy(cut.replace(Regex("\\([^)]*\\)?"), " "))
    }
}
