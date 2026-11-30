package com.gahmed.seedstream.library

import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.gahmed.seedstream.Prefs
import com.gahmed.seedstream.cloud.Account
import com.gahmed.seedstream.cloud.PcLink
import com.gahmed.seedstream.cloud.TbItem
import com.gahmed.seedstream.cloud.TorBoxApi
import com.gahmed.seedstream.cloud.TorBoxException
import com.gahmed.seedstream.util.MediaFiles
import com.gahmed.seedstream.util.Net
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors

/**
 * The library: what's on the TorBox account, organised into titles, with artwork and episode
 * guides. The account is the source of truth; the phone keeps a copy so the app opens instantly.
 *
 * Nothing here deletes or renames anything on the account. The only change it makes is AirLock:
 * for torrents added through the app (when that setting is on), or when asked on a title's page.
 */
class LibraryStore(private val context: Context, private val prefs: Prefs) {

    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private val guideWorker = Executors.newSingleThreadExecutor()
    private val tvMaze = TvMaze()

    private val dir = File(context.filesDir, "library").also { it.mkdirs() }
    private val itemsFile = File(dir, "items.json")
    private val matchesFile = File(dir, "matches.json")
    private val picturesFile = File(dir, "pictures.json")

    private class Match(val showId: Int, val at: Long, val chosen: Boolean)

    private val matches = ConcurrentHashMap<String, Match>() // name key -> show (id 0 = no match)
    private val guides = ConcurrentHashMap<Int, GuideCache.Saved>()
    private val pictures = ConcurrentHashMap<String, String>() // title key -> a picture chosen on the phone
    private val listeners = CopyOnWriteArraySet<() -> Unit>()
    private val notifyListeners = Runnable { for (listener in listeners) listener() }

    @Volatile var items: List<TbItem> = emptyList()
        private set

    @Volatile var titles: List<Title> = emptyList()
        private set

    /** False for the moment it takes to read the phone's copy at start-up. */
    @Volatile var loaded = false
        private set

    @Volatile var syncing = false
        private set

    /** Why the last refresh failed. */
    @Volatile var problem: String? = null
        private set

    @Volatile private var lastSync = 0L
    @Volatile private var lastGuideCheck = 0L

    init {
        onIo {
            try {
                load()
            } finally {
                rebuild()
                loaded = true
                changed()
            }
        }
    }

    fun listen(listener: () -> Unit) {
        listeners.add(listener)
    }

    fun unlisten(listener: () -> Unit) {
        listeners.remove(listener)
    }

    private fun changed() {
        main.removeCallbacks(notifyListeners)
        main.post(notifyListeners)
    }

    // An uncaught error on an executor would close the app.
    private fun onIo(work: () -> Unit) {
        io.execute {
            try {
                work()
            } catch (e: Exception) {
                Log.w(TAG, "Library work failed: ${e.javaClass.simpleName}")
            }
        }
    }

    // ---------------------------------------------------------------- looking things up

    fun title(key: String): Title? = titles.firstOrNull { key in it.keys }

    fun titlesIn(hash: String): List<Title> = titles.filter { t -> t.videos.any { it.item.hasHash(hash) } }

    fun video(hash: String, path: String, size: Long): Pair<Title, Video>? {
        for (title in titles) {
            for (video in title.videos) {
                if (video.hash == hash && video.file.size == size &&
                    MediaFiles.samePath(video.path, path)
                ) return title to video
            }
        }
        return null
    }

    fun guide(title: Title): Guide? {
        if (title.kind != Kind.SERIES || !prefs.artwork) return null
        val id = title.keys.firstNotNullOfOrNull { key -> matches[key]?.showId?.takeIf { it > 0 } } ?: return null
        return guides[id]?.guide
    }

    fun nameOf(title: Title): String = guide(title)?.show?.name ?: title.name

    fun poster(title: Title): String? = picture(title) ?: guide(title)?.show?.poster

    fun backdrop(title: Title): String? =
        picture(title) ?: guide(title)?.show?.let { it.backdrop ?: it.poster }

    private fun picture(title: Title): String? = title.keys.firstNotNullOfOrNull { pictures[it] }

    val fetching: List<TbItem> get() = items.filter { it.fetching }

    // ---------------------------------------------------------------- syncing with TorBox

    /** Refreshes from TorBox, at most every 2 minutes (every 30 s while it's fetching) unless [force]. */
    fun refresh(force: Boolean = false) {
        val key = prefs.cloudKey
        if (key.isBlank() || syncing) return
        if (!Net.allowed(context, prefs)) {
            if (force) {
                problem = "You're on mobile data and Wi-Fi only is on."
                changed()
            }
            return
        }
        // Only what's being fetched needs the faster pace: a queued torrent that never starts would
        // otherwise keep TorBox being asked every 25 s for good.
        val gap = if (fetching.isNotEmpty()) FAST_GAP_MS else NORMAL_GAP_MS
        if (!force && System.currentTimeMillis() - lastSync < gap) {
            updateGuides()
            return
        }
        syncing = true
        changed()
        onIo {
            try {
                val fresh = try {
                    Account.api(context).list()
                } catch (e: TorBoxException) {
                    // The PC may have a new address on the home network: look for it, by its id.
                    if (e.code != "NETWORK" || !Account.isPc(context) || !movedPcFound()) throw e
                    Account.api(context).list()
                }
                if (key == prefs.cloudKey) {
                    problem = null
                    setItems(fresh)
                    changed()
                    if (!Account.isPc(context)) airlockPending(Account.api(context))
                }
            } catch (e: TorBoxException) {
                val where = Account.Name(context)
                problem = when {
                    e.isBadKey && Account.isPc(context) -> "Your PC doesn't know this phone any more. Pair it again in Settings."
                    e.isBadKey -> "TorBox didn't accept your API key. Check it in Settings."
                    else -> "$where: ${e.detail}"
                }
            } finally {
                // If the key changed meanwhile, the new account still needs its first refresh.
                lastSync = if (key == prefs.cloudKey) System.currentTimeMillis() else 0L
                syncing = false
                changed()
                updateGuides(force)
            }
        }
    }

    /** Seed Stream Server answered at a new address (it changed on the home network). */
    private fun movedPcFound(): Boolean {
        val id = prefs.pcId
        if (id.isBlank()) return false
        val pc = try {
            PcLink.find(context).firstOrNull { it.id == id }
        } catch (e: Exception) {
            null
        } ?: return false
        if (pc.address == prefs.pcAddress) return false
        prefs.pcAddress = pc.address
        return true
    }

    /** A torrent was just added: show it at once, and on TorBox make it permanent when that setting is on. */
    fun added(item: TbItem, done: () -> Unit) {
        val key = prefs.cloudKey
        val torBox = !Account.isPc(context) // everything on the PC is kept anyway
        if (torBox && prefs.autoAirlock && item.hash.isNotBlank()) prefs.airlockPending += item.hash.lowercase()
        onIo {
            if (key == prefs.cloudKey) {
                setItems(listOf(item) + items.filter { it.id != item.id })
                changed()
            }
            main.post(done)
            updateGuides(force = true)
            if (torBox && key == prefs.cloudKey) airlockPending(Account.api(context))
        }
    }

    /** Added but still in TorBox's queue: make it permanent once it starts and finishes. */
    fun addedToQueue(hash: String) {
        if (prefs.autoAirlock && !Account.isPc(context)) prefs.airlockPending += hash.lowercase()
    }

    /** Your PC only: deletes a title's torrents, and their files, from the PC. [done] gets a message. */
    fun deleteFromPc(title: Title, done: (String) -> Unit) {
        val key = prefs.cloudKey
        onIo {
            var failure: String? = null
            val gone = HashSet<Int>()
            for (item in title.items) {
                try {
                    Account.api(context).deleteFromPc(item.id)
                    gone.add(item.id)
                } catch (e: TorBoxException) {
                    failure = e.detail
                    break
                }
            }
            if (gone.isNotEmpty() && key == prefs.cloudKey) {
                setItems(items.filter { it.id !in gone })
                changed()
            }
            main.post { done(failure?.let { "Couldn't delete it all: $it" } ?: "Deleted from your PC.") }
        }
    }

    /** Another key, or none: the old account's library mustn't show. */
    fun accountChanged() {
        prefs.airlockPending = emptySet()
        prefs.libraryNotice = ""
        lastSync = 0L
        problem = null
        onIo {
            setItems(emptyList())
            changed()
        }
    }

    private fun setItems(list: List<TbItem>) {
        items = list
        rebuild()
        try {
            save(itemsFile, JSONArray().also { array -> list.forEach { array.put(it.toJson()) } }.toString())
        } catch (e: IOException) {
            Log.w(TAG, "Couldn't save the library copy")
        }
    }

    @Synchronized
    private fun rebuild() {
        titles = Library.build(items) { key -> matches[key]?.showId?.takeIf { it > 0 } }
    }

    // ---------------------------------------------------------------- AirLock (permanent storage)

    private fun airlockPending(api: TorBoxApi) {
        for (hash in prefs.airlockPending) {
            val item = items.firstOrNull { it.hasHash(hash) } ?: continue
            if (item.airlocked) {
                prefs.airlockPending -= hash
                continue
            }
            if (!item.ready) continue
            try {
                api.airlock(item.id)
                prefs.airlockPending -= hash
                setItems(items.map { if (it.id == item.id) it.copy(airlocked = true) else it })
            } catch (e: TorBoxException) {
                // No internet or TorBox trouble: try again on the next refresh.
                if (isTemporary(e)) continue
                prefs.airlockPending -= hash
                prefs.libraryNotice = "“${item.name}” is in your library, but couldn't be saved permanently: " +
                    "${e.detail} TorBox removes files 30 days after they were last played."
            }
            changed()
        }
    }

    private fun isTemporary(e: TorBoxException) =
        e.code in setOf("NETWORK", "SERVER_DOWN", "RATE_LIMITED") || e.code.endsWith("_ERROR")

    /** "Save permanently" on a title's page. [done] gets a message for the person. */
    fun saveForever(title: Title, done: (String) -> Unit) {
        val key = prefs.cloudKey
        onIo {
            val api = Account.api(context)
            val todo = title.items.filter { it.ready && !it.airlocked }
            val saved = HashSet<Int>()
            var failure: String? = null
            for (item in todo) {
                try {
                    api.airlock(item.id)
                    saved.add(item.id)
                } catch (e: TorBoxException) {
                    failure = e.detail
                    break
                }
            }
            if (saved.isNotEmpty() && key == prefs.cloudKey) {
                setItems(items.map { if (it.id in saved) it.copy(airlocked = true) else it })
                changed()
            }
            val message = when {
                failure == null -> "Saved permanently in TorBox."
                saved.isEmpty() -> "Couldn't save it permanently: $failure"
                else -> "Saved ${saved.size} of ${todo.size} torrents, then TorBox said: $failure"
            }
            main.post { done(message) }
        }
    }

    // ---------------------------------------------------------------- TV guides and artwork

    fun updateGuides(force: Boolean = false) {
        if (!prefs.artwork || !Net.allowed(context, prefs)) return
        val now = System.currentTimeMillis()
        if (!force && now - lastGuideCheck < NORMAL_GAP_MS) return
        lastGuideCheck = now
        guideWorker.execute {
            try {
                matchNewSeries()
                refreshGuides()
            } catch (e: Exception) {
                // No internet or TVmaze is down: the library works without artwork.
                Log.i(TAG, "TV guide update stopped: ${e.javaClass.simpleName}")
            }
        }
    }

    private fun matchNewSeries() {
        for (title in titles.filter { it.kind == Kind.SERIES }) {
            val now = System.currentTimeMillis()
            val stillGood = title.keys.any { key ->
                matches[key]?.let { it.showId > 0 || it.chosen || now - it.at < RETRY_MATCH_MS } == true
            }
            if (stillGood) continue
            var found: GuideShow? = null
            for (query in TvMaze.queries(title.name)) {
                found = TvMaze.choose(title.name, tvMaze.search(query))
                if (found != null) break
            }
            for (key in title.keys) matches[key] = Match(found?.id ?: 0, now, chosen = false)
            saveMatches()
            found?.let { fetchGuide(it.id) }
            rebuild()
            changed()
        }
    }

    private fun refreshGuides() {
        val wanted = titles.flatMap { it.keys }.mapNotNull { key -> matches[key]?.showId?.takeIf { it > 0 } }.toSet()
        for (id in wanted) {
            val saved = guides[id]
            val maxAge = if (saved?.guide?.show?.status == "Ended") 30 * DAY_MS else DAY_MS
            if (saved != null && System.currentTimeMillis() - saved.savedAt < maxAge) continue
            fetchGuide(id)
            changed()
        }
    }

    private fun fetchGuide(id: Int) {
        val saved = GuideCache.Saved(tvMaze.guide(id), System.currentTimeMillis())
        guides[id] = saved
        save(File(dir, "guide-$id.json"), GuideCache.write(saved))
    }

    /** "Fix artwork": shows to pick from. Blocking. */
    fun searchShows(query: String): List<GuideShow> = tvMaze.search(query)

    /** "Fix artwork": the show that was picked, or null for "none of these". */
    fun chooseShow(title: Title, show: GuideShow?) {
        val now = System.currentTimeMillis()
        for (key in title.keys) matches[key] = Match(show?.id ?: 0, now, chosen = true)
        onIo {
            saveMatches()
            rebuild()
            changed()
            updateGuides(force = true)
        }
    }

    /** A picture from the phone as this title's artwork; null goes back to the automatic one. */
    fun setPicture(title: Title, picture: Bitmap?) {
        onIo {
            val old = title.keys.mapNotNull { pictures.remove(it) }.toSet()
            if (picture != null) {
                val file = File(dir, "picture-${System.currentTimeMillis()}.jpg")
                file.outputStream().use { picture.compress(Bitmap.CompressFormat.JPEG, 88, it) }
                for (key in title.keys) pictures[key] = file.absolutePath
            }
            save(picturesFile, JSONObject(pictures.toMap()).toString())
            for (path in old) if (!pictures.containsValue(path)) File(path).delete()
            changed()
        }
    }

    // ---------------------------------------------------------------- the phone's copy

    private fun load() {
        readFile(itemsFile) { text ->
            val array = JSONArray(text)
            items = (0 until array.length()).map { TorBoxApi.parseItem(array.getJSONObject(it)) }
        }
        readFile(matchesFile) { text ->
            val o = JSONObject(text)
            for (key in o.keys()) {
                val m = o.getJSONObject(key)
                matches[key] = Match(m.getInt("id"), m.getLong("at"), m.getBoolean("chosen"))
            }
        }
        readFile(picturesFile) { text ->
            val o = JSONObject(text)
            for (key in o.keys()) pictures[key] = o.getString(key)
        }
        for (id in matches.values.map { it.showId }.filter { it > 0 }.toSet()) {
            readFile(File(dir, "guide-$id.json")) { guides[id] = GuideCache.read(it) }
        }
    }

    private fun readFile(file: File, use: (String) -> Unit) {
        if (!file.exists()) return
        try {
            use(file.readText())
        } catch (e: Exception) {
            Log.w(TAG, "${file.name} is unreadable; it will be fetched again")
        }
    }

    private fun saveMatches() {
        val o = JSONObject()
        for ((key, m) in matches) o.put(key, JSONObject().put("id", m.showId).put("at", m.at).put("chosen", m.chosen))
        save(matchesFile, o.toString())
    }

    @Synchronized
    private fun save(file: File, text: String) {
        val temp = File(file.parentFile, "${file.name}.tmp")
        temp.writeText(text)
        if (!temp.renameTo(file)) file.writeText(text)
    }

    companion object {
        private const val TAG = "Library"
        private const val NORMAL_GAP_MS = 120_000L
        private const val FAST_GAP_MS = 25_000L
        private const val DAY_MS = 24 * 60 * 60 * 1000L
        private const val RETRY_MATCH_MS = 7 * DAY_MS
    }
}
