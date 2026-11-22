package com.gahmed.seedstream

import android.app.Application
import android.content.Context
import com.gahmed.seedstream.data.HistoryDb
import com.gahmed.seedstream.engine.EngineService
import com.gahmed.seedstream.engine.StreamServer
import com.gahmed.seedstream.engine.TorrentEngine
import com.gahmed.seedstream.engine.Trackers
import com.gahmed.seedstream.library.LibraryStore

class App : Application() {

    lateinit var prefs: Prefs
        private set
    lateinit var library: LibraryStore
        private set
    lateinit var history: HistoryDb
        private set
    lateinit var engine: TorrentEngine
        private set
    lateinit var server: StreamServer
        private set

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
        history = HistoryDb(this)
        engine = TorrentEngine(this, prefs, history)
        server = StreamServer(engine)
        library = LibraryStore(this, prefs)
        EngineService.createChannel(this)
        Trackers.refreshIfStale(this)
    }
}

val Context.app: App get() = applicationContext as App
