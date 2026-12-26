package app.tachimeowmi.data

import android.content.Context
import android.content.SharedPreferences
import eu.kanade.tachiyomi.BuildConfig
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode

@Execution(ExecutionMode.CONCURRENT)
class MeowmiTrackerOAuthConfigTest {

    @Test
    fun `falls back to BuildConfig values when runtime overrides are absent`() {
        val storage = mutableMapOf<String, String>()
        val store = MeowmiTrackerOAuthStore(
            buildAniListId = "12345",
            buildMalId = "mal-build-id",
            storage = storage,
        )

        store.resolveAniListClientId() shouldBe "12345"
        store.resolveMyAnimeListClientId() shouldBe "mal-build-id"
        store.hasAniListClientId() shouldBe true
        store.hasMyAnimeListClientId() shouldBe true
    }

    @Test
    fun `runtime override takes precedence over BuildConfig fallback`() {
        val storage = mutableMapOf<String, String>()
        val store = MeowmiTrackerOAuthStore(
            buildAniListId = "build-al",
            buildMalId = "build-mal",
            storage = storage,
        )

        store.setAniListClientId("override-al")
        store.setMyAnimeListClientId("override-mal")

        store.resolveAniListClientId() shouldBe "override-al"
        store.resolveMyAnimeListClientId() shouldBe "override-mal"
        storage[MeowmiTrackerOAuthConfig.KEY_ANILIST_CLIENT_ID] shouldBe "override-al"
        storage[MeowmiTrackerOAuthConfig.KEY_MAL_CLIENT_ID] shouldBe "override-mal"
    }

    @Test
    fun `trims whitespace on both BuildConfig values and runtime overrides`() {
        val storage = mutableMapOf<String, String>()
        val store = MeowmiTrackerOAuthStore(
            buildAniListId = "  build-al  ",
            buildMalId = "\tbuild-mal\n",
            storage = storage,
        )

        store.resolveAniListClientId() shouldBe "build-al"
        store.resolveMyAnimeListClientId() shouldBe "build-mal"

        store.setAniListClientId("  runtime-al  ")
        store.setMyAnimeListClientId("\n runtime-mal \t")

        store.resolveAniListClientId() shouldBe "runtime-al"
        store.resolveMyAnimeListClientId() shouldBe "runtime-mal"
        storage[MeowmiTrackerOAuthConfig.KEY_ANILIST_CLIENT_ID] shouldBe "runtime-al"
        storage[MeowmiTrackerOAuthConfig.KEY_MAL_CLIENT_ID] shouldBe "runtime-mal"
    }

    @Test
    fun `blank or whitespace override clears stored override and restores BuildConfig fallback`() {
        val storage = mutableMapOf<String, String>()
        val store = MeowmiTrackerOAuthStore(
            buildAniListId = "build-al",
            buildMalId = "build-mal",
            storage = storage,
        )

        store.setAniListClientId("override-al")
        store.setMyAnimeListClientId("override-mal")

        store.setAniListClientId("   ")
        store.setMyAnimeListClientId("")

        storage.containsKey(MeowmiTrackerOAuthConfig.KEY_ANILIST_CLIENT_ID) shouldBe false
        storage.containsKey(MeowmiTrackerOAuthConfig.KEY_MAL_CLIENT_ID) shouldBe false
        store.resolveAniListClientId() shouldBe "build-al"
        store.resolveMyAnimeListClientId() shouldBe "build-mal"
    }

    @Test
    fun `reports missing client IDs when both BuildConfig and overrides are empty or blank`() {
        val storage = mutableMapOf<String, String>()
        val store = MeowmiTrackerOAuthStore(
            buildAniListId = "   ",
            buildMalId = "",
            storage = storage,
        )

        store.resolveAniListClientId() shouldBe null
        store.resolveMyAnimeListClientId() shouldBe null
        store.hasAniListClientId() shouldBe false
        store.hasMyAnimeListClientId() shouldBe false

        store.setAniListClientId("custom-al")
        store.hasAniListClientId() shouldBe true
        store.hasMyAnimeListClientId() shouldBe false

        store.setAniListClientId("   ")
        store.hasAniListClientId() shouldBe false
        store.resolveAniListClientId() shouldBe null
    }

    @Test
    fun `MeowmiTrackerOAuthConfig persists through SharedPreferences and updates companion accessors`() {
        val backing = mutableMapOf<String, String>()
        val editor = mockk<SharedPreferences.Editor>(relaxed = true)
        every { editor.putString(any(), any()) } answers {
            val key = firstArg<String>()
            val value = secondArg<String?>()
            if (value == null) backing.remove(key) else backing[key] = value
            editor
        }
        every { editor.remove(any()) } answers {
            backing.remove(firstArg<String>())
            editor
        }
        every { editor.apply() } returns Unit

        val prefs = mockk<SharedPreferences>()
        every { prefs.getString(any(), any()) } answers {
            backing[firstArg<String>()] ?: secondArg<String?>()
        }
        every { prefs.edit() } returns editor

        val context = mockk<Context>()
        every { context.applicationContext } returns context
        every {
            context.getSharedPreferences(MeowmiTrackerOAuthConfig.PREFS_NAME, Context.MODE_PRIVATE)
        } returns prefs

        val config = MeowmiTrackerOAuthConfig(context)
        config.setAniListClientId("  al-test-99  ")
        config.setMyAnimeListClientId("  mal-test-77  ")

        config.resolveAniListClientId() shouldBe "al-test-99"
        config.resolveMyAnimeListClientId() shouldBe "mal-test-77"
        MeowmiTrackerOAuthConfig.currentAniListClientId() shouldBe "al-test-99"
        MeowmiTrackerOAuthConfig.currentMyAnimeListClientId() shouldBe "mal-test-77"

        config.setAniListClientId("   ")
        config.setMyAnimeListClientId("")

        val expectedAlFallback = MeowmiTrackerOAuthConfig.normalize(BuildConfig.ANILIST_CLIENT_ID)
        val expectedMalFallback = MeowmiTrackerOAuthConfig.normalize(BuildConfig.MAL_CLIENT_ID)
        config.resolveAniListClientId() shouldBe expectedAlFallback
        config.resolveMyAnimeListClientId() shouldBe expectedMalFallback
        MeowmiTrackerOAuthConfig.currentAniListClientId() shouldBe expectedAlFallback
        MeowmiTrackerOAuthConfig.currentMyAnimeListClientId() shouldBe expectedMalFallback
    }
}
