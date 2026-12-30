package app.tachimeowmi.sync

import android.content.Context
import kotlinx.datetime.LocalDate
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import java.util.TreeMap
import java.util.UUID

/**
 * App-private daily activity for a title. Call on IO, after checking reader privacy.
 * Only this install increments its own counters. Sync takes independent maxima before
 * summing across devices, so retries and imports racing a reader save cannot double count.
 */
object MeowmiReadingActivity {
    private const val PREFS_NAME = "meowmi_reading_activity"
    private const val INSTALL_KEY = "install"
    private const val MAX_BYTES = 262_144
    private const val MAX_KEYS = 2048
    private const val MAX_ACTIVE_MS = 86_400_000L
    private const val MAX_COMPLETED = 100_000
    private val devicePattern = Regex("[0-9a-f]{32}")
    private val dayPattern = Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}")
    private val integerPattern = Regex("0|-0|[1-9][0-9]{0,7}")
    private val lock = Any()

    data class Day(val day: String, val activeMs: Long, val completed: Int)

    private data class Key(val day: String, val device: String)
    private data class Counts(val activeMs: Long, val completed: Int)

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(
        PREFS_NAME,
        Context.MODE_PRIVATE,
    )

    /** Both counters are deltas for the given local calendar day, not cumulative totals. */
    fun record(context: Context, mangaId: Long, day: String, activeMs: Long, completed: Int) {
        if (mangaId <= 0 || !validDay(day) || activeMs < 0 || completed < 0) return
        if (activeMs == 0L && completed == 0) return
        synchronized(lock) {
            val prefs = prefs(context)
            val edit = prefs.edit()
            val device = prefs.getString(INSTALL_KEY, null)?.takeIf(devicePattern::matches)
                ?: UUID.randomUUID().toString().replace("-", "").also { edit.putString(INSTALL_KEY, it) }
            val key = mangaId.toString()
            val ledger = Ledger()
            ledger.include(prefs.getString(key, null))
            ledger.increment(Key(day, device), activeMs, completed)
            edit.putString(key, ledger.encode()).apply()
        }
    }

    fun read(context: Context, mangaId: Long): List<Day> {
        if (mangaId <= 0) return emptyList()
        val raw = prefs(context).getString(mangaId.toString(), null) ?: return emptyList()
        val ledger = Ledger()
        ledger.include(raw)
        return ledger.days()
    }

    internal fun exportRaw(context: Context, mangaId: Long): String? {
        if (mangaId <= 0) return null
        return mergeRaw(prefs(context).getString(mangaId.toString(), null), null)
    }

    internal fun importRaw(context: Context, mangaId: Long, incoming: String) {
        if (mangaId <= 0) return
        synchronized(lock) {
            val prefs = prefs(context)
            val key = mangaId.toString()
            val current = prefs.getString(key, null)
            val merged = mergeRaw(current, incoming) ?: return
            if (merged != current) prefs.edit().putString(key, merged).apply()
        }
    }

    internal fun mergeRaw(local: String?, remote: String?): String? {
        if (local == null && remote == null) return null
        val ledger = Ledger()
        ledger.include(local)
        if (remote != local) ledger.include(remote)
        return ledger.encode()
    }

    private fun validDay(day: String): Boolean {
        return dayPattern.matches(day) && runCatching { LocalDate.parse(day).year > 0 }.getOrDefault(false)
    }

    private fun JsonElement.text(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun JsonElement.counter(): Int? {
        val value = this as? JsonPrimitive ?: return null
        if (value.isString || !integerPattern.matches(value.content)) return null
        return value.content.toIntOrNull()
    }

    private class Ledger {
        private val rows = TreeMap<Key, Counts>(compareBy({ it.day }, { it.device }))

        private fun put(key: Key, counts: Counts) {
            rows[key] = counts
            if (rows.size > MAX_KEYS) rows.pollFirstEntry()
        }

        fun increment(key: Key, activeMs: Long, completed: Int) {
            val before = rows[key] ?: Counts(0L, 0)
            put(
                key,
                Counts(
                    before.activeMs + activeMs.coerceAtMost(MAX_ACTIVE_MS - before.activeMs),
                    before.completed + completed.coerceAtMost(MAX_COMPLETED - before.completed),
                ),
            )
        }

        fun include(raw: String?) {
            if (raw == null || raw.length > MAX_BYTES || raw.encodeToByteArray().size > MAX_BYTES) return
            val input = runCatching { Json.parseToJsonElement(raw) }.getOrNull() as? JsonArray ?: return
            for (element in input) {
                val row = element as? JsonArray ?: continue
                if (row.size != 4) continue
                val day = row[0].text()?.takeIf(::validDay) ?: continue
                val device = row[1].text()?.takeIf(devicePattern::matches) ?: continue
                val activeMs = row[2].counter()?.toLong()?.takeIf { it <= MAX_ACTIVE_MS } ?: continue
                val completed = row[3].counter()?.takeIf { it <= MAX_COMPLETED } ?: continue
                val key = Key(day, device)
                val before = rows[key]
                put(key, Counts(maxOf(activeMs, before?.activeMs ?: 0L), maxOf(completed, before?.completed ?: 0)))
            }
        }

        fun days(): List<Day> {
            val totals = linkedMapOf<String, Day>()
            for ((key, counts) in rows) {
                val before = totals[key.day] ?: Day(key.day, 0L, 0)
                totals[key.day] = Day(key.day, before.activeMs + counts.activeMs, before.completed + counts.completed)
            }
            return totals.values.toList()
        }

        fun encode(): String? {
            if (rows.isEmpty()) return null
            // Both text fields are restricted to ASCII digits, hyphens and lowercase hex.
            return rows.entries.joinToString(separator = ",", prefix = "[", postfix = "]") { (key, counts) ->
                """["${key.day}","${key.device}",${counts.activeMs},${counts.completed}]"""
            }
        }
    }
}
