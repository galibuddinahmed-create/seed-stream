package com.gahmed.seedstream.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import com.gahmed.seedstream.R
import com.gahmed.seedstream.app
import com.gahmed.seedstream.cloud.TorBoxApi
import com.gahmed.seedstream.cloud.TorBoxException
import com.gahmed.seedstream.data.Storage
import com.gahmed.seedstream.util.WatchRules
import kotlin.concurrent.thread

class SettingsActivity : Activity() {

    private lateinit var storageView: TextView
    private lateinit var cloudStatus: TextView
    private lateinit var keyInput: EditText

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = app.prefs
        val root = vertical(18)
        val scroll = ScrollView(this).apply { addView(root) }
        setContentView(scroll)
        scroll.padForSystemBars()

        root.addView(heading("Settings"))

        root.addView(section("Cloud streaming (TorBox)"))
        root.addView(note(
            "Your TorBox account is your library: what's saved in it appears on the home screen, and plays at " +
                "your full internet speed. You need your own account: sign up at torbox.app, then paste your API key here."
        ))
        cloudStatus = label("", 14f).apply { setPadding(0, dp(6), 0, dp(4)) }
        root.addView(cloudStatus)
        keyInput = EditText(this).apply {
            hint = if (prefs.torboxKey.isBlank()) "Paste your TorBox API key" else "Key saved (hidden). Paste a new one to replace it"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine()
            setTextColor(color(R.color.text))
            setHintTextColor(color(R.color.text_dim))
        }
        root.addView(keyInput, matchWrap(dp(4)))
        val keyButtons = horizontal()
        keyButtons.addView(primaryButton("Save & test") { saveAndTestKey() })
        keyButtons.addView(flatButton("Get my API key") { openTorBoxSettings() })
        root.addView(keyButtons, matchWrap(dp(4)))
        root.addView(switch("Use the cloud first", prefs.cloudFirst) { prefs.cloudFirst = it })
        root.addView(note("On: links you add are saved to TorBox and join your library. Off: links stream from peers."))
        root.addView(flatButton("Remove my TorBox key") { removeKey() })
        showCloudStatus()

        root.addView(section("Library"))
        root.addView(switch("Save what I add permanently (AirLock)", prefs.autoAirlock) { prefs.autoAirlock = it })
        root.addView(note(
            "AirLock is TorBox's permanent storage: Essential has 300 GB, Standard 500 GB, Pro 1 TB, and the free plan " +
                "none. Without it, TorBox removes files 30 days after they were last played. Even with it, TorBox can " +
                "remove files for copyright or server reasons."
        ))
        root.addView(switch("Series artwork and episode guides", prefs.artwork) {
            prefs.artwork = it
            app.library.updateGuides(force = true)
        })
        root.addView(note("From TVmaze.com (CC BY-SA). Only series names are sent there, never your TorBox key."))

        root.addView(section("Data"))
        root.addView(switch("Wi-Fi only", prefs.wifiOnly) { prefs.wifiOnly = it })
        root.addView(note("Downloads pause on mobile data, so your data allowance isn't used up. They carry on by themselves when you're back on Wi-Fi."))

        val uploadValues = intArrayOf(0, 2048, 1024, 500, 100)
        root.addView(label("Upload speed limit", 15f).apply { setPadding(0, dp(14), 0, 0) })
        root.addView(spinner(
            arrayOf("No limit (fastest downloads)", "2 MB/s", "1 MB/s", "500 KB/s", "100 KB/s"),
            uploadValues.indexOf(prefs.uploadLimitKBps).coerceAtLeast(0),
        ) {
            prefs.uploadLimitKBps = uploadValues[it]
            app.engine.applyUploadLimit()
        })
        root.addView(note("Other people send you data faster when you share back, so leave this on No limit unless your internet is slow."))

        root.addView(switch("Keep sharing after a download finishes", prefs.keepSharing) { prefs.keepSharing = it })
        root.addView(note("Off: a torrent stops once it has finished, saving data and battery."))

        root.addView(section("Storage"))
        val cacheValues = intArrayOf(5, 10, 15, 30, 50, 100)
        root.addView(label("Space for videos you didn't Keep", 15f))
        root.addView(spinner(
            cacheValues.map { "$it GB" }.toTypedArray(),
            cacheValues.indexOf(prefs.cacheLimitGb).coerceAtLeast(0),
        ) { prefs.cacheLimitGb = cacheValues[it] })
        root.addView(note("When this fills up, the videos you watched longest ago are deleted. Videos you Keep are never deleted automatically. Uninstalling the app deletes all of them."))
        storageView = label("", 14f, dim = true).apply { setPadding(0, dp(8), 0, 0) }
        root.addView(storageView)
        root.addView(flatButton("Delete videos you didn't Keep") { confirmDeleteCache() })

        root.addView(section("Subtitles"))
        root.addView(label("Subtitle size", 15f))
        root.addView(spinner(arrayOf("Small", "Normal", "Large", "Extra large"), prefs.subtitleSize.coerceIn(0, 3)) {
            prefs.subtitleSize = it
        })
        root.addView(note("Applies the next time you open a video."))

        root.addView(section("Watch history"))
        root.addView(flatButton("Clear watch history") { confirmClearHistory() })

        root.addView(section("Xiaomi phone setup"))
        root.addView(note("For videos you Keep to finish downloading with the screen off: open the app's settings below, set Battery saver to \"No restrictions\" and switch Autostart on."))
        root.addView(flatButton("Open this app's phone settings") {
            startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
            )
        })

        refreshStorage()
    }

    // ---------------------------------------------------------------- TorBox key

    private fun showCloudStatus() {
        val key = app.prefs.torboxKey
        if (key.isBlank()) {
            cloudStatus.setTextColor(color(R.color.text_dim))
            cloudStatus.text = "Not set up. Videos stream from peers."
            return
        }
        cloudStatus.setTextColor(color(R.color.text_dim))
        cloudStatus.text = "Checking your TorBox account…"
        testKey(key, save = false)
    }

    private fun saveAndTestKey() {
        val typed = keyInput.text.toString().trim()
        val key = typed.ifBlank { app.prefs.torboxKey }
        if (key.isBlank()) {
            toast("Paste your TorBox API key first. Tap \"Get my API key\" to find it.")
            return
        }
        if (key.any { it.code <= 32 || it.code >= 127 }) {
            toast("That doesn't look like an API key: it has spaces or unusual characters. Copy it again.")
            return
        }
        cloudStatus.setTextColor(color(R.color.text_dim))
        cloudStatus.text = "Checking the key with TorBox…"
        testKey(key, save = true)
    }

    private fun testKey(key: String, save: Boolean) {
        thread(isDaemon = true) {
            val result: Any = try {
                TorBoxApi(key).me()
            } catch (e: TorBoxException) {
                e
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                when (result) {
                    is com.gahmed.seedstream.cloud.TbUser -> {
                        if (save) {
                            storeKey(key)
                            keyInput.setText("")
                            keyInput.hint = "Key saved (hidden). Paste a new one to replace it"
                        }
                        val until = result.expiresAt?.take(10)?.let { " · paid until $it" } ?: ""
                        cloudStatus.setTextColor(color(R.color.good))
                        cloudStatus.text = "Connected to TorBox · ${result.planName} plan$until"
                    }
                    is TorBoxException -> {
                        cloudStatus.setTextColor(color(R.color.problem))
                        if (result.isBadKey) {
                            cloudStatus.text = "TorBox says this key isn't valid. Copy it again from torbox.app/settings." +
                                if (save) " (Not saved.)" else ""
                        } else if (save) {
                            // Couldn't check (no internet, TorBox down): keep the key anyway.
                            storeKey(key)
                            keyInput.setText("")
                            cloudStatus.text = "Saved, but couldn't check it right now: ${result.detail}"
                        } else {
                            cloudStatus.text = "Couldn't check your TorBox account right now: ${result.detail}"
                        }
                    }
                }
            }
        }
    }

    private fun storeKey(key: String) {
        val changed = key != app.prefs.torboxKey
        app.prefs.torboxKey = key
        if (changed) app.library.accountChanged()
        app.library.refresh(force = true)
    }

    private fun openTorBoxSettings() {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://torbox.app/settings")))
        } catch (e: Exception) {
            toast("Open torbox.app/settings in your browser.")
        }
    }

    private fun removeKey() {
        if (app.prefs.torboxKey.isBlank()) {
            toast("No key is saved.")
            return
        }
        AlertDialog.Builder(this)
            .setMessage("Remove your TorBox key from this phone? Videos will stream from peers. Your TorBox account isn't changed.")
            .setPositiveButton("Remove") { _, _ ->
                storeKey("")
                keyInput.hint = "Paste your TorBox API key"
                showCloudStatus()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ---------------------------------------------------------------- storage

    private fun refreshStorage() {
        storageView.text = "Checking storage…"
        val engine = app.engine
        val history = app.history
        engine.worker.execute {
            val usage = Storage.usage(engine, history)
            runOnUiThread {
                storageView.text = "Using ${WatchRules.size(usage.totalBytes)} (videos you Keep: ${WatchRules.size(usage.keptBytes)})"
            }
        }
    }

    private fun confirmDeleteCache() {
        AlertDialog.Builder(this)
            .setMessage("Delete every downloaded video you didn't Keep? Your watch history stays, and you can stream them again.")
            .setPositiveButton("Delete") { _, _ ->
                val engine = app.engine
                val history = app.history
                engine.worker.execute {
                    Storage.deleteUnkept(engine, history)
                    runOnUiThread {
                        toast("Deleted.")
                        refreshStorage()
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun confirmClearHistory() {
        AlertDialog.Builder(this)
            .setMessage("Clear your whole watch history, resume points and time watched? This can't be undone. Downloaded videos stay.")
            .setPositiveButton("Clear") { _, _ ->
                app.history.clearAll()
                toast("Watch history cleared.")
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun note(text: String): TextView = label(text, 13f, dim = true).apply { setPadding(0, dp(2), 0, dp(6)) }

    private fun switch(text: String, checked: Boolean, onChange: (Boolean) -> Unit): Switch = Switch(this).apply {
        this.text = text
        textSize = 15f
        setTextColor(color(R.color.text))
        isChecked = checked
        setPadding(0, dp(10), 0, dp(4))
        setOnCheckedChangeListener { _, value -> onChange(value) }
    }

    private fun spinner(items: Array<String>, selected: Int, onSelect: (Int) -> Unit): Spinner = Spinner(this).apply {
        adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, items)
        setSelection(selected, false)
        onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                onSelect(position)
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
    }
}
