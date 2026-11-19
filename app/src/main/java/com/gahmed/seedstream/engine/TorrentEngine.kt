package com.gahmed.seedstream.engine

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.gahmed.seedstream.Prefs
import com.gahmed.seedstream.data.HistoryDb
import org.libtorrent4j.AddTorrentParams
import org.libtorrent4j.AlertListener
import org.libtorrent4j.ErrorCode
import org.libtorrent4j.Priority
import org.libtorrent4j.SessionHandle
import org.libtorrent4j.SessionManager
import org.libtorrent4j.SessionParams
import org.libtorrent4j.SettingsPack
import org.libtorrent4j.Sha1Hash
import org.libtorrent4j.TorrentFlags
import org.libtorrent4j.TorrentHandle
import org.libtorrent4j.TorrentInfo
import org.libtorrent4j.Vectors
import org.libtorrent4j.alerts.Alert
import org.libtorrent4j.alerts.AlertType
import org.libtorrent4j.alerts.FileCompletedAlert
import org.libtorrent4j.alerts.SaveResumeDataAlert
import org.libtorrent4j.alerts.TorrentAlert
import org.libtorrent4j.swig.error_code
import org.libtorrent4j.swig.libtorrent
import org.libtorrent4j.swig.settings_pack
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * One libtorrent session for the whole app, tuned for streaming.
 *
 * Torrents are identified by their info-hash in hex ("key"). A torrent stays in the session while
 * a screen [hold]s it, while it has a file you chose to Keep that isn't finished yet, or (if you
 * switched it on) while it's sharing a finished download.
 */
class TorrentEngine(
    private val context: Context,
    private val prefs: Prefs,
    private val history: HistoryDb,
) {

    val session = SessionManager(false)

    /** All blocking engine work runs here, never on the screen's thread. */
    val worker: ExecutorService = Executors.newSingleThreadExecutor()

    private val main = Handler(Looper.getMainLooper())
    private val handles = ConcurrentHashMap<String, TorrentHandle>()
    private val holds = HashMap<String, Int>()
    private val pendingRemovals = HashMap<String, Runnable>()
    private val pieceLock = ReentrantLock()
    private val pieceArrived = pieceLock.newCondition()

    @Volatile var isStarted = false
        private set

    /** False while "Wi-Fi only" is on and the phone is on mobile data: everything is paused. */
    @Volatile var networkAllowed = true
        private set

    val torrentsDir: File by lazy {
        File(context.getExternalFilesDir(null) ?: context.filesDir, "Torrents").also { it.mkdirs() }
    }
    private val resumeDir by lazy { File(context.filesDir, "resume").also { it.mkdirs() } }
    private val torrentFilesDir by lazy { File(context.filesDir, "torrents").also { it.mkdirs() } }
    private val stateFile by lazy { File(context.filesDir, "session.state") }

    fun saveDir(key: String) = File(torrentsDir, key)

    // ---------------------------------------------------------------- start-up & speed settings

    @Synchronized
    fun start() {
        if (isStarted) return
        val settings = buildSettings()
        // Reusing the saved session state means the DHT already knows thousands of nodes, so a
        // magnet link finds peers in seconds instead of tens of seconds.
        val saved: SessionParams? = if (!stateFile.exists()) null else try {
            SessionParams(stateFile.readBytes())
        } catch (e: Throwable) {
            Log.w(TAG, "Saved session state unreadable, starting fresh", e)
            null
        }
        val params: SessionParams = saved ?: SessionParams(settings)
        if (saved != null) params.setSettings(settings)
        session.addListener(alerts)
        session.start(params)
        isStarted = true
        main.postDelayed(housekeeping, HOUSEKEEPING_MS)
    }

    private fun buildSettings(): SettingsPack {
        val sp = SettingsPack()
        fun int(name: settings_pack.int_types, value: Int) {
            sp.setInteger(name.swigValue(), value)
        }
        fun bool(name: settings_pack.bool_types, value: Boolean) {
            sp.setBoolean(name.swigValue(), value)
        }
        // Many peers, found quickly
        int(settings_pack.int_types.connections_limit, 400)
        int(settings_pack.int_types.connection_speed, 100)
        int(settings_pack.int_types.torrent_connect_boost, 60)
        int(settings_pack.int_types.num_want, 400)
        bool(settings_pack.bool_types.smooth_connects, false)
        // Keep lots of requests in flight to fast peers
        int(settings_pack.int_types.max_out_request_queue, 1500)
        int(settings_pack.int_types.max_allowed_in_request_queue, 2000)
        // Give up on slow or silent peers sooner
        int(settings_pack.int_types.peer_connect_timeout, 7)
        int(settings_pack.int_types.piece_timeout, 10)
        int(settings_pack.int_types.request_timeout, 10)
        int(settings_pack.int_types.peer_timeout, 60)
        int(settings_pack.int_types.min_reconnect_time, 20)
        int(settings_pack.int_types.max_failcount, 2)
        // Finish the last pieces fast by asking several peers at once
        bool(settings_pack.bool_types.strict_end_game_mode, false)
        // Upload to more peers at once: peers reward those who send to them
        int(settings_pack.int_types.unchoke_slots_limit, 12)
        int(settings_pack.int_types.upload_rate_limit, prefs.uploadLimitKBps * 1024)
        // Bigger buffers for high-bitrate video
        int(settings_pack.int_types.send_buffer_watermark, 3 * 1024 * 1024)
        int(settings_pack.int_types.max_queued_disk_bytes, 8 * 1024 * 1024)
        int(settings_pack.int_types.hashing_threads, 2)
        // Never queue a torrent you're watching behind others
        int(settings_pack.int_types.active_downloads, 8)
        int(settings_pack.int_types.active_seeds, 8)
        int(settings_pack.int_types.active_limit, 16)
        int(settings_pack.int_types.alert_queue_size, 10_000)
        // Every way of finding peers
        bool(settings_pack.bool_types.enable_dht, true)
        bool(settings_pack.bool_types.enable_lsd, true)
        bool(settings_pack.bool_types.enable_upnp, true)
        bool(settings_pack.bool_types.enable_natpmp, true)
        bool(settings_pack.bool_types.enable_outgoing_utp, true)
        bool(settings_pack.bool_types.enable_incoming_utp, true)
        bool(settings_pack.bool_types.enable_outgoing_tcp, true)
        bool(settings_pack.bool_types.enable_incoming_tcp, true)
        bool(settings_pack.bool_types.announce_to_all_trackers, true)
        bool(settings_pack.bool_types.announce_to_all_tiers, true)
        val port = prefs.listenPort
        sp.listenInterfaces("0.0.0.0:$port,[::]:$port")
        return sp
    }

    fun applyUploadLimit() {
        if (isStarted) session.uploadRateLimit(prefs.uploadLimitKBps * 1024)
    }

    // ---------------------------------------------------------------- adding torrents

    /** Saves a .torrent file inside the app and returns its path, to use as a "source". */
    fun importTorrentFile(bytes: ByteArray): String {
        val ti = TorrentInfo.bdecode(bytes)
        val key = ti.infoHashes().getBest().toHex()
        val f = File(torrentFilesDir, "$key.torrent")
        f.writeBytes(bytes)
        return f.absolutePath
    }

    /** The torrent's key (info-hash) for a magnet link or a saved .torrent path, without adding it. */
    fun keyOf(source: String): String =
        if (isMagnet(source)) AddTorrentParams.parseMagnetUri(source).getInfoHashes().getBest().toHex()
        else TorrentInfo(File(source)).infoHashes().getBest().toHex()

    /** Display name from a magnet link's "dn=" part, if it has one. */
    fun magnetName(source: String): String? = try {
        if (isMagnet(source)) AddTorrentParams.parseMagnetUri(source).getName().takeIf { it.isNotBlank() } else null
    } catch (e: Exception) {
        null
    }

    /**
     * Adds a magnet link or a saved .torrent file (or finds it if it's already added) and returns
     * its key. Blocking: call from [worker]. Throws IllegalArgumentException for a bad link.
     */
    fun add(source: String): String {
        start()
        val magnet = isMagnet(source)
        val fresh: AddTorrentParams
        val key: String
        var isPrivate = false
        if (magnet) {
            fresh = AddTorrentParams.parseMagnetUri(source)
            key = fresh.getInfoHashes().getBest().toHex()
        } else {
            val ti = TorrentInfo(File(source))
            fresh = AddTorrentParams()
            fresh.setTorrentInfo(ti)
            key = ti.infoHashes().getBest().toHex()
            isPrivate = ti.isPrivate()
        }
        handle(key)?.let { return key }

        // Saved resume data already has the file list and knows which pieces are on disk: the
        // video can start at once, without fetching metadata or re-checking the file.
        val params = readResume(File(resumeDir, "$key.resume")) ?: fresh
        if (!isPrivate) {
            val trackers = LinkedHashSet<String>(params.getTrackers())
            trackers.addAll(Trackers.get(context))
            params.setTrackers(ArrayList(trackers))
        }
        params.setSavePath(saveDir(key).absolutePath)
        params.setFlags(
            params.getFlags()
                .or_(TorrentFlags.DEFAULT_DONT_DOWNLOAD) // nothing downloads until a file is chosen
                .and_(TorrentFlags.AUTO_MANAGED.inv()) // never queued or paused by the session
                .and_(TorrentFlags.PAUSED.inv())
        )
        val ec = ErrorCode(error_code())
        val th = SessionHandle(session.swig()).addTorrent(params, ec)
        if (ec.isError() || !th.isValid()) {
            throw IllegalArgumentException(ec.getMessage().ifBlank { "Couldn't add this torrent" })
        }
        handles[key] = th
        return key
    }

    private fun readResume(f: File): AddTorrentParams? {
        if (!f.exists()) return null
        return try {
            val ec = error_code()
            val p = libtorrent.read_resume_data_ex(Vectors.bytes2byte_vector(f.readBytes()), ec)
            if (ec.value() != 0) null else AddTorrentParams(p)
        } catch (e: Throwable) {
            Log.w(TAG, "Resume data unreadable: ${f.name}", e)
            null
        }
    }

    /** The torrent's handle while it's in the session, else null. */
    fun handle(key: String): TorrentHandle? {
        handles[key]?.let { if (it.isValid()) return it else handles.remove(key) }
        if (!isStarted) return null
        val th = try {
            session.find(Sha1Hash.parseHex(key))
        } catch (e: Exception) {
            null
        } ?: return null
        handles[key] = th
        return th
    }

    fun hasMetadata(th: TorrentHandle): Boolean = try {
        th.isValid() && th.status().hasMetadata()
    } catch (e: Exception) {
        false
    }

    fun activeKeys(): Set<String> = handles.filter { it.value.isValid() }.keys

    // ---------------------------------------------------------------- who needs which torrent

    /** A screen is using this torrent: keep it in the session. Main thread. */
    fun hold(key: String) {
        pendingRemovals.remove(key)?.let { main.removeCallbacks(it) }
        holds[key] = (holds[key] ?: 0) + 1
    }

    /** The screen is done with it. 20 s later it's removed, unless something else needs it. Main thread. */
    fun release(key: String) {
        val n = (holds[key] ?: 1) - 1
        if (n > 0) {
            holds[key] = n
            return
        }
        holds.remove(key)
        val removal = Runnable {
            pendingRemovals.remove(key)
            if (!holds.containsKey(key)) worker.execute { removeIfUnneeded(key) }
        }
        pendingRemovals[key] = removal
        main.postDelayed(removal, 20_000)
    }

    private fun isHeld(key: String): Boolean {
        val latch = java.util.concurrent.CountDownLatch(1)
        var held = false
        main.post {
            held = holds.containsKey(key) || pendingRemovals.containsKey(key)
            latch.countDown()
        }
        latch.await(2, TimeUnit.SECONDS)
        return held
    }

    private fun needsToStay(key: String, th: TorrentHandle): Boolean {
        val keptUnfinished = history.forTorrent(key).any {
            it.kept && !it.complete && !HistoryDb.isCloudIndex(it.fileIndex)
        }
        if (keptUnfinished) return true
        return prefs.keepSharing && try {
            th.status().isFinished()
        } catch (e: Exception) {
            false
        }
    }

    /** Worker thread. */
    private fun removeIfUnneeded(key: String) {
        val th = handle(key) ?: return
        if (isHeld(key)) return
        if (needsToStay(key, th)) {
            downloadKeptOnly(key, th)
            return
        }
        removeNow(key, th)
    }

    private fun removeNow(key: String, th: TorrentHandle) {
        try {
            th.saveResumeData(TorrentHandle.SAVE_INFO_DICT)
        } catch (e: Exception) {
        }
        // Give the resume data a moment to be written before the torrent goes.
        main.postDelayed({
            worker.execute {
                if (!isHeld(key)) {
                    handle(key)?.let { session.remove(it) }
                    handles.remove(key)
                }
            }
        }, 1_500)
    }

    /** With no screen open, only files you chose to Keep carry on downloading. */
    fun downloadKeptOnly(key: String, th: TorrentHandle) {
        if (!hasMetadata(th)) return
        val kept = history.forTorrent(key)
            .filter { it.kept && !it.complete && !HistoryDb.isCloudIndex(it.fileIndex) }
            .map { it.fileIndex }.toSet()
        val n = th.torrentFile().numFiles()
        th.prioritizeFiles(Array(n) { if (it in kept) Priority.DEFAULT else Priority.IGNORE })
        th.clearPieceDeadlines()
    }

    /** Turns Keep on/off for a file while its torrent is in the session. */
    fun setKept(key: String, fileIndex: Int, kept: Boolean, streamingFile: Int?) {
        history.setKept(key, fileIndex, kept)
        if (HistoryDb.isCloudIndex(fileIndex)) return // cloud videos are kept by CloudDownloads
        val th = handle(key) ?: return
        if (!hasMetadata(th)) return
        if (kept) th.filePriority(fileIndex, Priority.DEFAULT)
        else if (fileIndex != streamingFile) th.filePriority(fileIndex, Priority.IGNORE)
    }

    /** At app start: carry on downloading files you chose to Keep that aren't finished. */
    fun resumeKeptDownloads(): Boolean {
        val pending = history.keptUnfinishedSources()
        if (pending.isEmpty()) return false
        worker.execute {
            for ((key, source) in pending) {
                try {
                    if (handle(key) != null) continue
                    add(source)
                    waitAndDownloadKept(key)
                } catch (e: Exception) {
                    Log.w(TAG, "Couldn't resume kept download $key", e)
                }
            }
        }
        return true
    }

    private fun waitAndDownloadKept(key: String) {
        Thread {
            val until = System.currentTimeMillis() + 5 * 60_000L
            while (System.currentTimeMillis() < until) {
                val th = handle(key) ?: return@Thread
                if (hasMetadata(th)) {
                    worker.execute { if (!isHeld(key)) downloadKeptOnly(key, th) }
                    return@Thread
                }
                Thread.sleep(1_000)
            }
        }.start()
    }

    /** "Stop" in the notification: removes every torrent (downloads carry on next time). */
    fun stopAll() {
        worker.execute {
            for ((key, th) in handles) {
                try {
                    if (th.isValid()) th.saveResumeData(TorrentHandle.SAVE_INFO_DICT)
                } catch (e: Exception) {
                }
                handles.remove(key)
                main.postDelayed({ worker.execute { if (th.isValid()) session.remove(th) } }, 1_500)
            }
        }
    }

    /** Deletes a torrent's downloaded files (if it isn't in use). Returns false if it's in use. */
    fun deleteDownload(key: String): Boolean {
        if (holds.containsKey(key)) return false
        pendingRemovals.remove(key)?.let { main.removeCallbacks(it) }
        worker.execute {
            handle(key)?.let {
                session.remove(it, SessionHandle.DELETE_FILES)
                handles.remove(key)
            }
            saveDir(key).deleteRecursively()
            File(resumeDir, "$key.resume").delete()
            history.clearComplete(key)
        }
        return true
    }

    /** Forget saved progress for a torrent whose files were deleted. */
    fun forgetResume(key: String) {
        File(resumeDir, "$key.resume").delete()
    }

    // ---------------------------------------------------------------- network

    /** Wi-Fi only: pause everything on mobile data, carry on when Wi-Fi is back. */
    fun onNetworkChanged(allowed: Boolean) {
        if (!isStarted) {
            networkAllowed = allowed
            return
        }
        worker.execute {
            if (!allowed && networkAllowed) {
                session.pause()
            } else if (allowed) {
                if (!networkAllowed) session.resume()
                session.reopenNetworkSockets()
            }
            networkAllowed = allowed
        }
    }

    // ---------------------------------------------------------------- waiting for pieces

    /** Blocks until [piece] is downloaded or [timeoutMs] passes. True when the piece is there. */
    fun waitForPiece(th: TorrentHandle, piece: Int, timeoutMs: Long): Boolean {
        val until = System.currentTimeMillis() + timeoutMs
        while (true) {
            if (!th.isValid()) return false
            if (th.havePiece(piece)) return true
            val left = until - System.currentTimeMillis()
            if (left <= 0) return false
            pieceLock.withLock {
                if (!th.havePiece(piece)) pieceArrived.await(left.coerceAtMost(500L), TimeUnit.MILLISECONDS)
            }
        }
    }

    // ---------------------------------------------------------------- alerts & housekeeping

    private val alerts = object : AlertListener {
        override fun types(): IntArray = intArrayOf(
            AlertType.PIECE_FINISHED.swig(),
            AlertType.METADATA_RECEIVED.swig(),
            AlertType.FILE_COMPLETED.swig(),
            AlertType.TORRENT_FINISHED.swig(),
            AlertType.SAVE_RESUME_DATA.swig(),
        )

        override fun alert(alert: Alert<*>) {
            try {
                when (alert.type()) {
                    AlertType.PIECE_FINISHED -> pieceLock.withLock { pieceArrived.signalAll() }
                    AlertType.METADATA_RECEIVED ->
                        (alert as TorrentAlert<*>).handle().saveResumeData(TorrentHandle.SAVE_INFO_DICT)
                    AlertType.FILE_COMPLETED -> {
                        val a = alert as FileCompletedAlert
                        val key = keyFor(a.handle())
                        history.setComplete(key, a.index())
                    }
                    AlertType.TORRENT_FINISHED -> {
                        val th = (alert as TorrentAlert<*>).handle()
                        val key = keyFor(th)
                        th.saveResumeData(TorrentHandle.SAVE_INFO_DICT)
                        worker.execute { removeIfUnneeded(key) }
                    }
                    AlertType.SAVE_RESUME_DATA -> {
                        val a = alert as SaveResumeDataAlert
                        val key = keyFor(a.handle())
                        File(resumeDir, "$key.resume").writeBytes(AddTorrentParams.writeResumeDataBuf(a.params()))
                    }
                    else -> {}
                }
            } catch (e: Throwable) {
                Log.w(TAG, "Alert ${alert.type()} failed", e)
            }
        }
    }

    private fun keyFor(th: TorrentHandle): String =
        handles.entries.firstOrNull { it.value == th }?.key ?: th.infoHash().toHex()

    private var housekeepingRuns = 0
    private val housekeeping = object : Runnable {
        override fun run() {
            housekeepingRuns++
            val saveState = housekeepingRuns % 10 == 0
            worker.execute {
                for (th in handles.values) {
                    try {
                        if (th.isValid() && th.needSaveResumeData()) th.saveResumeData(TorrentHandle.SAVE_INFO_DICT)
                    } catch (e: Exception) {
                    }
                }
                if (saveState) saveSessionState()
            }
            main.postDelayed(this, HOUSEKEEPING_MS)
        }
    }

    fun saveSessionState() {
        if (!isStarted) return
        try {
            session.saveState()?.let { stateFile.writeBytes(it) }
        } catch (e: Throwable) {
            Log.w(TAG, "Couldn't save session state", e)
        }
    }

    companion object {
        private const val TAG = "TorrentEngine"
        private const val HOUSEKEEPING_MS = 30_000L

        fun isMagnet(source: String) = source.trim().startsWith("magnet:", ignoreCase = true)
    }
}
