package com.gahmed.seedstream.cloud

import android.content.Context
import android.net.ConnectivityManager
import android.os.Build
import android.provider.Settings
import android.util.Log
import org.json.JSONObject
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.URL

/** Finding and pairing with Seed Stream Server on the person's PC. Blocking: background threads only. */
object PcLink {

    const val PORT = 8710
    const val SERVICE = "your PC"
    private const val DISCOVERY_PORT = PORT + 1
    private const val QUESTION = "SEEDSTREAM_DISCOVER_1"
    private const val APP = "seed-stream-server"

    data class Pc(val name: String, val address: String, val id: String)

    fun apiBase(address: String) = "http://$address/v1/api"

    /** "192.168.1.20" or "http://192.168.1.20:8710/" -> "192.168.1.20:8710". Null when it can't be an address. */
    fun normalise(typed: String): String? {
        var s = typed.trim().removePrefix("http://").removePrefix("https://").substringBefore('/')
        if (s.isEmpty() || s.any { it.isWhitespace() || it == '@' }) return null
        val colon = s.lastIndexOf(':')
        if (colon < 0) s = "$s:$PORT"
        val port = s.substringAfterLast(':').toIntOrNull() ?: return null
        val host = s.substringBeforeLast(':')
        if (host.isEmpty() || port !in 1..65535) return null
        if (!host.all { it.isLetterOrDigit() || it == '.' || it == '-' }) return null
        return "$host:$port"
    }

    /** Asks the home Wi-Fi "is there a Seed Stream Server?" and collects the answers. */
    fun find(context: Context, waitMs: Long = 2_500): List<Pc> {
        val found = LinkedHashMap<String, Pc>()
        DatagramSocket().use { socket ->
            socket.broadcast = true
            socket.soTimeout = 300
            val question = QUESTION.toByteArray()
            val targets = (broadcastAddresses(context) + InetAddress.getByName("255.255.255.255")).distinct()
            val until = System.currentTimeMillis() + waitMs
            var nextAsk = 0L
            val buffer = ByteArray(1024)
            while (System.currentTimeMillis() < until) {
                if (System.currentTimeMillis() >= nextAsk) {
                    for (target in targets) {
                        try {
                            socket.send(DatagramPacket(question, question.size, target, DISCOVERY_PORT))
                        } catch (e: IOException) {
                            // That network doesn't allow broadcasts: the others may.
                        }
                    }
                    nextAsk = System.currentTimeMillis() + 800 // UDP can be lost: ask a few times
                }
                val packet = DatagramPacket(buffer, buffer.size)
                try {
                    socket.receive(packet)
                } catch (e: SocketTimeoutException) {
                    continue
                }
                val answer = try {
                    JSONObject(String(packet.data, 0, packet.length))
                } catch (e: Exception) {
                    continue
                }
                if (answer.optString("app") != APP) continue
                val host = packet.address.hostAddress ?: continue
                val pc = Pc(answer.optString("name").ifBlank { "PC" }, "$host:${answer.optInt("port", PORT)}", answer.optString("id"))
                found[pc.id.ifBlank { pc.address }] = pc
            }
        }
        return found.values.toList()
    }

    private fun broadcastAddresses(context: Context): List<InetAddress> {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return emptyList()
        val link = cm.getLinkProperties(cm.activeNetwork) ?: return emptyList()
        return link.linkAddresses.mapNotNull { la ->
            val address = la.address as? Inet4Address ?: return@mapNotNull null
            val prefix = la.prefixLength
            if (prefix !in 8..30) return@mapNotNull null
            val ip = address.address.fold(0) { acc, b -> (acc shl 8) or (b.toInt() and 0xFF) }
            val broadcast = ip or ((1 shl (32 - prefix)) - 1)
            InetAddress.getByAddress(ByteArray(4) { i -> (broadcast shr (24 - 8 * i)).toByte() })
        }
    }

    /** Checks there's a Seed Stream Server at [address]. */
    fun hello(address: String): Pc {
        val data = call(address, "GET", "/hello", null) as? JSONObject ?: throw notOurs()
        if (data.optString("app") != APP) throw notOurs()
        return Pc(data.optString("name").ifBlank { "PC" }, address, data.optString("id"))
    }

    /** Pairs with the code shown on the PC. Returns the token to keep. */
    fun pair(address: String, code: String, context: Context): String {
        val body = JSONObject().put("code", code.trim()).put("device", deviceName(context)).toString()
        val data = call(address, "POST", "/pair", body) as? JSONObject ?: throw notOurs()
        return data.optString("token").ifBlank { throw notOurs() }
    }

    private fun deviceName(context: Context): String =
        Settings.Global.getString(context.contentResolver, "device_name")?.takeIf { it.isNotBlank() }
            ?: "${Build.MANUFACTURER} ${Build.MODEL}".trim()

    private fun call(address: String, method: String, path: String, body: String?): Any? {
        val conn = try {
            URL(apiBase(address) + path).openConnection() as HttpURLConnection
        } catch (e: Exception) {
            throw unreachable()
        }
        try {
            conn.requestMethod = method
            conn.connectTimeout = 5_000
            conn.readTimeout = 10_000
            if (body != null) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.outputStream.use { it.write(body.toByteArray()) }
            }
            val status = conn.responseCode
            val text = (if (status >= 400) conn.errorStream else conn.inputStream)?.bufferedReader()?.use { it.readText() } ?: ""
            return TorBoxApi.parseEnvelope(status, text)
        } catch (e: TorBoxException) {
            Log.w("PcLink", "$method $path: ${e.code}")
            if (e.code == "SERVER_DOWN") throw notOurs()
            throw e
        } catch (e: IOException) {
            Log.w("PcLink", "$method $path: ${e.javaClass.simpleName}")
            throw unreachable()
        } finally {
            conn.disconnect()
        }
    }

    private fun unreachable() = TorBoxException(
        "NETWORK", "Couldn't reach your PC. Check it's switched on and awake, Seed Stream Server is running, " +
            "and your phone is on the same Wi-Fi.",
    )

    private fun notOurs() = TorBoxException("NOT_SEED_STREAM", "Something answered there, but it isn't Seed Stream Server.")
}
