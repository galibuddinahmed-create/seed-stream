package com.gahmed.seedstream.engine

/** Reads the HTTP "Range: bytes=…" header the video player sends when it seeks. Pure Kotlin. */
object RangeHeader {

    sealed class Result {
        /** No (usable) range: send the whole file. */
        object Full : Result()

        /** Send bytes [start]..[end], both inclusive. */
        data class Part(val start: Long, val end: Long) : Result()

        /** The range starts past the end of the file. */
        object Unsatisfiable : Result()
    }

    fun parse(header: String?, size: Long): Result {
        if (header.isNullOrBlank()) return Result.Full
        val h = header.trim()
        if (!h.startsWith("bytes=", ignoreCase = true)) return Result.Full
        // Players only ever ask for one range; ignore any extra ones.
        val spec = h.substring(6).split(',')[0].trim()
        val dash = spec.indexOf('-')
        if (dash < 0) return Result.Full
        val from = spec.substring(0, dash).trim()
        val to = spec.substring(dash + 1).trim()
        if (size <= 0) return Result.Unsatisfiable
        if (from.isEmpty()) {
            // "bytes=-500" = the last 500 bytes
            val n = to.toLongOrNull() ?: return Result.Full
            if (n <= 0) return Result.Unsatisfiable
            return Result.Part((size - n).coerceAtLeast(0L), size - 1)
        }
        val start = from.toLongOrNull() ?: return Result.Full
        if (start < 0) return Result.Full
        if (start >= size) return Result.Unsatisfiable
        val end = if (to.isEmpty()) size - 1 else (to.toLongOrNull() ?: return Result.Full).coerceAtMost(size - 1)
        if (end < start) return Result.Unsatisfiable
        return Result.Part(start, end)
    }
}
