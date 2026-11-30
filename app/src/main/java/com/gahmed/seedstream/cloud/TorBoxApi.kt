package com.gahmed.seedstream.cloud

import android.util.Log
import com.gahmed.seedstream.Endpoints
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** A problem TorBox reported. [detail] is TorBox's own message, written to be shown to people. */
class TorBoxException(val code: String, val detail: String, val httpStatus: Int = 0) : Exception(detail) {
    val isBadKey: Boolean get() = code == "BAD_TOKEN" || code == "NO_AUTH"
}

/** One file inside a TorBox download. [name] is its path inside the torrent. */
data class TbFile(val id: Int, val name: String, val shortName: String, val size: Long)

/** A torrent on your TorBox account. */
data class TbItem(
    val id: Int,
    val hash: String,
    val name: String,
    val size: Long,
    val finished: Boolean,
    val present: Boolean,
    val progress: Double,
    val speed: Long,
    val etaSeconds: Long,
    val seeds: Int,
    val state: String,
    val files: List<TbFile>,
    val airlocked: Boolean = false,
    val expiresAt: String? = null,
    val createdAt: String = "",
    val otherHashes: List<String> = emptyList(),
    val active: Boolean = true,
    /** Seed Stream Server only: the file list is known, so it can play while it downloads. */
    val streamable: Boolean = false,
) {
    /** Can be played now: ready, or (on your PC) still downloading but with its files known. */
    val playable: Boolean get() = ready || (streamable && !gone)

    fun hasHash(wanted: String): Boolean =
        hash.equals(wanted, ignoreCase = true) || otherHashes.any { it.equals(wanted, ignoreCase = true) }

    /** TorBox no longer has the files (they expired, went missing, or the download failed). */
    val gone: Boolean
        get() = !ready && (
            // Finished, not present, but still active = being moved into storage, so not gone.
            (finished && !active) || listOf("expired", "missing", "failed").any { state.contains(it, ignoreCase = true) }
            )

    /** Still being fetched by TorBox. */
    val fetching: Boolean get() = !ready && !gone

    /** For the phone's copy of the library; reads back with [TorBoxApi.parseItem]. */
    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("hash", hash).put("name", name).put("size", size)
        .put("download_finished", finished).put("download_present", present)
        .put("progress", progress).put("download_speed", speed).put("eta", etaSeconds)
        .put("seeds", seeds).put("download_state", state).put("airlocked", airlocked)
        .put("expires_at", expiresAt ?: JSONObject.NULL).put("created_at", createdAt)
        .put("alternative_hashes", JSONArray(otherHashes)).put("active", active).put("streamable", streamable)
        .put("files", JSONArray().also { array ->
            for (f in files) {
                array.put(JSONObject().put("id", f.id).put("name", f.name).put("short_name", f.shortName).put("size", f.size))
            }
        })

    /** TorBox's rule: ready when it's finished AND the files are on its servers. */
    val ready: Boolean get() = finished && present
    val stalled: Boolean get() = state.contains("stalled", ignoreCase = true)
}

data class TbUser(val plan: Int, val expiresAt: String?) {
    val planName: String get() = TorBoxApi.planName(plan)
}

/**
 * The few TorBox calls Seed Stream needs (https://api-docs.torbox.app). Blocking: call from a
 * background thread. The API key is never logged, and neither are links (they contain the key).
 */
class TorBoxApi(
    private val key: String,
    private val base: String = Endpoints.torBox,
    /** Who's being talked to, for messages: "TorBox", or "your PC" for Seed Stream Server. */
    private val service: String = "TorBox",
) {

    fun me(): TbUser {
        val d = call("GET", "/user/me") as? JSONObject ?: throw unexpected()
        return TbUser(d.optInt("plan", 0), d.stringOrNull("premium_expires_at"))
    }

    /** True when TorBox already has this torrent and it can play straight away. */
    fun isCached(hash: String): Boolean =
        parseIsCached(call("GET", "/torrents/checkcached?hash=${enc(hash)}&format=list&list_files=false"), hash)

    /**
     * Everything on the account. TorBox caches this list for 10 minutes, so this always asks for
     * fresh data, and callers use it sparingly (see LibraryStore).
     */
    fun list(): List<TbItem> {
        val all = ArrayList<TbItem>()
        var offset = 0
        while (true) {
            val data = try {
                call("GET", "/torrents/mylist?bypass_cache=true&offset=$offset&limit=$PAGE")
            } catch (e: TorBoxException) {
                if (e.code == "ITEM_NOT_FOUND") return all
                throw e
            }
            if (data == null) return all
            val page = data as? JSONArray ?: throw unexpected()
            for (i in 0 until page.length()) page.optJSONObject(i)?.let { all.add(parseItem(it)) }
            if (page.length() < PAGE) return all
            offset += PAGE
        }
    }

    /** The torrent if it's already on your account (adding it again would use up a download). */
    fun findByHash(hash: String): TbItem? = list().firstOrNull { it.hasHash(hash) }

    /** Seed Stream Server only (the app never deletes from TorBox): removes a torrent and its files from the PC. */
    fun deleteFromPc(torrentId: Int) {
        val body = JSONObject().put("torrent_id", torrentId).put("operation", "delete").toString()
        call("POST", "/torrents/controltorrent", body.toByteArray(Charsets.UTF_8), "application/json")
    }

    /** Puts a torrent in AirLock: TorBox's permanent storage (paid plans). */
    fun airlock(torrentId: Int) {
        // Only the fields sent are changed, so the name and tags are left out on purpose.
        val body = JSONObject().put("torrent_id", torrentId).put("airlocked", true).toString()
        call("PUT", "/torrents/edittorrent", body.toByteArray(Charsets.UTF_8), "application/json")
    }

    /** Adds a magnet link or saved .torrent file to your account and returns its TorBox id. */
    fun create(source: String, hash: String, onlyIfCached: Boolean): Int {
        val fields = mutableListOf("allow_zip" to "false")
        if (onlyIfCached) fields.add("add_only_if_cached" to "true")
        var file: Triple<String, String, ByteArray>? = null
        if (source.trim().startsWith("magnet:", ignoreCase = true)) {
            fields.add("magnet" to source.trim())
        } else {
            val f = File(source)
            file = Triple("file", f.name, f.readBytes())
        }
        val boundary = "SeedStream${System.nanoTime()}"
        val body = multipart(boundary, fields, file)
        val data = try {
            call("POST", "/torrents/createtorrent", body, "multipart/form-data; boundary=$boundary")
        } catch (e: TorBoxException) {
            if (e.code == "DUPLICATE_ITEM") return findByHash(hash)?.id ?: throw e
            throw e
        }
        val added = data as? JSONObject ?: throw unexpected()
        val id = added.optInt("torrent_id", -1)
        if (id < 0 && !added.isNull("queued_id")) {
            throw TorBoxException(
                QUEUED,
                "TorBox put it in your queue, because all your plan's downloads are busy. It appears in your library once it starts.",
            )
        }
        if (id < 0) throw unexpected()
        return id
    }

    /** Current state of one torrent on your account, with its files. */
    fun item(id: Int, fresh: Boolean = true): TbItem {
        val d = call("GET", "/torrents/mylist?id=$id" + if (fresh) "&bypass_cache=true" else "")
        return parseItem(d as? JSONObject ?: throw unexpected())
    }

    /** A temporary link for playing one file now (start within about 3 hours). */
    fun link(torrentId: Int, fileId: Int): String {
        val d = call("GET", "/torrents/requestdl?token=${enc(key)}&torrent_id=$torrentId&file_id=$fileId", auth = false)
        return (d as? String)?.takeIf { it.startsWith("http") } ?: throw unexpected()
    }

    /** A link that keeps working (it redirects to a fresh one each time), for downloads that may restart. */
    fun permalink(torrentId: Int, fileId: Int): String =
        "$base/torrents/requestdl?token=${enc(key)}&torrent_id=$torrentId&file_id=$fileId&redirect=true"

    // ---------------------------------------------------------------- HTTP

    private fun call(
        method: String,
        path: String,
        body: ByteArray? = null,
        contentType: String? = null,
        auth: Boolean = true,
    ): Any? {
        // TorBox's own retry advice: server-side failures up to 3 times, waiting 2 s, 5 s, 15 s.
        val waits = longArrayOf(2_000, 5_000, 15_000)
        var attempt = 0
        var droppedOnce = false
        while (true) {
            try {
                return once(method, path, body, contentType, auth)
            } catch (e: TorBoxException) {
                if (e.code == "NETWORK" && !droppedOnce) {
                    droppedOnce = true
                    Thread.sleep(1_000)
                    continue
                }
                val retryable = e.httpStatus == 500 || e.code.endsWith("_ERROR")
                if (!retryable || attempt >= waits.size) throw e
                Thread.sleep(waits[attempt++])
            }
        }
    }

    private fun once(method: String, path: String, body: ByteArray?, contentType: String?, auth: Boolean): Any? {
        val conn = try {
            URL(base + path).openConnection() as HttpURLConnection
        } catch (e: IOException) {
            throw networkProblem()
        }
        try {
            conn.requestMethod = method
            conn.connectTimeout = 10_000
            conn.readTimeout = 30_000
            conn.instanceFollowRedirects = false
            conn.setRequestProperty("User-Agent", "SeedStream/1.0")
            conn.setRequestProperty("Accept", "application/json")
            if (auth) conn.setRequestProperty("Authorization", "Bearer $key")
            if (body != null) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", contentType)
                conn.setFixedLengthStreamingMode(body.size)
                conn.outputStream.use { it.write(body) }
            }
            val status = conn.responseCode
            val stream = if (status >= 400) conn.errorStream else conn.inputStream
            val text = stream?.bufferedReader()?.use { it.readText() } ?: ""
            return parseEnvelope(status, text)
        } catch (e: IOException) {
            val why = (e.message ?: "").replace(Regex("token=[^&\\s]*"), "token=…").take(160)
            Log.w("TorBoxApi", "$method ${path.substringBefore('?')}: ${e.javaClass.simpleName}: $why")
            throw networkProblem()
        } catch (e: IllegalArgumentException) {
            // A key with a line break in it. Not rethrown: the original message contains the key.
            throw TorBoxException("BAD_TOKEN", "That key has characters keys don't have.")
        } finally {
            conn.disconnect()
        }
    }

    private fun networkProblem() = TorBoxException(
        "NETWORK",
        if (service == "TorBox") "Couldn't reach TorBox. Check your internet connection and try again."
        else "Couldn't reach your PC. Check it's on and awake, and that your phone is on the same Wi-Fi.",
    )

    private fun unexpected() =
        TorBoxException("UNEXPECTED", "$service sent an answer Seed Stream didn't understand. Try again later.")

    companion object {
        /** Not a failure: added, but waiting for a free download slot. */
        const val QUEUED = "QUEUED"

        private const val PAGE = 1000


        fun planName(plan: Int): String = when (plan) {
            0 -> "Free"
            1 -> "Essential"
            2 -> "Pro"
            3 -> "Standard"
            else -> "Plan $plan"
        }

        private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

        private fun JSONObject.stringOrNull(name: String): String? =
            if (isNull(name)) null else optString(name).takeIf { it.isNotBlank() }

        /** Unwraps TorBox's {success, error, detail, data} answer, or throws its error. */
        fun parseEnvelope(status: Int, text: String): Any? {
            val o = try {
                JSONTokener(text).nextValue() as? JSONObject
            } catch (e: JSONException) {
                null
            } ?: throw if (status == 429) {
                TorBoxException("RATE_LIMITED", "TorBox is busy right now. Try again in a minute.", status)
            } else {
                TorBoxException("SERVER_DOWN", "TorBox isn't responding right now (error $status). Try again later.", status)
            }
            val error = o.stringOrNull("error")
            val success = o.optBoolean("success", error == null && status < 400)
            if (!success || error != null) {
                val detail = if (o.isNull("detail")) null else o.opt("detail")?.toString()?.takeIf { it.isNotBlank() }
                throw TorBoxException(error ?: "HTTP_$status", detail ?: "TorBox error ${error ?: status}", status)
            }
            return if (o.isNull("data")) null else o.get("data")
        }

        /** checkcached only lists hashes it has: anything missing isn't cached. */
        fun parseIsCached(data: Any?, hash: String): Boolean = when (data) {
            is JSONArray -> (0 until data.length()).any {
                data.optJSONObject(it)?.optString("hash")?.equals(hash, ignoreCase = true) == true
            }
            is JSONObject -> data.keys().asSequence().any { it.equals(hash, ignoreCase = true) } ||
                data.optString("hash").equals(hash, ignoreCase = true)
            else -> false
        }

        fun parseItem(o: JSONObject): TbItem {
            val files = ArrayList<TbFile>()
            val arr = o.optJSONArray("files")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val f = arr.optJSONObject(i) ?: continue
                    val name = f.optString("name")
                    val short = f.stringOrNull("short_name") ?: name.substringAfterLast('/')
                    files.add(TbFile(f.optInt("id"), name, short, f.optLong("size")))
                }
            }
            val progress = o.optDouble("progress", 0.0).let { if (it.isNaN()) 0.0 else it }
            return TbItem(
                id = o.optInt("id"),
                hash = o.optString("hash"),
                name = o.stringOrNull("name") ?: "",
                size = o.optLong("size"),
                finished = o.optBoolean("download_finished"),
                present = o.optBoolean("download_present"),
                progress = progress,
                speed = o.optLong("download_speed"),
                etaSeconds = o.optLong("eta"),
                seeds = o.optInt("seeds"),
                state = o.stringOrNull("download_state") ?: "",
                files = files,
                airlocked = o.optBoolean("airlocked") || o.optInt("airlocked") == 1,
                expiresAt = o.stringOrNull("expires_at"),
                createdAt = o.stringOrNull("created_at") ?: "",
                otherHashes = o.optJSONArray("alternative_hashes")
                    ?.let { hashes -> (0 until hashes.length()).map { hashes.optString(it) } }.orEmpty(),
                active = o.optBoolean("active", true),
                streamable = o.optBoolean("streamable"),
            )
        }

        /** A multipart/form-data body (TorBox's create call takes form data, not JSON). */
        fun multipart(boundary: String, fields: List<Pair<String, String>>, file: Triple<String, String, ByteArray>?): ByteArray {
            val out = ByteArrayOutputStream()
            fun line(s: String) = out.write((s + "\r\n").toByteArray(Charsets.UTF_8))
            for ((name, value) in fields) {
                line("--$boundary")
                line("Content-Disposition: form-data; name=\"$name\"")
                line("")
                line(value)
            }
            if (file != null) {
                line("--$boundary")
                line("Content-Disposition: form-data; name=\"${file.first}\"; filename=\"${file.second.replace("\"", "")}\"")
                line("Content-Type: application/x-bittorrent")
                line("")
                out.write(file.third)
                line("")
            }
            line("--$boundary--")
            return out.toByteArray()
        }
    }
}
