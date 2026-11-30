package com.gahmed.seedstream.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.OpenableColumns
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import com.gahmed.seedstream.app
import com.gahmed.seedstream.cloud.Account
import com.gahmed.seedstream.cloud.CloudDownloads
import com.gahmed.seedstream.cloud.CloudFiles
import com.gahmed.seedstream.cloud.TbFile
import com.gahmed.seedstream.cloud.TbItem
import com.gahmed.seedstream.cloud.TorBoxException
import com.gahmed.seedstream.data.Storage
import com.gahmed.seedstream.engine.StreamController
import com.gahmed.seedstream.library.Library
import com.gahmed.seedstream.library.Title
import com.gahmed.seedstream.library.Video
import com.gahmed.seedstream.library.Watched
import com.gahmed.seedstream.util.MediaFiles
import com.gahmed.seedstream.util.WatchRules
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.interfaces.IMedia
import org.videolan.libvlc.util.VLCVideoLayout
import java.io.File
import java.util.Locale
import kotlin.concurrent.thread

/**
 * Full-screen player. Plays from one of three places: the torrent through the app's local server
 * (peers), a TorBox cloud link, or a file already on the phone. Records where you are and how
 * long you've watched.
 */
class PlayerActivity : Activity() {

    private lateinit var key: String
    private var fileIndex = 0
    private var local = false
    private var startMs = 0L
    private var mediaUri: Uri? = null
    private var videoTitle = ""

    private var libVlc: LibVLC? = null
    private var player: MediaPlayer? = null
    private var controller: StreamController? = null
    private var held = false

    private lateinit var videoLayout: VLCVideoLayout
    private lateinit var topBar: LinearLayout
    private lateinit var bottomBar: LinearLayout
    private lateinit var titleView: TextView
    private lateinit var statsView: TextView
    private lateinit var messageView: TextView
    private lateinit var timeView: TextView
    private lateinit var durationView: TextView
    private lateinit var spinner: ProgressBar
    private lateinit var seekBar: SeekBar
    private lateinit var pieceBar: PieceBar
    private lateinit var playButton: Button
    private lateinit var scaleButton: Button
    private lateinit var keepButton: Button
    private lateinit var nextButton: Button

    private val handler = Handler(Looper.getMainLooper())
    private var controlsVisible = true
    private var userSeeking = false
    private var durationMs = 0L
    private var lastTick = 0L
    private var ticks = 0
    private var pendingWatchedMs = 0L
    private var lastSaved = 0L
    private var ended = false
    private var nextTries = 0
    private var vlcBuffering = true
    private var nextIndex = -1
    private var subtitleFiles: List<Int> = emptyList()
    private val addedSubtitles = HashSet<Int>()
    private var scaleIndex = 0
    private var errorShown = false

    // Cloud (TorBox) mode
    private var cloudUrl: String? = null
    private var cloudTorrentId = -1
    private var cloudFileId = -1
    private var cloudItem: TbItem? = null
    private var cloudNext: TbFile? = null
    private val cloudSubtitleUrls = ArrayList<String>()
    private val addedCloudSubtitles = HashSet<String>()
    private val isCloud: Boolean get() = cloudUrl != null

    // The next episode from the library: it can be in another torrent, or the next season
    private var inLibrary = false
    private var libraryNext: Pair<Title, Video>? = null
    private var nextDialog: AlertDialog? = null
    private var countdown: Runnable? = null

    // Dropped cloud connections
    private var lastTimeMs = 0L
    private var reconnects = 0
    private var reconnecting = false
    private var fetchingLink = false

    private val ticker = object : Runnable {
        override fun run() {
            tick()
            handler.postDelayed(this, 1_000)
        }
    }
    private val hideControls = Runnable { showControls(false) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        key = intent.getStringExtra(EXTRA_KEY) ?: run { finish(); return }
        fileIndex = intent.getIntExtra(EXTRA_INDEX, 0)
        local = intent.getBooleanExtra(EXTRA_LOCAL, false)
        cloudUrl = intent.getStringExtra(EXTRA_URL)
        cloudTorrentId = intent.getIntExtra(EXTRA_CLOUD_TORRENT, -1)
        cloudFileId = intent.getIntExtra(EXTRA_CLOUD_FILE, -1)
        startMs = savedInstanceState?.getLong("position") ?: intent.getLongExtra(EXTRA_START_MS, 0L)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        buildScreen()
        goImmersive()
        if (!prepare()) return
        titleView.text = videoTitle
        findNextInLibrary()
        showNextButton()
        updateKeepButton()
        startPlayer()
        handler.post(ticker)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) goImmersive()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        player?.let { outState.putLong("position", it.time.coerceAtLeast(0L)) }
    }

    override fun onStop() {
        super.onStop()
        // Don't start the next episode while nobody is looking.
        stopCountdown()
        player?.let { if (it.isPlaying) it.pause() }
        savePosition()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        nextDialog?.dismiss()
        savePosition()
        player?.let {
            it.setEventListener(null)
            it.stop()
            it.detachViews()
            it.release()
        }
        player = null
        libVlc?.release()
        libVlc = null
        controller?.let {
            app.server.stopServing(it)
            it.stop()
        }
        if (held) app.engine.release(key)
        val engine = app.engine
        val history = app.history
        val limit = app.prefs.cacheLimitGb * 1_000_000_000L
        engine.worker.execute { Storage.trim(engine, history, limit) }
        super.onDestroy()
    }

    // ---------------------------------------------------------------- setting up

    /** Works out what to play. False (and closes) if it can't. */
    private fun prepare(): Boolean {
        val history = app.history
        val url = cloudUrl
        if (url != null) {
            val entry = history.get(key, fileIndex)
            videoTitle = entry?.title ?: "Video"
            mediaUri = Uri.parse(url)
            pieceBar.visibility = View.GONE
            loadCloudExtras()
            return true
        }
        if (local) {
            val entry = history.get(key, fileIndex)
            val file = entry?.let { File(app.engine.saveDir(key), it.filePath) }
            if (entry == null || file == null || !file.exists()) {
                toast("The video file isn't on the phone any more. Open it from History to stream it again.")
                finish()
                return false
            }
            videoTitle = entry.title
            mediaUri = Uri.fromFile(file)
            history.touch(key, fileIndex, entry.title, entry.torrentName, entry.filePath, entry.fileSize, "")
            return true
        }

        val engine = app.engine
        val th = engine.handle(key)
        if (th == null || !engine.hasMetadata(th)) {
            toast("The torrent isn't open any more. Please open it again.")
            finish()
            return false
        }
        engine.hold(key)
        held = true
        val c = try {
            StreamController(engine, key, th, fileIndex)
        } catch (e: Exception) {
            toast("Couldn't open this video: ${e.message}")
            finish()
            return false
        }
        val fs = th.torrentFile().files()
        val allFiles = (0 until fs.numFiles()).map { it to fs.filePath(it) }
        subtitleFiles = MediaFiles.matchingSubtitles(c.filePath, allFiles)
        val kept = history.peerKeptUnfinished(key).map { it.fileIndex }
        c.start(subtitleFiles, kept)
        controller = c
        videoTitle = MediaFiles.cleanTitle(c.fileName)
        mediaUri = Uri.parse(app.server.serve(c))

        val videos = (0 until fs.numFiles())
            .filter { !fs.padFileAt(it) && MediaFiles.isVideo(fs.filePath(it)) }
            .sortedWith { a, b -> MediaFiles.naturalCompare(fs.filePath(a), fs.filePath(b)) }
        val here = videos.indexOf(fileIndex)
        nextIndex = if (here >= 0 && here < videos.size - 1) videos[here + 1] else -1
        return true
    }

    private fun startPlayer() {
        val uri = mediaUri ?: return
        val subtitleScale = intArrayOf(20, 16, 13, 10)[app.prefs.subtitleSize.coerceIn(0, 3)]
        val options = arrayListOf("--freetype-rel-fontsize=$subtitleScale", "--audio-time-stretch")
        val vlc = try {
            LibVLC(this, options)
        } catch (e: Throwable) {
            LibVLC(this)
        }
        libVlc = vlc
        val mp = MediaPlayer(vlc)
        player = mp
        mp.attachViews(videoLayout, null, true, false)
        lastTimeMs = startMs
        setMedia(vlc, mp, uri)
        mp.setEventListener(object : MediaPlayer.EventListener {
            override fun onEvent(event: MediaPlayer.Event) = onPlayerEvent(event)
        })
        mp.play()
    }

    private fun setMedia(vlc: LibVLC, mp: MediaPlayer, uri: Uri) {
        val media = Media(vlc, uri)
        media.setHWDecoderEnabled(true, false)
        media.addOption(":network-caching=${if (local) 300 else if (isCloud) 1500 else 2500}")
        if (startMs > 0) media.addOption(":start-time=${startMs / 1000}")
        mp.setMedia(media)
        media.release()
    }

    private fun onPlayerEvent(event: MediaPlayer.Event) {
        when (event.type) {
            MediaPlayer.Event.Playing -> {
                playButton.text = "⏸"
                vlcBuffering = false
                ended = false
                reconnecting = false
                addReadySubtitles()
                scheduleHide()
            }
            MediaPlayer.Event.Paused -> {
                playButton.text = "▶"
                savePosition()
            }
            MediaPlayer.Event.Stopped -> playButton.text = "▶"
            MediaPlayer.Event.Buffering -> vlcBuffering = event.buffering < 100f
            MediaPlayer.Event.LengthChanged -> {
                durationMs = event.lengthChanged
                val c = controller
                if (c != null && durationMs > 0) {
                    c.videoBytesPerSecond = (c.fileSize * 1000 / durationMs).coerceAtLeast(64 * 1024L)
                }
            }
            MediaPlayer.Event.TimeChanged -> {
                if (event.timeChanged > 0) lastTimeMs = event.timeChanged
                if (!userSeeking) showTime(event.timeChanged)
            }
            MediaPlayer.Event.EndReached -> {
                // A dropped connection also arrives as "end reached": that mustn't count as watched,
                // or start the next episode. Nor must a link that never played at all.
                when {
                    isCloud && (durationMs <= 0 || WatchRules.endedEarly(lastTimeMs, durationMs)) -> reconnect()
                    durationMs <= 0 -> showError(CANT_PLAY)
                    WatchRules.endedEarly(lastTimeMs, durationMs) ->
                        showError("Playback stopped before the end. Go back and play it again: it resumes from here.")
                    else -> onEnded()
                }
            }
            MediaPlayer.Event.EncounteredError -> {
                if (isCloud) reconnect() else showError(CANT_PLAY)
            }
        }
    }

    // ---------------------------------------------------------------- every second

    private fun tick() {
        val mp = player ?: return
        ticks++
        val now = SystemClock.elapsedRealtime()
        val c = controller
        val waiting = c?.waiting == true
        val playing = mp.isPlaying
        // Only real playing counts as watched: not paused, not waiting for data.
        if (lastTick > 0 && playing && !waiting && !vlcBuffering) pendingWatchedMs += now - lastTick
        lastTick = now

        val busy = !errorShown && !ended && (waiting || reconnecting || (vlcBuffering && !playing))
        // Played fine for a while since the last reconnect: allow it to reconnect again later.
        if (playing && ticks % 60 == 0) reconnects = 0
        spinner.visibility = if (busy) View.VISIBLE else View.GONE

        if (c != null) {
            val status = try {
                c.th.status()
            } catch (e: Exception) {
                null
            }
            val peers = status?.numPeers() ?: 0
            val rate = status?.downloadPayloadRate()?.toLong() ?: 0L
            val percent = c.downloadedBytes() * 100 / c.fileSize.coerceAtLeast(1L)
            val aheadSeconds = c.bufferedAhead() / c.videoBytesPerSecond.coerceAtLeast(1L)
            statsView.text = "↓ ${WatchRules.speed(rate)} · $peers peers · $percent% downloaded · " +
                "${WatchRules.duration(aheadSeconds * 1000)} ready ahead"
            if (!errorShown) {
                messageView.text = when {
                    !app.engine.networkAllowed -> "Paused: waiting for Wi-Fi (Wi-Fi only is on)"
                    busy && peers == 0 -> "Looking for people sharing this video…"
                    busy -> "Loading… ${WatchRules.speed(rate)} from $peers peers"
                    else -> ""
                }
            }
            if (ticks % 2 == 0) pieceBar.parts = c.downloadedMap(200)
            if (ticks % 3 == 0) addReadySubtitles()
        } else if (isCloud) {
            statsView.text = if (Account.isPc(this)) "Streaming from your PC" else "☁ Streaming from TorBox at full speed"
            if (!errorShown) messageView.text = if (busy) "Loading from the cloud…" else ""
            if (ticks % 3 == 0) addReadySubtitles()
        } else {
            statsView.text = "Playing from your phone"
            if (pieceBar.parts.isEmpty()) pieceBar.parts = BooleanArray(1) { true }
            if (!errorShown) messageView.text = ""
        }
        if (now - lastSaved >= 5_000) savePosition()
    }

    private fun savePosition() {
        val mp = player ?: return
        val length = if (mp.length > 0) mp.length else durationMs
        val position = when {
            ended -> length
            reconnecting || errorShown -> lastTimeMs
            else -> mp.time
        }
        app.history.savePosition(key, fileIndex, position, length, pendingWatchedMs)
        pendingWatchedMs = 0
        lastSaved = SystemClock.elapsedRealtime()
    }

    private fun showError(text: String) {
        errorShown = true
        messageView.text = text
        spinner.visibility = View.GONE
        showControls(true)
    }

    /** A cloud link that expired (after a long pause, say) or dropped: get a new one and carry on. */
    private fun reconnect() {
        if (fetchingLink) return
        if (reconnects >= MAX_RECONNECTS) {
            reconnecting = false
            showError("$CANT_PLAY Or the connection to ${Account.name(this)} was lost: go back and play it again.")
            return
        }
        reconnects++
        reconnecting = true
        fetchingLink = true
        val resumeAt = if (lastTimeMs > 0) lastTimeMs else startMs
        val api = Account.api(this)
        val torrentId = cloudTorrentId
        val fileId = cloudFileId
        thread(isDaemon = true) {
            val url = try {
                api.link(torrentId, fileId)
            } catch (e: Exception) {
                null
            }
            runOnUiThread {
                fetchingLink = false
                if (isFinishing || isDestroyed) return@runOnUiThread
                val mp = player
                val vlc = libVlc
                if (url == null || mp == null || vlc == null) {
                    reconnecting = false
                    showError("Lost the connection to ${Account.name(this)}. Go back and play it again when it's reachable.")
                    return@runOnUiThread
                }
                cloudUrl = url
                mediaUri = Uri.parse(url)
                startMs = resumeAt
                mp.stop()
                setMedia(vlc, mp, Uri.parse(url))
                mp.play()
            }
        }
    }

    private fun findNextInLibrary() {
        if (controller != null) return // playing from peers: next is the next file in the torrent
        val entry = app.history.get(key, fileIndex) ?: return
        val (title, video) = app.library.video(key, entry.filePath, entry.fileSize) ?: return
        inLibrary = true
        libraryNext = Library.after(title, video, Watched(app.history.everything()))?.let { title to it }
    }

    private fun showNextButton() {
        val show = if (inLibrary) libraryNext != null else (nextIndex >= 0 || cloudNext != null)
        nextButton.visibility = if (show) View.VISIBLE else View.GONE
    }

    private fun nextName(): String? {
        libraryNext?.let { (title, video) -> return Library.fullName(title, video, app.library.guide(title)) }
        if (inLibrary) return null
        cloudNext?.let { return MediaFiles.cleanTitle(it.shortName) }
        if (nextIndex < 0) return null
        return controller?.th?.torrentFile()?.files()?.fileName(nextIndex)?.let { MediaFiles.cleanTitle(it) } ?: ""
    }

    private fun onEnded() {
        if (ended) return
        ended = true
        playButton.text = "▶"
        savePosition()
        app.history.markFinished(key, fileIndex)
        showControls(true)
        val name = nextName()
        if (name == null) {
            toast("Finished")
            finish()
            return
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("Next episode")
            .setMessage(name)
            .setPositiveButton("Play now") { _, _ ->
                stopCountdown()
                playNext()
            }
            .setNegativeButton("Close") { _, _ ->
                stopCountdown()
                finish()
            }
            .setOnCancelListener { stopCountdown() }
            .show()
        nextDialog = dialog
        val step = object : Runnable {
            var left = NEXT_AFTER_SECONDS
            override fun run() {
                if (left <= 0) {
                    countdown = null
                    dialog.dismiss()
                    playNext()
                    return
                }
                dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.text = "Play now ($left)"
                left--
                handler.postDelayed(this, 1_000)
            }
        }
        countdown = step
        handler.post(step)
    }

    /**
     * The next episode didn't start (a moment without Wi-Fi, say): try once more by itself, then offer it
     * again rather than leaving the finished video on screen.
     */
    private fun nextFailed() {
        if (isFinishing || isDestroyed) return
        nextTries++
        if (nextTries == 1) {
            val again = Runnable {
                countdown = null
                if (!isFinishing && !isDestroyed) playNext()
            }
            countdown = again // so leaving the player cancels it, like the countdown
            handler.postDelayed(again, 4_000)
            return
        }
        val name = nextName() ?: return
        nextDialog?.dismiss()
        nextDialog = AlertDialog.Builder(this)
            .setTitle("Next episode")
            .setMessage(name)
            .setPositiveButton("Play now") { _, _ -> playNext() }
            .setNegativeButton("Close") { _, _ -> finish() }
            .show()
    }

    private fun stopCountdown() {
        countdown?.let { handler.removeCallbacks(it) }
        countdown = null
        nextDialog?.getButton(AlertDialog.BUTTON_POSITIVE)?.text = "Play now"
    }

    private fun playNext() {
        libraryNext?.let { (title, video) ->
            savePosition()
            Playback.play(this, title, video, ask = false, onFailed = { nextFailed() }, started = { finish() })
            return
        }
        if (inLibrary) return
        if (isCloud) {
            playNextCloud()
            return
        }
        val next = nextIndex
        val c = controller ?: return
        if (next < 0) return
        savePosition()
        val ti = c.th.torrentFile()
        val fs = ti.files()
        val history = app.history
        val source = history.get(key, fileIndex)?.source ?: ""
        history.resolveEngineIndex(key, next, fs.filePath(next), fs.fileSize(next))
        history.touch(key, next, MediaFiles.cleanTitle(fs.fileName(next)), ti.name(), fs.filePath(next), fs.fileSize(next), source)
        val e = history.get(key, next)
        val start = if (e != null && WatchRules.shouldOfferResume(e.positionMs, e.durationMs)) WatchRules.resumePoint(e.positionMs) else 0L
        startActivity(streamIntent(this, key, next, start))
        finish()
    }

    // ---------------------------------------------------------------- cloud (TorBox)

    /** Cloud mode: fetch the torrent's file list once, for its subtitles and the next episode. */
    private fun loadCloudExtras() {
        val api = Account.api(this)
        val torrentId = cloudTorrentId
        val fileId = cloudFileId
        if (!Account.connected(this) || torrentId < 0) return
        thread(isDaemon = true) {
            try {
                val item = api.item(torrentId, fresh = false)
                val video = item.files.firstOrNull { it.id == fileId }
                val subtitleLinks = if (video == null) emptyList() else {
                    CloudFiles.subtitlesFor(video, item).take(20).mapNotNull { f ->
                        try {
                            api.link(torrentId, f.id)
                        } catch (e: TorBoxException) {
                            null
                        }
                    }
                }
                val next = video?.let { CloudFiles.next(it, item) }
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    cloudItem = item
                    cloudNext = next
                    cloudSubtitleUrls.addAll(subtitleLinks)
                    showNextButton()
                    addReadySubtitles()
                }
            } catch (e: Exception) {
                // Subtitles and Next are extras; the video itself plays without them.
            }
        }
    }

    private fun playNextCloud() {
        val item = cloudItem ?: return
        val next = cloudNext ?: return
        val api = Account.api(this)
        savePosition()
        val history = app.history
        val idx = CloudFiles.historyIndex(history.findByFile(key, next.name, next.size)?.fileIndex, next.id)
        val existing = history.get(key, idx)
        val source = history.get(key, fileIndex)?.source ?: ""
        history.touch(
            key, idx, MediaFiles.cleanTitle(next.shortName), item.name,
            existing?.filePath ?: MediaFiles.safePath(next.name), next.size, source,
        )
        val e = history.get(key, idx)
        val start = if (e != null && WatchRules.shouldOfferResume(e.positionMs, e.durationMs)) {
            WatchRules.resumePoint(e.positionMs)
        } else 0L
        spinner.visibility = View.VISIBLE
        thread(isDaemon = true) {
            val result: Any = try {
                api.link(item.id, next.id)
            } catch (ex: TorBoxException) {
                ex
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                when (result) {
                    is String -> {
                        startActivity(cloudIntent(this, key, idx, start, result, item.id, next.id))
                        finish()
                    }
                    is TorBoxException -> {
                        spinner.visibility = View.GONE
                        toast("${Account.Name(this@PlayerActivity)}: ${result.detail}")
                        nextFailed()
                    }
                }
            }
        }
    }

    private fun toggleCloudKeep() {
        val entry = app.history.get(key, fileIndex) ?: return
        if (entry.kept) {
            CloudDownloads.cancel(this, key, fileIndex)
            updateKeepButton()
            toast("Not kept: it may be deleted later to free up space.")
            return
        }
        val torrentId = cloudTorrentId
        val fileId = cloudFileId
        if (torrentId < 0 || fileId < 0) return
        thread(isDaemon = true) {
            val message = CloudDownloads.keep(this, entry, torrentId, fileId)
            runOnUiThread {
                updateKeepButton()
                toast(message ?: "Downloading it to your phone at full speed. Progress shows in your notifications.")
            }
        }
    }

    // ---------------------------------------------------------------- subtitles & tracks

    /** Subtitle files that came in the torrent: add each to the player once it has downloaded. */
    private fun addReadySubtitles() {
        if (isCloud) {
            val mp = player ?: return
            for (url in cloudSubtitleUrls) {
                if (url in addedCloudSubtitles) continue
                if (mp.addSlave(IMedia.Slave.Type.Subtitle, Uri.parse(url), false)) addedCloudSubtitles.add(url)
            }
            return
        }
        val c = controller ?: return
        val mp = player ?: return
        for (i in subtitleFiles) {
            if (i in addedSubtitles) continue
            val f = c.completedFile(i) ?: continue
            if (mp.addSlave(IMedia.Slave.Type.Subtitle, Uri.fromFile(f), false)) addedSubtitles.add(i)
        }
    }

    private fun showSubtitleMenu() {
        val mp = player ?: return
        val tracks = mp.spuTracks ?: emptyArray()
        val current = mp.spuTrack
        val items = tracks.map { (if (it.id == current) "● " else "") + it.name }.toMutableList()
        items.add("Load a subtitle file from the phone…")
        items.add("Timing (if subtitles are early or late)…")
        AlertDialog.Builder(this)
            .setTitle(if (tracks.isEmpty()) "No subtitles found in the video yet" else "Subtitles")
            .setItems(items.toTypedArray()) { _, which ->
                when {
                    which < tracks.size -> mp.setSpuTrack(tracks[which].id)
                    which == tracks.size -> pickSubtitleFile()
                    else -> showDelayDialog()
                }
            }
            .show()
    }

    private fun showAudioMenu() {
        val mp = player ?: return
        val tracks = mp.audioTracks ?: emptyArray()
        if (tracks.isEmpty()) {
            toast("No audio tracks found yet.")
            return
        }
        val current = mp.audioTrack
        AlertDialog.Builder(this)
            .setTitle("Audio")
            .setItems(tracks.map { (if (it.id == current) "● " else "") + it.name }.toTypedArray()) { _, which ->
                mp.setAudioTrack(tracks[which].id)
            }
            .show()
    }

    private fun showDelayDialog() {
        val mp = player ?: return
        val value = label("", 20f, bold = true).apply { gravity = Gravity.CENTER }
        fun refresh() {
            value.text = String.format(Locale.US, "%+.1f s", mp.spuDelay / 1_000_000.0)
        }
        refresh()
        val row = horizontal().apply {
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(8), dp(8), dp(8))
            addView(flatButton("− 0.5 s") { mp.setSpuDelay(mp.spuDelay - 500_000L); refresh() })
            addView(value, LinearLayout.LayoutParams(dp(110), ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(flatButton("+ 0.5 s") { mp.setSpuDelay(mp.spuDelay + 500_000L); refresh() })
        }
        AlertDialog.Builder(this)
            .setTitle("Subtitle timing")
            .setMessage("Subtitles show up before people speak? Press +.\nAfter they speak? Press −.")
            .setView(row)
            .setPositiveButton("Done", null)
            .setNeutralButton("Reset") { _, _ -> mp.setSpuDelay(0L) }
            .show()
    }

    private fun pickSubtitleFile() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
        try {
            startActivityForResult(intent, REQUEST_SUBTITLE)
        } catch (e: Exception) {
            toast("No file picker found on this phone.")
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_SUBTITLE || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        try {
            var name = "subtitle.srt"
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst() && !c.isNull(0)) name = c.getString(0)
            }
            if (!MediaFiles.isSubtitle(name)) name = "$name.srt"
            val dir = File(cacheDir, "subtitles").also { it.mkdirs() }
            val copy = File(dir, name.replace('/', '_'))
            contentResolver.openInputStream(uri)?.use { input -> copy.outputStream().use { input.copyTo(it) } }
            val ok = player?.addSlave(IMedia.Slave.Type.Subtitle, Uri.fromFile(copy), true) == true
            toast(if (ok) "Subtitles added." else "Couldn't load that subtitle file.")
        } catch (e: Exception) {
            toast("Couldn't load that subtitle file.")
        }
    }

    // ---------------------------------------------------------------- controls

    private fun togglePlay() {
        val mp = player ?: return
        if (mp.isPlaying) {
            mp.pause()
        } else {
            if (ended) {
                // A finished VLC player ignores seeking: load the video again from the start.
                val vlc = libVlc ?: return
                val uri = mediaUri ?: return
                stopCountdown()
                ended = false
                startMs = 0L
                lastTimeMs = 0L
                mp.stop()
                setMedia(vlc, mp, uri)
            }
            mp.play()
        }
        scheduleHide()
    }

    private fun seekBy(deltaMs: Long) {
        val mp = player ?: return
        val target = (mp.time + deltaMs).coerceIn(0L, (durationMs - 1_000L).coerceAtLeast(0L))
        mp.setTime(target)
        lastTimeMs = target
        showTime(target)
        scheduleHide()
    }

    private val scaleTypes = arrayOf(
        MediaPlayer.ScaleType.SURFACE_BEST_FIT to "Fit",
        MediaPlayer.ScaleType.SURFACE_FIT_SCREEN to "Zoom",
        MediaPlayer.ScaleType.SURFACE_FILL to "Stretch",
    )

    private fun cycleScale() {
        val mp = player ?: return
        scaleIndex = (scaleIndex + 1) % scaleTypes.size
        mp.setVideoScale(scaleTypes[scaleIndex].first)
        scaleButton.text = scaleTypes[scaleIndex].second
        scheduleHide()
    }

    private fun toggleKeep() {
        if (isCloud) {
            toggleCloudKeep()
            return
        }
        val keep = app.history.get(key, fileIndex)?.kept != true
        app.engine.setKept(key, fileIndex, keep, fileIndex)
        updateKeepButton()
        toast(
            if (keep) "Kept: it will finish downloading and stay on your phone for offline viewing."
            else "Not kept: it may be deleted later to free up space."
        )
    }

    private fun updateKeepButton() {
        val entry = app.history.get(key, fileIndex)
        keepButton.text = when {
            entry?.kept == true -> "Kept ✓"
            else -> "Keep"
        }
    }

    private fun showTime(timeMs: Long) {
        timeView.text = WatchRules.clock(timeMs)
        durationView.text = WatchRules.clock(durationMs)
        if (durationMs > 0) seekBar.progress = (timeMs * 1000 / durationMs).toInt()
    }

    private fun toggleControls() {
        showControls(!controlsVisible)
        if (controlsVisible) scheduleHide()
    }

    private fun showControls(show: Boolean) {
        controlsVisible = show
        val v = if (show) View.VISIBLE else View.GONE
        topBar.visibility = v
        bottomBar.visibility = v
        handler.removeCallbacks(hideControls)
    }

    private fun scheduleHide() {
        handler.removeCallbacks(hideControls)
        if (player?.isPlaying == true && !userSeeking) handler.postDelayed(hideControls, 4_000)
    }

    private fun goImmersive() {
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
            window.insetsController?.let {
                it.hide(WindowInsets.Type.systemBars())
                it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                    View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                )
        }
    }

    private fun buildScreen() {
        val match = ViewGroup.LayoutParams.MATCH_PARENT
        val wrap = ViewGroup.LayoutParams.WRAP_CONTENT
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }

        videoLayout = VLCVideoLayout(this)
        root.addView(videoLayout, FrameLayout.LayoutParams(match, match))
        root.addView(View(this).apply { setOnClickListener { toggleControls() } }, FrameLayout.LayoutParams(match, match))

        val center = vertical().apply { gravity = Gravity.CENTER_HORIZONTAL }
        spinner = ProgressBar(this).apply { isIndeterminate = true }
        center.addView(spinner, LinearLayout.LayoutParams(dp(56), dp(56)).apply { gravity = Gravity.CENTER_HORIZONTAL })
        messageView = label("", 15f).apply {
            gravity = Gravity.CENTER
            setShadowLayer(6f, 0f, 0f, Color.BLACK)
            setPadding(dp(24), dp(10), dp(24), 0)
        }
        center.addView(messageView, LinearLayout.LayoutParams(wrap, wrap).apply { gravity = Gravity.CENTER_HORIZONTAL })
        root.addView(center, FrameLayout.LayoutParams(match, wrap, Gravity.CENTER))

        topBar = vertical().apply {
            setBackgroundColor(0xAA000000.toInt())
            setPadding(dp(36), dp(14), dp(36), dp(14))
        }
        titleView = label("", 17f, bold = true).apply { setSingleLine() }
        statsView = label("", 13f, dim = true).apply { setSingleLine() }
        topBar.addView(titleView)
        topBar.addView(statsView)
        root.addView(topBar, FrameLayout.LayoutParams(match, wrap, Gravity.TOP))

        bottomBar = vertical().apply {
            setBackgroundColor(0xAA000000.toInt())
            setPadding(dp(36), dp(8), dp(36), dp(8))
        }
        val seekRow = horizontal()
        timeView = label("0:00", 13f)
        durationView = label("0:00", 13f)
        seekBar = SeekBar(this).apply {
            max = 1000
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                    if (fromUser) timeView.text = WatchRules.clock(progress * durationMs / 1000)
                }

                override fun onStartTrackingTouch(bar: SeekBar) {
                    userSeeking = true
                    handler.removeCallbacks(hideControls)
                }

                override fun onStopTrackingTouch(bar: SeekBar) {
                    userSeeking = false
                    if (durationMs > 0) {
                        lastTimeMs = bar.progress * durationMs / 1000
                        player?.setTime(lastTimeMs)
                    }
                    scheduleHide()
                }
            })
        }
        seekRow.addView(timeView)
        seekRow.addView(seekBar, weighted())
        seekRow.addView(durationView)
        bottomBar.addView(seekRow)
        pieceBar = PieceBar(this)
        bottomBar.addView(pieceBar, LinearLayout.LayoutParams(match, dp(3)).apply {
            leftMargin = dp(46)
            rightMargin = dp(46)
        })

        val buttons = horizontal()
        buttons.addView(control("−10s") { seekBy(-10_000L) })
        playButton = control("⏸") { togglePlay() }
        buttons.addView(playButton)
        buttons.addView(control("+10s") { seekBy(10_000L) })
        buttons.addView(control("Audio") { showAudioMenu() })
        buttons.addView(control("Subtitles") { showSubtitleMenu() })
        scaleButton = control("Fit") { cycleScale() }
        buttons.addView(scaleButton)
        keepButton = control("Keep") { toggleKeep() }
        buttons.addView(keepButton)
        nextButton = control("Next ▶") { playNext() }
        buttons.addView(nextButton)
        bottomBar.addView(HorizontalScrollView(this).apply { addView(buttons) }, matchWrap(dp(4)))
        root.addView(bottomBar, FrameLayout.LayoutParams(match, wrap, Gravity.BOTTOM))

        setContentView(root)
    }

    private fun control(text: String, onClick: () -> Unit): Button = flatButton(text, onClick).apply {
        setTextColor(Color.WHITE)
        textSize = 15f
        minWidth = dp(56)
    }

    companion object {
        private const val REQUEST_SUBTITLE = 20
        private const val MAX_RECONNECTS = 3
        private const val NEXT_AFTER_SECONDS = 8
        private const val CANT_PLAY = "This video couldn't be played. The file may be damaged or in an unusual format."
        const val EXTRA_KEY = "key"
        const val EXTRA_INDEX = "index"
        const val EXTRA_START_MS = "start_ms"
        const val EXTRA_LOCAL = "local"
        const val EXTRA_URL = "cloud_url"
        const val EXTRA_CLOUD_TORRENT = "cloud_torrent"
        const val EXTRA_CLOUD_FILE = "cloud_file"

        fun streamIntent(context: Context, key: String, index: Int, startMs: Long): Intent =
            Intent(context, PlayerActivity::class.java)
                .putExtra(EXTRA_KEY, key)
                .putExtra(EXTRA_INDEX, index)
                .putExtra(EXTRA_START_MS, startMs)
                .putExtra(EXTRA_LOCAL, false)

        fun localIntent(context: Context, key: String, index: Int, startMs: Long): Intent =
            streamIntent(context, key, index, startMs).putExtra(EXTRA_LOCAL, true)

        /** Plays a TorBox link. [url] contains the API key: it stays inside the app. */
        fun cloudIntent(
            context: Context, key: String, index: Int, startMs: Long,
            url: String, torrentId: Int, fileId: Int,
        ): Intent =
            streamIntent(context, key, index, startMs)
                .putExtra(EXTRA_URL, url)
                .putExtra(EXTRA_CLOUD_TORRENT, torrentId)
                .putExtra(EXTRA_CLOUD_FILE, fileId)
    }
}
