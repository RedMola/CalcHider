package com.redmola.calchider.util

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import com.redmola.calchider.data.AppPreferences

/** Switches the launcher icon and name between the calculator, notes and clock aliases. */
object DisguiseManager {
    const val PROFILE_CALCULATOR = "calculator"
    const val PROFILE_NOTES = "notes"
    const val PROFILE_CLOCK = "clock"

    private val PROFILES = listOf(
        PROFILE_CALCULATOR to "com.redmola.calchider.DisguiseCalculator",
        PROFILE_NOTES to "com.redmola.calchider.DisguiseNotes",
        PROFILE_CLOCK to "com.redmola.calchider.DisguiseClock"
    )

    fun current(context: Context): String {
        val saved = prefs(context).getString(AppPreferences.KEY_DISGUISE, PROFILE_CALCULATOR)
        return if (PROFILES.any { it.first == saved }) saved ?: PROFILE_CALCULATOR else PROFILE_CALCULATOR
    }

    /**
     * Enables the alias for [profile] first and only then disables the others, without
     * killing the app. If the chosen alias cannot be enabled, the other aliases are left
     * untouched so the app never ends up without a launcher icon. Returns false on failure.
     */
    fun apply(context: Context, profile: String): Boolean {
        val chosen = if (PROFILES.any { it.first == profile }) profile else PROFILE_CALCULATOR
        val manager = context.packageManager
        val chosenAlias = PROFILES.first { it.first == chosen }.second
        val enabled = runCatching {
            val component = ComponentName(context, chosenAlias)
            if (manager.getComponentEnabledSetting(component) != PackageManager.COMPONENT_ENABLED_STATE_ENABLED) {
                manager.setComponentEnabledSetting(
                    component,
                    PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                    PackageManager.DONT_KILL_APP
                )
            }
        }.isSuccess
        if (!enabled) return false
        for ((key, alias) in PROFILES) {
            if (key == chosen) continue
            runCatching {
                val component = ComponentName(context, alias)
                if (manager.getComponentEnabledSetting(component) != PackageManager.COMPONENT_ENABLED_STATE_DISABLED) {
                    manager.setComponentEnabledSetting(
                        component,
                        PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                        PackageManager.DONT_KILL_APP
                    )
                }
            }
        }
        prefs(context).edit().putString(AppPreferences.KEY_DISGUISE, chosen).apply()
        return true
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(AppPreferences.FILE, Context.MODE_PRIVATE)
}
