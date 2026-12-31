package com.prism.music.ui.tv.modules

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext

/**
 * Preferences for optional fork-only TV modules. Kept apart from the upstream
 * SettingsRepository, Look/sync exports and the phone's settings.
 */
private const val FILE = "prism-tv-modules"

private fun preferences(context: Context): SharedPreferences =
    context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

fun isTvModuleEnabled(context: Context, key: String): Boolean =
    preferences(context).getBoolean(key, false)

fun setTvModuleEnabled(context: Context, key: String, enabled: Boolean) {
    preferences(context).edit().putBoolean(key, enabled).apply()
}

/** Observe only the requested toggle, for as long as its TV composition is alive. */
@Composable
fun rememberTvModuleEnabled(key: String): Boolean {
    val context = LocalContext.current
    val prefs = remember(context) { preferences(context) }
    var enabled by remember(prefs, key) { mutableStateOf(prefs.getBoolean(key, false)) }
    DisposableEffect(prefs, key) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, changed ->
            if (changed == key || changed == null) enabled = prefs.getBoolean(key, false)
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        // Also cover a write between composition and registering the listener.
        enabled = prefs.getBoolean(key, false)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    return enabled
}
