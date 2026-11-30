package io.github.gythialy.sporteditor.ui

import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager

const val LAUNCHER_ALIAS_CLASS = "io.github.gythialy.sporteditor.ui.LauncherAlias"

/** Persists the launcher icon preference and mirrors it to the alias component state. */
object LauncherIconStore {
    private const val KEY_HIDE_LAUNCHER_ICON = "hide_launcher_icon"

    fun load(context: Context): Boolean = preferences(context).getBoolean(KEY_HIDE_LAUNCHER_ICON, false)

    fun save(context: Context, hidden: Boolean) {
        preferences(context).edit().putBoolean(KEY_HIDE_LAUNCHER_ICON, hidden).apply()
    }

    fun componentState(hidden: Boolean): Int = if (hidden) {
        PackageManager.COMPONENT_ENABLED_STATE_DISABLED
    } else {
        PackageManager.COMPONENT_ENABLED_STATE_ENABLED
    }

    fun isHiddenFromComponentState(state: Int): Boolean = state == PackageManager.COMPONENT_ENABLED_STATE_DISABLED

    fun componentState(context: Context): Int = context.packageManager.getComponentEnabledSetting(componentName(context))

    /** Applies the component state first so a system rejection never desyncs the stored value. */
    fun apply(context: Context, hidden: Boolean) {
        context.packageManager.setComponentEnabledSetting(
            componentName(context),
            componentState(hidden),
            PackageManager.DONT_KILL_APP
        )
        save(context, hidden)
    }

    /** Picks up restores performed outside the app, e.g. via pm enable or a system settings screen. */
    fun syncPreference(context: Context): Boolean {
        val hidden = isHiddenFromComponentState(componentState(context))
        if (hidden != load(context)) save(context, hidden)
        return hidden
    }

    /** The recents flag is per task, so every launch, including LSPosed's, must re-apply it. */
    fun applyRecentsVisibility(context: Context, hidden: Boolean) {
        appTasks(context).forEach { task ->
            runCatching { task.setExcludeFromRecents(hidden) }
        }
    }

    private fun appTasks(context: Context): List<ActivityManager.AppTask> =
        context.getSystemService(ActivityManager::class.java)?.appTasks.orEmpty()

    private fun componentName(context: Context) = ComponentName(context.packageName, LAUNCHER_ALIAS_CLASS)

    private fun preferences(context: Context) = context.getSharedPreferences(AppLanguageStore.PREFERENCES_NAME, Context.MODE_PRIVATE)
}
