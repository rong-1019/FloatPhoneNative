package app.floatphone.native.util

import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/** Supabase / Postgres 的时间戳可能是 ISO 字符串，也可能是秒/毫秒数字，统一转成毫秒。 */
object TimeUtils {

    private val microSeconds = Regex("(\\.\\d{3})\\d+")

    private val isoPatterns = listOf(
        "yyyy-MM-dd'T'HH:mm:ss.SSSXXX",
        "yyyy-MM-dd'T'HH:mm:ssXXX",
        "yyyy-MM-dd'T'HH:mm:ss.SSS",
        "yyyy-MM-dd'T'HH:mm:ss"
    )

    fun toEpochMillis(value: Any?): Long = when (value) {
        null -> System.currentTimeMillis()
        is Number -> normalizeNumber(value.toLong())
        is String -> parse(value) ?: System.currentTimeMillis()
        else -> System.currentTimeMillis()
    }

    private fun normalizeNumber(raw: Long): Long =
        if (raw > 0 && raw < 10_000_000_000L) raw * 1000 else raw

    private fun parse(raw: String): Long? {
        val text = raw.trim()
        if (text.isEmpty()) return null
        text.toLongOrNull()?.let { return normalizeNumber(it) }

        val normalized = microSeconds.replace(
            text.replace(' ', 'T').replace("Z", "+00:00"),
            "\$1"
        )
        for (pattern in isoPatterns) {
            val format = SimpleDateFormat(pattern, Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
                isLenient = false
            }
            val parsed = runCatching { format.parse(normalized) }.getOrNull()
            if (parsed != null) return parsed.time
        }
        return null
    }
}
