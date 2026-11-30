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
import android.app.ProgressDialog
import android.widget.EditText
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import com.gahmed.seedstream.R
import com.gahmed.seedstream.app
import com.gahmed.seedstream.cloud.Account
import com.gahmed.seedstream.cloud.PcLink
import com.gahmed.seedstream.cloud.TorBoxApi
import com.gahmed.seedstream.cloud.TorBoxException
import com.gahmed.seedstream.data.Storage
import com.gahmed.seedstream.util.WatchRules
import kotlin.concurrent.thread

class SettingsActivity : Activity() {

    companion object {
        const val EXTRA_SHOW = "show"
        const val SHOW_PC = "pc"
        const val SHOW_TORBOX = "torbox"
    }

    private lateinit var storageView: TextView
    private lateinit var cloudStatus: TextView
    private lateinit var keyInput: EditText
    private lateinit var pcStatus: TextView
    private lateinit var choosePc: RadioButton
    private lateinit var chooseTorBox: RadioButton
    private var showingChoice = false // the radio buttons are being set by the app, not tapped

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = app.prefs
        val root = vertical(18)
        val scroll = ScrollView(this).apply { addView(root) }
        setContentView(scroll)
        scroll.padForSystemBars()

        root.addView(heading("Settings"))

        root.addView(section("Where your library lives"))
        val choice = RadioGroup(this)
        choosePc = RadioButton(this).apply {
            id = View.generateViewId()
            text = "My PC (Seed Stream Server)"
            setTextColor(color(R.color.text))
        }
        chooseTorBox = RadioButton(this).apply {
            id = View.generateViewId()
            text = "TorBox (cloud)"
            setTextColor(color(R.color.text))
        }
        choice.addView(choosePc)
        choice.addView(chooseTorBox)
        choice.check(if (Account.isPc(this)) choosePc.id else chooseTorBox.id)
        choice.setOnCheckedChangeListener { _, checked ->
            if (!showingChoice) {
                if (checked == choosePc.id) usePc() else useTorBox()
            }
        }
        root.addView(choice)
        root.addView(note("You can switch back at any time: what you've watched is remembered either way."))

        val pcSection = section("My PC")
        root.addView(pcSection)
        root.addView(note(
            "Seed Stream Server keeps your library on your own PC: free, no storage limit but your disk, and nothing " +
                "expires. Install Seed-Stream-Server.exe on the PC (it's on the same download page as this app), then find " +
                "it here while your phone is on the same Wi-Fi."
        ))
        pcStatus = label("", 14f).apply { setPadding(0, dp(6), 0, dp(4)) }
        root.addView(pcStatus)
        val pcButtons = horizontal()
        pcButtons.addView(primaryButton("Find my PC") { findPc() })
        pcButtons.addView(flatButton("Type its address") { typeAddress() })
        root.addView(pcButtons, matchWrap(dp(4)))
        root.addView(flatButton("Forget this PC") { forgetPc() })
        showPcStatus()

        val torBoxSection = section("TorBox (cloud)")
        root.addView(torBoxSection)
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
        root.addView(switch("Save links to my library", prefs.cloudFirst) { prefs.cloudFirst = it })
        root.addView(note("On: links you add are saved to your library (your PC or TorBox). Off: links stream from peers."))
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

        // "Connect TorBox" / "Connect my PC" on the home screen open Settings at that part.
        val jumpTo = when (intent.getStringExtra(EXTRA_SHOW)) {
            SHOW_PC -> pcSection
            SHOW_TORBOX -> torBoxSection
            else -> null
        }
        if (jumpTo != null && savedInstanceState == null) scroll.post { scroll.scrollTo(0, jumpTo.top) }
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
        if (Account.isPc(this)) return // the library is on the PC: this key is for later
        if (changed) app.library.accountChanged()
        app.library.refresh(force = true)
    }

    // ---------------------------------------------------------------- your PC

    private fun switchTo(source: String) {
        if (app.prefs.librarySource == source) return
        app.prefs.librarySource = source
        app.library.accountChanged()
        app.library.refresh(force = true)
    }

    private fun usePc() {
        if (app.prefs.pcToken.isBlank()) {
            findPc() // it switches once a PC is paired
        } else {
            switchTo(Account.PC)
            toast("Your library is on ${app.prefs.pcName.ifBlank { "your PC" }} now.")
        }
    }

    private fun useTorBox() {
        switchTo(Account.TORBOX)
        if (app.prefs.torboxKey.isBlank()) toast("Paste your TorBox API key below.")
    }

    private fun showChoice() {
        val pc = Account.isPc(this)
        showingChoice = true
        (if (pc) choosePc else chooseTorBox).isChecked = true
        showingChoice = false
    }

    private fun showPcStatus() {
        val prefs = app.prefs
        if (prefs.pcToken.isBlank()) {
            pcStatus.setTextColor(color(R.color.text_dim))
            pcStatus.text = "No PC paired yet."
            return
        }
        val name = prefs.pcName.ifBlank { "your PC" }
        pcStatus.setTextColor(color(R.color.text_dim))
        pcStatus.text = "Checking $name…"
        val address = prefs.pcAddress
        thread(isDaemon = true) {
            val problem = try {
                PcLink.hello(address)
                null
            } catch (e: TorBoxException) {
                e.detail
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (problem == null) {
                    pcStatus.setTextColor(color(R.color.good))
                    pcStatus.text = "Paired with $name ($address)"
                } else {
                    pcStatus.setTextColor(color(R.color.problem))
                    pcStatus.text = "Paired with $name, but it can't be reached right now. $problem"
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun findPc() {
        val waiting = ProgressDialog.show(this, null, "Looking for your PC on this Wi-Fi…", true)
        thread(isDaemon = true) {
            val found = try {
                PcLink.find(this)
            } catch (e: Exception) {
                emptyList()
            }
            runOnUiThread {
                waiting.dismiss()
                if (isFinishing || isDestroyed) return@runOnUiThread
                when (found.size) {
                    0 -> AlertDialog.Builder(this)
                        .setTitle("No PC found")
                        .setMessage(
                            "Check that Seed Stream Server is running on your PC (the blue play icon by the clock), and that " +
                                "your phone is on the same Wi-Fi. If Windows asked about network access when it started, " +
                                "it needs \"Allow\".\n\nYou can also type the address shown on the PC's Seed Stream Server page."
                        )
                        .setPositiveButton("Type its address") { _, _ -> typeAddress() }
                        .setNegativeButton("Close") { _, _ -> showChoice() }
                        .setOnCancelListener { showChoice() }
                        .show()
                    1 -> askCode(found[0])
                    else -> AlertDialog.Builder(this)
                        .setTitle("Which PC?")
                        .setItems(found.map { "${it.name} (${it.address})" }.toTypedArray()) { _, which -> askCode(found[which]) }
                        .setOnCancelListener { showChoice() }
                        .show()
                }
            }
        }
    }

    private fun typeAddress() {
        val input = EditText(this).apply {
            hint = "For example 192.168.1.20:8710"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine()
            setTextColor(color(R.color.text))
            setHintTextColor(color(R.color.text_dim))
            setText(app.prefs.pcAddress)
        }
        val box = vertical(20)
        box.addView(label("It's shown on Seed Stream Server's page on the PC.", 14f, dim = true))
        box.addView(input, matchWrap(dp(8)))
        AlertDialog.Builder(this)
            .setTitle("Your PC's address")
            .setView(box)
            .setPositiveButton("Connect") { _, _ ->
                val address = PcLink.normalise(input.text.toString())
                if (address == null) {
                    toast("That isn't an address. It looks like 192.168.1.20:8710.")
                    showChoice()
                    return@setPositiveButton
                }
                thread(isDaemon = true) {
                    val result: Any = try {
                        PcLink.hello(address)
                    } catch (e: TorBoxException) {
                        e
                    }
                    runOnUiThread {
                        when (result) {
                            is PcLink.Pc -> askCode(result)
                            is TorBoxException -> {
                                toast(result.detail)
                                showChoice()
                            }
                        }
                    }
                }
            }
            .setNegativeButton("Cancel") { _, _ -> showChoice() }
            .show()
    }

    private fun askCode(pc: PcLink.Pc) {
        val input = EditText(this).apply {
            hint = "6-digit code"
            inputType = InputType.TYPE_CLASS_NUMBER
            setSingleLine()
            setTextColor(color(R.color.text))
            setHintTextColor(color(R.color.text_dim))
        }
        val box = vertical(20)
        box.addView(label("Type the pairing code shown on ${pc.name}: on Seed Stream Server's page, or in the blue play icon's menu by the clock.", 14f, dim = true))
        box.addView(input, matchWrap(dp(8)))
        AlertDialog.Builder(this)
            .setTitle("Pair with ${pc.name}")
            .setView(box)
            .setPositiveButton("Pair") { _, _ -> pair(pc, input.text.toString()) }
            .setNegativeButton("Cancel") { _, _ -> showChoice() }
            .show()
    }

    private fun pair(pc: PcLink.Pc, code: String) {
        thread(isDaemon = true) {
            val result: Any = try {
                PcLink.pair(pc.address, code, this)
            } catch (e: TorBoxException) {
                e
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                when (result) {
                    is String -> {
                        val prefs = app.prefs
                        prefs.pcAddress = pc.address
                        prefs.pcName = pc.name
                        prefs.pcId = pc.id
                        prefs.pcToken = result
                        prefs.librarySource = Account.TORBOX // so switchTo sees a change
                        switchTo(Account.PC)
                        showChoice()
                        showPcStatus()
                        toast("Paired. Your library is on ${pc.name} now.")
                    }
                    is TorBoxException -> {
                        toast(result.detail)
                        showChoice()
                    }
                }
            }
        }
    }

    private fun forgetPc() {
        if (app.prefs.pcToken.isBlank()) {
            toast("No PC is paired.")
            return
        }
        AlertDialog.Builder(this)
            .setMessage("Forget ${app.prefs.pcName.ifBlank { "your PC" }} on this phone? Its library stays on the PC; you can pair again with a new code.")
            .setPositiveButton("Forget") { _, _ ->
                val prefs = app.prefs
                prefs.pcToken = ""
                prefs.pcAddress = ""
                prefs.pcName = ""
                prefs.pcId = ""
                if (Account.isPc(this)) {
                    prefs.librarySource = Account.PC // so switchTo sees a change
                    switchTo(Account.TORBOX)
                }
                showChoice()
                showPcStatus()
            }
            .setNegativeButton("Cancel", null)
            .show()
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
