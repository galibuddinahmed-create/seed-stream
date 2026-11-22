package com.gahmed.seedstream.library

import com.gahmed.seedstream.Endpoints
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

data class GuideShow(
    val id: Int,
    val name: String,
    /** The show's TVmaze page, linked as the credit its licence (CC BY-SA) asks for. */
    val url: String,
    val year: Int?,
    val genres: List<String>,
    val status: String,
    val network: String,
    val summary: String,
    val weight: Int,
    val poster: String?,
    val backdrop: String?,
)

data class GuideEpisode(
    val season: Int,
    val number: Int,
    val name: String,
    val summary: String,
    val airdate: String,
    val runtime: Int,
    val image: String?,
)

data class Guide(val show: GuideShow, val episodes: List<GuideEpisode>)

/**
 * TVmaze (https://www.tvmaze.com/api): series artwork and episode lists. Free, no key, CC BY-SA.
 * Only series names are sent, never the TorBox key or anything about the person. Blocking.
 */
class TvMaze {

    fun search(name: String): List<GuideShow> {
        val found = get("/search/shows?q=${URLEncoder.encode(name, "UTF-8")}") as? JSONArray ?: return emptyList()
        return (0 until found.length()).mapNotNull { n -> found.optJSONObject(n)?.optJSONObject("show")?.let(::parseShow) }
    }

    fun guide(id: Int): Guide {
        val show = parseShow(get("/shows/$id") as? JSONObject ?: throw IOException("No such show"))
        val episodes = parseEpisodes(get("/shows/$id/episodes") as? JSONArray ?: JSONArray())
        val backdrop = try {
            pickBackdrop(get("/shows/$id/images") as? JSONArray ?: JSONArray())
        } catch (e: IOException) {
            null // the wide picture is optional
        }
        return Guide(show.copy(backdrop = backdrop), episodes)
    }

    private fun get(path: String): Any? {
        repeat(4) { attempt ->
            val conn = URL(Endpoints.tvMaze + path).openConnection() as HttpURLConnection
            try {
                conn.connectTimeout = 10_000
                conn.readTimeout = 15_000
                conn.setRequestProperty("User-Agent", "SeedStream")
                when (val status = conn.responseCode) {
                    200 -> return JSONTokener(conn.inputStream.bufferedReader().use { it.readText() }).nextValue()
                    404 -> return null
                    // "simply retry the request after a small pause"
                    429 -> Thread.sleep(3_000L * (attempt + 1))
                    else -> throw IOException("TVmaze error $status")
                }
            } catch (e: JSONException) {
                throw IOException("TVmaze sent something unreadable", e)
            } finally {
                conn.disconnect()
            }
        }
        throw IOException("TVmaze is busy")
    }

    companion object {

        fun parseShow(o: JSONObject): GuideShow {
            val genres = o.optJSONArray("genres")
            val channel = o.optJSONObject("network") ?: o.optJSONObject("webChannel")
            return GuideShow(
                id = o.optInt("id"),
                name = text(o, "name"),
                url = text(o, "url"),
                year = text(o, "premiered").take(4).toIntOrNull(),
                genres = if (genres == null) emptyList() else (0 until genres.length()).map { genres.optString(it) },
                status = text(o, "status"),
                network = channel?.let { text(it, "name") } ?: "",
                summary = plain(text(o, "summary")),
                weight = o.optInt("weight"),
                poster = o.optJSONObject("image")?.let { text(it, "original").ifBlank { text(it, "medium") } }
                    ?.ifBlank { null },
                backdrop = null,
            )
        }

        fun parseEpisodes(array: JSONArray): List<GuideEpisode> = (0 until array.length()).mapNotNull { n ->
            val o = array.optJSONObject(n)
            if (o == null || o.isNull("season") || o.isNull("number")) null
            else GuideEpisode(
                season = o.optInt("season"),
                number = o.optInt("number"),
                name = text(o, "name"),
                summary = plain(text(o, "summary")),
                airdate = text(o, "airdate"),
                runtime = o.optInt("runtime"),
                image = o.optJSONObject("image")?.let { text(it, "medium") }?.ifBlank { null },
            )
        }

        fun pickBackdrop(images: JSONArray): String? {
            val wide = (0 until images.length()).mapNotNull { images.optJSONObject(it) }
                .filter { it.optString("type") == "background" }
            val chosen = wide.firstOrNull { it.optBoolean("main") } ?: wide.firstOrNull() ?: return null
            return chosen.optJSONObject("resolutions")?.optJSONObject("original")?.let { text(it, "url") }?.ifBlank { null }
        }

        private val endYear = Regex("^(.+) ((?:19|20)\\d\\d)$")
        private val endCountry = Regex("^(.+) (us|uk|au|nz|ca)$")

        /** The searches to try for a name from a file: as it is, then without a year on the end. */
        fun queries(name: String): List<String> {
            val withoutYear = Regex("^(.+?)[ (]+(?:19|20)\\d\\d\\)?$").find(name.trim())?.groupValues?.get(1)
            return listOfNotNull(name.trim(), withoutYear?.trim()).distinct()
        }

        /**
         * Only an exact name counts (give or take "The", a year or a country on the end): no
         * artwork is better than another show's. "Fix match" covers the rest.
         */
        fun choose(name: String, results: List<GuideShow>): GuideShow? {
            fun simple(s: String) = EpisodeParser.normalise(s).removePrefix("the ")
            val wanted = simple(name)
            fun most(list: List<GuideShow>) = list.maxByOrNull { it.weight }

            most(results.filter { simple(it.name) == wanted })?.let { return it }

            endYear.find(wanted)?.let { m ->
                val (base, year) = m.destructured
                return most(results.filter { it.year == year.toInt() && simple(it.name) == base })
            }
            endCountry.find(wanted)?.let { m ->
                val base = m.groupValues[1]
                return most(results.filter { simple(it.name) == base })
            }
            return null
        }

        private fun text(o: JSONObject, name: String): String = if (o.isNull(name)) "" else o.optString(name)

        fun plain(html: String): String = html
            .replace(Regex("<[^>]*>"), "")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&apos;", "'")
            .replace("&nbsp;", " ")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&amp;", "&")
            .trim()
    }
}
