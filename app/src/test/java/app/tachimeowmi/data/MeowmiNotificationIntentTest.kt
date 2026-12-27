package app.tachimeowmi.data

import android.content.Intent
import eu.kanade.tachiyomi.ui.main.shouldFinishDuplicateLauncherLaunch
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode
import tachiyomi.core.common.Constants

@Execution(ExecutionMode.CONCURRENT)
class MeowmiNotificationIntentTest {

    @Test
    fun `finishes duplicate launcher launch when not task root`() {
        shouldFinishDuplicateLauncherLaunch(
            isTaskRoot = false,
            action = Intent.ACTION_MAIN,
            hasLauncherCategory = true,
        ) shouldBe true
    }

    @Test
    fun `keeps activity when task root even for launcher launch`() {
        shouldFinishDuplicateLauncherLaunch(
            isTaskRoot = true,
            action = Intent.ACTION_MAIN,
            hasLauncherCategory = true,
        ) shouldBe false
    }

    @Test
    fun `keeps activity for notification shortcut and view intents when not task root`() {
        val nonLauncherActions = listOf(
            Constants.SHORTCUT_UPDATES,
            Constants.SHORTCUT_MANGA,
            Constants.SHORTCUT_EXTENSIONS,
            Constants.SHORTCUT_DOWNLOADS,
            Intent.ACTION_VIEW,
            null,
        )

        nonLauncherActions.forEach { action ->
            shouldFinishDuplicateLauncherLaunch(
                isTaskRoot = false,
                action = action,
                hasLauncherCategory = false,
            ) shouldBe false
        }
    }

    @Test
    fun `keeps activity when main action lacks launcher category or shortcut has launcher category`() {
        shouldFinishDuplicateLauncherLaunch(
            isTaskRoot = false,
            action = Intent.ACTION_MAIN,
            hasLauncherCategory = false,
        ) shouldBe false

        shouldFinishDuplicateLauncherLaunch(
            isTaskRoot = false,
            action = Constants.SHORTCUT_UPDATES,
            hasLauncherCategory = true,
        ) shouldBe false

        shouldFinishDuplicateLauncherLaunch(
            isTaskRoot = false,
            action = null,
            hasLauncherCategory = true,
        ) shouldBe false
    }
}
