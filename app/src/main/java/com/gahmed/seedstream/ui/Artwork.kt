package com.gahmed.seedstream.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.LruCache
import android.widget.ImageView
import com.gahmed.seedstream.Endpoints
import com.gahmed.seedstream.app
import com.gahmed.seedstream.util.Net
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.Executors
import kotlin.math.max

/**
 * Loads posters and episode pictures without an image library: memory, then the phone's cache,
 * then the internet (which respects Wi-Fi only). A missing picture leaves the coloured placeholder.
 */
object Artwork {

    private const val MAX_DOWNLOAD = 15 * 1024 * 1024
    private const val STORED_SIDE = 1280
    private const val STORED_LONGEST = 1600
    private const val TAG = "Artwork"

    private val main = Handler(Looper.getMainLooper())
    private val pool = Executors.newFixedThreadPool(4)
    private val memory = object : LruCache<String, Bitmap>((Runtime.getRuntime().maxMemory() / 6).toInt()) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    /** @param source an https address, or the path of a picture saved by the app. */
    fun load(view: ImageView, source: String?, widthPx: Int) {
        view.tag = source
        view.setImageDrawable(null)
        if (source.isNullOrBlank()) return
        val id = "$widthPx|$source"
        memory.get(id)?.let {
            view.setImageBitmap(it)
            return
        }
        val context = view.context.applicationContext
        pool.execute {
            val bitmap = try {
                fileFor(context, source)?.let { decode(it, widthPx) }
            } catch (e: Exception) {
                Log.w(TAG, "No picture: ${e.javaClass.simpleName}")
                null
            } catch (e: OutOfMemoryError) {
                memory.evictAll()
                null
            } ?: return@execute
            memory.put(id, bitmap)
            main.post { if (view.tag == source) view.setImageBitmap(bitmap) }
        }
    }

    private fun fileFor(context: Context, source: String): File? {
        if (source.startsWith("/")) return File(source).takeIf { it.exists() }
        if (!Endpoints.mayFetchImage(source)) return null
        val dir = File(context.cacheDir, "artwork").also { it.mkdirs() }
        val file = File(dir, sha256(source))
        if (file.exists()) return file
        if (!Net.allowed(context, context.app.prefs)) return null

        val temp = File.createTempFile("art", null, dir)
        try {
            val conn = URL(source).openConnection() as HttpURLConnection
            try {
                conn.connectTimeout = 10_000
                conn.readTimeout = 20_000
                conn.setRequestProperty("User-Agent", "SeedStream")
                if (conn.responseCode != 200) return null
                temp.outputStream().use { out ->
                    conn.inputStream.use { input ->
                        val buffer = ByteArray(32 * 1024)
                        var total = 0
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            total += n
                            if (total > MAX_DOWNLOAD) throw IOException("Picture too big")
                            out.write(buffer, 0, n)
                        }
                    }
                }
            } finally {
                conn.disconnect()
            }
            // Originals can be 2000×3000: store a phone-sized copy.
            val small = decode(temp, STORED_SIDE)?.let(::shrink) ?: return null
            temp.outputStream().use { small.compress(Bitmap.CompressFormat.JPEG, 88, it) }
            return if (temp.renameTo(file)) file else null
        } finally {
            temp.delete()
        }
    }

    private fun decode(file: File, widthPx: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        if (bounds.outWidth <= 0) return null
        val options = BitmapFactory.Options().apply {
            inSampleSize = sampleSize(bounds.outWidth, widthPx)
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        return BitmapFactory.decodeFile(file.path, options)
    }

    private fun sampleSize(have: Int, want: Int): Int {
        var sample = 1
        while (have / (sample * 2) >= max(1, want)) sample *= 2
        return sample
    }

    /** Sampling only halves, so it can leave a picture nearly twice too big: finish the job. */
    private fun shrink(bitmap: Bitmap): Bitmap {
        val longest = max(bitmap.width, bitmap.height)
        if (longest <= STORED_LONGEST) return bitmap
        val width = max(1, bitmap.width * STORED_LONGEST / longest)
        val height = max(1, bitmap.height * STORED_LONGEST / longest)
        return Bitmap.createScaledBitmap(bitmap, width, height, true)
    }

    /** A picture picked from the phone, scaled down. */
    fun fromPhone(context: Context, uri: Uri): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0) return null
        val options = BitmapFactory.Options().apply { inSampleSize = sampleSize(bounds.outWidth, STORED_SIDE) }
        val picked = context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
        return picked?.let(::shrink)
    }

    /** What shows until (or instead of) artwork: a deep colour that's always the same for a title. */
    fun placeholder(seed: String, radiusPx: Float = 0f): GradientDrawable {
        val hue = ((seed.hashCode() % 170) + 170) % 170 + 170f // teal through blue to plum
        return GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(Color.HSVToColor(floatArrayOf(hue, 0.60f, 0.46f)), Color.HSVToColor(floatArrayOf(hue, 0.70f, 0.18f))),
        ).apply { cornerRadius = radiusPx }
    }

    private fun sha256(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
