package app.tachimeowmi.sync

import eu.kanade.tachiyomi.BuildConfig
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.text.Normalizer
import java.util.Locale

object MeowmiSupabaseConfig {
    const val SCORE_CACHE_TTL_MS: Long = 14L * 24L * 60L * 60L * 1000L
    const val SCORE_CACHE_BATCH_SIZE: Int = 40
    const val MAX_TITLE_KEY_LENGTH: Int = 160

    private val NON_ASCII_ALNUM_REGEX = Regex("[^a-z0-9]+")

    val url: String
        get() = BuildConfig.SUPABASE_URL.trim().trimEnd('/')

    val publishableKey: String
        get() = BuildConfig.SUPABASE_PUBLISHABLE_KEY.trim()

    val isConfigured: Boolean
        get() = isConfiguredFor(url, publishableKey)

    fun isConfiguredFor(baseUrl: String, apiKey: String): Boolean {
        val cleanUrl = baseUrl.trim().trimEnd('/')
        return cleanUrl.startsWith("https://") && apiKey.isNotBlank()
    }

    /**
     * Cross-platform normalized key for Supabase shared review-score cache.
     * Identical on PC WebUI and Android:
     * NFKC normalize -> lowercase -> replace non-ASCII-alphanumeric runs with single space -> trim -> max 160 chars.
     */
    fun normalizeScoreCacheTitleKey(title: String): String {
        if (title.isBlank()) return ""
        return Normalizer.normalize(title, Normalizer.Form.NFKC)
            .lowercase(Locale.ROOT)
            .replace(NON_ASCII_ALNUM_REGEX, " ")
            .trim()
            .take(MAX_TITLE_KEY_LENGTH)
            .trim()
    }

    /**
     * Encodes normalized title keys for PostgREST `in.(...)` filter using explicit quotes and `%20` spaces.
     */
    fun encodePostgrestInQuery(keys: List<String>): String {
        val encoded = keys
            .filter { it.isNotBlank() }
            .joinToString(",") { key ->
                "%22" + key.replace(" ", "%20") + "%22"
            }
        return "in.($encoded)"
    }

    fun realtimeWebSocketUrl(
        baseUrl: String = url,
        apiKey: String = publishableKey,
    ): String? {
        val cleanUrl = baseUrl.trim().trimEnd('/')
        val cleanKey = apiKey.trim()
        if (cleanUrl.isEmpty() || cleanKey.isEmpty()) return null
        val parsed = cleanUrl.toHttpUrlOrNull() ?: return null
        val wsScheme = when (parsed.scheme) {
            "https" -> "wss"
            "http" -> "ws"
            else -> return null
        }
        val portPart = when {
            wsScheme == "wss" && parsed.port == 443 -> ""
            wsScheme == "ws" && parsed.port == 80 -> ""
            else -> ":${parsed.port}"
        }
        val encodedKey = URLEncoder.encode(cleanKey, StandardCharsets.UTF_8.name())
        return "$wsScheme://${parsed.host}$portPart/realtime/v1/websocket?apikey=$encodedKey&vsn=1.0.0"
    }
}
