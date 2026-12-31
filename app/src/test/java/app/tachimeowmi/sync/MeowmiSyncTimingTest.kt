package app.tachimeowmi.sync

import app.tachimeowmi.ui.home.LibrarySessionSortState
import app.tachimeowmi.ui.home.MeowmiLibrarySessionSort
import app.tachimeowmi.ui.home.SmartShelfSort
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode

@Execution(ExecutionMode.CONCURRENT)
class MeowmiSyncTimingTest {

    private class InMemorySyncStore : SyncKeyValueStore {
        private val map = LinkedHashMap<String, Any?>()

        override fun getString(key: String, defaultValue: String?): String? =
            if (map.containsKey(key)) map[key] as? String else defaultValue

        override fun getBoolean(key: String, defaultValue: Boolean): Boolean =
            (map[key] as? Boolean) ?: defaultValue

        override fun getInt(key: String, defaultValue: Int): Int =
            (map[key] as? Int) ?: defaultValue

        override fun getLong(key: String, defaultValue: Long): Long =
            (map[key] as? Long) ?: defaultValue

        override fun putString(key: String, value: String?) {
            if (value == null) map.remove(key) else map[key] = value
        }

        override fun putBoolean(key: String, value: Boolean) {
            map[key] = value
        }

        override fun putInt(key: String, value: Int) {
            map[key] = value
        }

        override fun putLong(key: String, value: Long) {
            map[key] = value
        }

        override fun remove(key: String) {
            map.remove(key)
        }

        override fun clear() {
            map.clear()
        }
    }

    @Test
    fun `sync timing constants match v1_0_33 contract`() {
        MeowmiCloudSyncManager.STALE_SYNC_THRESHOLD_MS shouldBe 2L * 60L * 1000L
        MeowmiCloudSyncManager.FOREGROUND_SYNC_INTERVAL_MS shouldBe 5L * 60L * 1000L
        MeowmiCloudSyncManager.FOREGROUND_SYNC_MIN_GAP_MS shouldBe 4L * 60L * 1000L
        MeowmiCloudSyncManager.POST_READING_DEBOUNCE_MS shouldBe 15_000L
        MeowmiSyncPreferences.DEFAULT_INTERVAL_MINUTES shouldBe 15
        MeowmiSyncPreferences.VALID_INTERVAL_MINUTES shouldBe setOf(15, 30, 60, 360, 720, 1440)
    }

    @Test
    fun `sync minute preferences default to 15, migrate non-default legacy hours, and validate`() {
        val fresh = MeowmiSyncPreferencesCore(InMemorySyncStore(), InMemorySyncStore())
        fresh.autoSyncIntervalMinutes shouldBe 15
        fresh.autoSyncIntervalHours shouldBe 1

        val legacyDefaultStore = InMemorySyncStore().apply {
            putInt(MeowmiSyncPreferencesCore.KEY_AUTO_SYNC_INTERVAL_HOURS, 6)
        }
        val legacyDefault = MeowmiSyncPreferencesCore(legacyDefaultStore, InMemorySyncStore())
        legacyDefault.autoSyncIntervalMinutes shouldBe 15

        val legacyOneHourStore = InMemorySyncStore().apply {
            putInt(MeowmiSyncPreferencesCore.KEY_AUTO_SYNC_INTERVAL_HOURS, 1)
        }
        val legacyOneHour = MeowmiSyncPreferencesCore(legacyOneHourStore, InMemorySyncStore())
        legacyOneHour.autoSyncIntervalMinutes shouldBe 60
        legacyOneHour.autoSyncIntervalHours shouldBe 1

        val legacyTwelveHoursStore = InMemorySyncStore().apply {
            putInt(MeowmiSyncPreferencesCore.KEY_AUTO_SYNC_INTERVAL_HOURS, 12)
        }
        val legacyTwelveHours = MeowmiSyncPreferencesCore(legacyTwelveHoursStore, InMemorySyncStore())
        legacyTwelveHours.autoSyncIntervalMinutes shouldBe 720
        legacyTwelveHours.autoSyncIntervalHours shouldBe 12

        legacyOneHour.autoSyncIntervalMinutes = 30
        legacyOneHour.autoSyncIntervalMinutes shouldBe 30
        legacyOneHour.autoSyncIntervalHours shouldBe 1

        legacyOneHour.autoSyncIntervalMinutes = 5
        legacyOneHour.autoSyncIntervalMinutes shouldBe 15
    }

    @Test
    fun `library session sort defaults to last updated desc and toggles cleanly`() {
        val sessionSort = MeowmiLibrarySessionSort()
        sessionSort.state.value shouldBe LibrarySessionSortState(
            sort = SmartShelfSort.LAST_UPDATED,
            ascending = false,
        )

        // Clicking current sort toggles direction.
        sessionSort.selectSort(SmartShelfSort.LAST_UPDATED)
        sessionSort.state.value shouldBe LibrarySessionSortState(
            sort = SmartShelfSort.LAST_UPDATED,
            ascending = true,
        )

        // Switching to Title defaults to ascending; clicking again toggles to descending.
        sessionSort.selectSort(SmartShelfSort.ALPHABETICAL)
        sessionSort.state.value shouldBe LibrarySessionSortState(
            sort = SmartShelfSort.ALPHABETICAL,
            ascending = true,
        )
        sessionSort.selectSort(SmartShelfSort.ALPHABETICAL)
        sessionSort.state.value shouldBe LibrarySessionSortState(
            sort = SmartShelfSort.ALPHABETICAL,
            ascending = false,
        )

        // Switching to Downloaded defaults to descending.
        sessionSort.selectSort(SmartShelfSort.DOWNLOADED)
        sessionSort.state.value shouldBe LibrarySessionSortState(
            sort = SmartShelfSort.DOWNLOADED,
            ascending = false,
        )

        // Explicit setSort persists exact values.
        sessionSort.setSort(SmartShelfSort.REVIEW_MANGADEX, ascending = true)
        sessionSort.state.value shouldBe LibrarySessionSortState(
            sort = SmartShelfSort.REVIEW_MANGADEX,
            ascending = true,
        )
    }
}
