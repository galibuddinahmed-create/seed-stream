package com.gahmed.seedstream.util

import java.util.Locale

/** When a video counts as watched, when to offer "Resume", and how times are written. Pure Kotlin. */
object WatchRules {

    const val RESUME_AFTER_MS = 30_000L

    /** Finished at 95 %, or (for anything 20 min or longer) once less than 2 min is left: the credits. */
    fun isFinished(positionMs: Long, durationMs: Long): Boolean {
        if (durationMs <= 0 || positionMs <= 0) return false
        if (positionMs >= durationMs * 95 / 100) return true
        return durationMs >= 20 * 60_000L && durationMs - positionMs <= 2 * 60_000L
    }

    /** Offer "Resume from …" once you've watched at least 30 s and haven't finished. */
    fun shouldOfferResume(positionMs: Long, durationMs: Long): Boolean =
        positionMs >= RESUME_AFTER_MS && !isFinished(positionMs, durationMs)

    /** A stream that stops well short of the end lost its connection; it didn't finish. */
    fun endedEarly(positionMs: Long, durationMs: Long): Boolean =
        durationMs > 0 && positionMs < durationMs * 90 / 100 && durationMs - positionMs > 10_000L

    /** Start a few seconds before where you stopped, so you remember what was happening. */
    fun resumePoint(positionMs: Long): Long = (positionMs - 3_000L).coerceAtLeast(0L)

    /** 1:02:03 or 4:05 */
    fun clock(ms: Long): String {
        val total = (ms.coerceAtLeast(0L) / 1000L)
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        else String.format(Locale.US, "%d:%02d", m, s)
    }

    /** 2h 05m, 12m, 40s */
    fun duration(ms: Long): String {
        val total = ms.coerceAtLeast(0L) / 1000L
        val h = total / 3600
        val m = (total % 3600) / 60
        return when {
            h > 0 -> String.format(Locale.US, "%dh %02dm", h, m)
            m > 0 -> "${m}m"
            else -> "${total}s"
        }
    }

    /** 1.4 GB, 700 MB, 12 KB */
    fun size(bytes: Long): String {
        val b = bytes.coerceAtLeast(0L).toDouble()
        return when {
            b >= 1e9 -> String.format(Locale.US, "%.1f GB", b / 1e9)
            b >= 1e6 -> String.format(Locale.US, "%.0f MB", b / 1e6)
            b >= 1e3 -> String.format(Locale.US, "%.0f KB", b / 1e3)
            else -> "${bytes.coerceAtLeast(0L)} B"
        }
    }

    /** 12.3 MB/s, 850 KB/s */
    fun speed(bytesPerSecond: Long): String {
        val b = bytesPerSecond.coerceAtLeast(0L).toDouble()
        return when {
            b >= 1e6 -> String.format(Locale.US, "%.1f MB/s", b / 1e6)
            else -> String.format(Locale.US, "%.0f KB/s", b / 1e3)
        }
    }
}
