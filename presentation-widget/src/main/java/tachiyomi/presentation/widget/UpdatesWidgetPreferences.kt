package tachiyomi.presentation.widget

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import androidx.glance.appwidget.updateAll
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged

enum class UpdatesWidgetDisplayMode(val prefValue: String) {
    MANGA_ONLY("manga_only"),
    MANGA_AND_CHAPTERS("manga_and_chapters"),
    ;

    companion object {
        fun fromPrefValue(raw: String?): UpdatesWidgetDisplayMode {
            return entries.firstOrNull { it.prefValue == raw } ?: MANGA_AND_CHAPTERS
        }
    }
}

object UpdatesWidgetPreferences {
    const val PREFS_NAME = "meowmi_widget_prefs"
    const val KEY_DISPLAY_MODE = "updates_widget_display_mode"

    private fun prefs(context: Context): SharedPreferences {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    fun getDisplayMode(context: Context): UpdatesWidgetDisplayMode {
        return UpdatesWidgetDisplayMode.fromPrefValue(prefs(context).getString(KEY_DISPLAY_MODE, null))
    }

    fun setDisplayMode(context: Context, mode: UpdatesWidgetDisplayMode) {
        prefs(context).edit {
            putString(KEY_DISPLAY_MODE, mode.prefValue)
        }
    }

    fun observeDisplayMode(context: Context): Flow<UpdatesWidgetDisplayMode> {
        val sharedPreferences = prefs(context.applicationContext)
        return callbackFlow {
            val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
                if (key == null || key == KEY_DISPLAY_MODE) {
                    trySend(
                        UpdatesWidgetDisplayMode.fromPrefValue(
                            sharedPreferences.getString(KEY_DISPLAY_MODE, null),
                        ),
                    )
                }
            }
            sharedPreferences.registerOnSharedPreferenceChangeListener(listener)
            trySend(
                UpdatesWidgetDisplayMode.fromPrefValue(
                    sharedPreferences.getString(KEY_DISPLAY_MODE, null),
                ),
            )
            awaitClose {
                sharedPreferences.unregisterOnSharedPreferenceChangeListener(listener)
            }
        }.distinctUntilChanged()
    }
}

suspend fun updateAllUpdatesWidgets(context: Context) {
    val appContext = context.applicationContext
    UpdatesGridGlanceWidget().updateAll(appContext)
    UpdatesGridCoverScreenGlanceWidget().updateAll(appContext)
}
