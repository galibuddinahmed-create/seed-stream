package com.gahmed.seedstream.library

import org.json.JSONArray
import org.json.JSONObject

/** Saving TV guides on the phone, so the library looks the same with no internet. */
object GuideCache {

    data class Saved(val guide: Guide, val savedAt: Long)

    fun write(saved: Saved): String {
        val s = saved.guide.show
        val show = JSONObject()
            .put("id", s.id).put("name", s.name).put("url", s.url)
            .put("year", s.year ?: JSONObject.NULL)
            .put("genres", JSONArray(s.genres))
            .put("status", s.status).put("network", s.network).put("summary", s.summary).put("weight", s.weight)
            .put("poster", s.poster ?: JSONObject.NULL)
            .put("backdrop", s.backdrop ?: JSONObject.NULL)
        val episodes = JSONArray()
        for (e in saved.guide.episodes) {
            episodes.put(
                JSONObject()
                    .put("season", e.season).put("number", e.number).put("name", e.name).put("summary", e.summary)
                    .put("airdate", e.airdate).put("runtime", e.runtime).put("image", e.image ?: JSONObject.NULL)
            )
        }
        return JSONObject().put("saved_at", saved.savedAt).put("show", show).put("episodes", episodes).toString()
    }

    fun read(text: String): Saved {
        val root = JSONObject(text)
        val s = root.getJSONObject("show")
        val genres = s.getJSONArray("genres")
        val show = GuideShow(
            id = s.getInt("id"),
            name = s.getString("name"),
            url = s.getString("url"),
            year = if (s.isNull("year")) null else s.getInt("year"),
            genres = (0 until genres.length()).map { genres.getString(it) },
            status = s.getString("status"),
            network = s.getString("network"),
            summary = s.getString("summary"),
            weight = s.getInt("weight"),
            poster = if (s.isNull("poster")) null else s.getString("poster"),
            backdrop = if (s.isNull("backdrop")) null else s.getString("backdrop"),
        )
        val list = root.getJSONArray("episodes")
        val episodes = (0 until list.length()).map { n ->
            val e = list.getJSONObject(n)
            GuideEpisode(
                season = e.getInt("season"),
                number = e.getInt("number"),
                name = e.getString("name"),
                summary = e.getString("summary"),
                airdate = e.getString("airdate"),
                runtime = e.getInt("runtime"),
                image = if (e.isNull("image")) null else e.getString("image"),
            )
        }
        return Saved(Guide(show, episodes), root.getLong("saved_at"))
    }
}
