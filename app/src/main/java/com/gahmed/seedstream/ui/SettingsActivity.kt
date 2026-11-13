package com.gahmed.seedstream.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import com.gahmed.seedstream.R
import com.gahmed.seedstream.app
import com.gahmed.seedstream.data.Storage
import com.gahmed.seedstream.util.WatchRules

class SettingsActivity : Activity() {

    private lateinit var storageView: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = app.prefs
        val root = vertical(18)
        val scroll = ScrollView(this).apply { addView(root) }
        setContentView(scroll)
        scroll.padForSystemBars()

        root.addView(heading("Settings"))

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
