package com.gahmed.seedstream.engine

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import com.gahmed.seedstream.R
import com.gahmed.seedstream.app
import com.gahmed.seedstream.ui.MainActivity
import com.gahmed.seedstream.util.Net
import com.gahmed.seedstream.util.WatchRules

/**
 * Keeps the app alive while torrents are active (so Android and Xiaomi's battery saver don't
 * kill a download when the screen goes off), shows the speed in a notification, and pauses
 * everything when "Wi-Fi only" is on and the phone moves to mobile data.
 */
class EngineService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var idleTicks = 0

    private val tick = object : Runnable {
        override fun run() {
            if (!refresh()) {
                stopSelf()
                return
            }
            handler.postDelayed(this, 2_000)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        goForeground(build("Starting…"))
        watchNetwork()
        handler.postDelayed(tick, 2_000)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            app.engine.stopAll()
            stopSelf()
        }
        return START_NOT_STICKY
    }

    /** Android 15+ limits background data sync to 6 hours a day. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        stopSelf()
    }

    override fun onDestroy() {
        handler.removeCallbacks(tick)
        networkCallback?.let {
            try {
                getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(it)
            } catch (e: Exception) {
            }
        }
        app.engine.saveSessionState()
        super.onDestroy()
    }

    private fun goForeground(n: Notification) {
        try {
            if (Build.VERSION.SDK_INT >= 29) startForeground(ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            else startForeground(ID, n)
        } catch (e: Exception) {
            Log.w(TAG, "Couldn't start in the foreground", e)
        }
    }

    /** Updates the notification. Returns false once nothing is active any more. */
    private fun refresh(): Boolean {
        val engine = app.engine
        val active = engine.activeKeys()
        if (active.isEmpty()) {
            // Allow a little time for a torrent that's about to be added.
            return ++idleTicks < 5
        }
        idleTicks = 0
        val text = if (!engine.networkAllowed) {
            "Paused — waiting for Wi-Fi (Wi-Fi only is on)"
        } else {
            val down = WatchRules.speed(engine.session.downloadRate())
            val up = WatchRules.speed(engine.session.uploadRate())
            "${active.size} active · ↓ $down · ↑ $up"
        }
        getSystemService(NotificationManager::class.java).notify(ID, build(text))
        return true
    }

    private fun build(text: String): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, EngineService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(Notification.Action.Builder(null, "Stop all", stop).build())
            .build()
    }

    private fun watchNetwork() {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = report()
            override fun onLost(network: Network) = report()
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = report()
        }
        try {
            cm.registerDefaultNetworkCallback(cb)
            networkCallback = cb
        } catch (e: Exception) {
            Log.w(TAG, "Couldn't watch the network", e)
        }
        report()
    }

    private fun report() {
        handler.post { app.engine.onNetworkChanged(Net.allowed(this, app.prefs)) }
    }

    companion object {
        private const val TAG = "EngineService"
        private const val ID = 7
        const val CHANNEL = "downloads"
        const val ACTION_STOP = "com.gahmed.seedstream.STOP_ALL"

        fun createChannel(context: Context) {
            val channel = NotificationChannel(CHANNEL, "Downloads", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Shows download speed while a video streams or downloads"
                setShowBadge(false)
            }
            context.getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }

        /** Call from a screen that's open (Android only lets visible apps start this). */
        fun start(context: Context) {
            try {
                context.startForegroundService(Intent(context, EngineService::class.java))
            } catch (e: Exception) {
                Log.w(TAG, "Couldn't start the download service", e)
            }
        }
    }
}
