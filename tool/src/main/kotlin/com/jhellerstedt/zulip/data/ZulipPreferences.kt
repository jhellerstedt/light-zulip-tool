package com.jhellerstedt.zulip.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.jhellerstedt.zulip.util.ScrollWheelMode
import com.jhellerstedt.zulip.util.scrollWheelMode
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

class ZulipPreferences(
    private val dataStore: DataStore<Preferences>,
) {
    val showNotificationAsterisk: Flow<Boolean> =
        dataStore.data.map { prefs -> prefs[SHOW_NOTIFICATION_ASTERISK] ?: true }

    val scrollWheelMode: Flow<ScrollWheelMode> =
        dataStore.data.map { prefs -> scrollWheelMode(prefs[SCROLL_WHEEL]) }

    suspend fun setShowNotificationAsterisk(enabled: Boolean) {
        dataStore.edit { prefs ->
            prefs[SHOW_NOTIFICATION_ASTERISK] = enabled
        }
    }

    suspend fun setScrollWheelMode(mode: ScrollWheelMode) {
        dataStore.edit { prefs ->
            prefs[SCROLL_WHEEL] = mode.storedValue
        }
    }

    private companion object {
        val SHOW_NOTIFICATION_ASTERISK = booleanPreferencesKey("notification_asterisk")
        val SCROLL_WHEEL = stringPreferencesKey("scroll_wheel")
    }
}
