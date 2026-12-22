/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.recorder.utils

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import android.net.Uri
import androidx.appcompat.app.AppCompatDelegate
import org.lineageos.recorder.models.Marker

class PreferencesManager(context: Context) {
    private val preferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    var onboardSettingsCounter: Int
        get() = preferences.getInt(PREF_ONBOARD_SETTINGS_COUNTER, 0)
        set(value) {
            preferences.edit()
                .putInt(PREF_ONBOARD_SETTINGS_COUNTER, value)
                .apply()
        }

    var onboardListCounter: Int
        get() = preferences.getInt(PREF_ONBOARD_SOUND_LIST_COUNTER, 0)
        set(value) {
            preferences.edit()
                .putInt(PREF_ONBOARD_SOUND_LIST_COUNTER, value)
                .apply()
        }

    var lastItemUri: Uri?
        get() {
            val uriStr = preferences.getString(PREF_LAST_SOUND, null)
            return if (uriStr == null) null else Uri.parse(uriStr)
        }
        set(value) {
            preferences.edit()
                .putString(PREF_LAST_SOUND, value?.toString())
                .apply()
        }

    /** Null uses the public Recordings directory; otherwise write directly into this SAF tree. */
    var storageTree: Uri?
        get() = preferences.getString("storage_tree", null)?.let(Uri::parse)
        set(value) { preferences.edit().putString("storage_tree", value?.toString()).apply() }

    var audioChannels: Int
        get() = preferences.getInt("audio_channels", 2).takeIf { it in 1..2 } ?: 2
        set(value) { preferences.edit().putInt("audio_channels", value.coerceIn(1, 2)).apply() }

    var bitRate: Int
        get() = preferences.getInt("aac_bitrate", 192000)
            .takeIf { it in SUPPORTED_BIT_RATES } ?: 192000
        set(value) {
            preferences.edit()
                .putInt("aac_bitrate", value.takeIf { it in SUPPORTED_BIT_RATES } ?: 192000)
                .apply()
        }

    var themeMode: Int
        get() {
            val saved = preferences.getInt("theme_mode", AppCompatDelegate.MODE_NIGHT_UNSPECIFIED)
            if (saved == AppCompatDelegate.MODE_NIGHT_NO || saved == AppCompatDelegate.MODE_NIGHT_YES) return saved
            // Convert the previous system option once, preserving its current appearance.
            val dark = Resources.getSystem().configuration.uiMode and
                Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
            return (if (dark) AppCompatDelegate.MODE_NIGHT_YES else AppCompatDelegate.MODE_NIGHT_NO).also {
                preferences.edit().putInt("theme_mode", it).apply()
            }
        }
        set(value) { preferences.edit().putInt("theme_mode", value).apply() }

    var renameAfterRecording: Boolean
        get() = preferences.getBoolean("rename_after_recording", false)
        set(value) { preferences.edit().putBoolean("rename_after_recording", value).apply() }

    var useEarpiece: Boolean
        get() = preferences.getBoolean("earpiece", false)
        set(value) { preferences.edit().putBoolean("earpiece", value).apply() }

    /** Pause recording when a call starts, if READ_PHONE_STATE was granted. */
    var pauseOnCall: Boolean
        get() = preferences.getBoolean("pause_on_call", false)
        set(value) { preferences.edit().putBoolean("pause_on_call", value).apply() }

    companion object {
        private const val PREFS = "preferences"
        private const val PREF_ONBOARD_SETTINGS_COUNTER = "onboard_settings"
        private const val PREF_ONBOARD_SOUND_LIST_COUNTER = "onboard_list"
        private const val PREF_LAST_SOUND = "sound_last_path"
        val SUPPORTED_BIT_RATES = listOf(64000, 128000, 192000)
    }

    fun getMarkers(uri: String): List<Marker> = runCatching {
        preferences.getString("markers:$uri", null)?.let(Marker::listFromJson).orEmpty()
    }.getOrDefault(emptyList())

    fun saveMarkers(uri: String, markers: List<Marker>) {
        preferences.edit().putString("markers:$uri", Marker.listToJson(markers)).apply()
    }

    fun removeMarkers(uri: String) {
        preferences.edit().remove("markers:$uri").apply()
    }

    var pendingRenameUri: String?
        get() = preferences.getString("pending_rename_uri", null)
        set(value) { preferences.edit().putString("pending_rename_uri", value).apply() }

    var fileNameTemplate: String
        get() {
            val saved = preferences.getString("filename_template", FileNameTemplate.DEFAULT).orEmpty()
            val migrated = FileNameTemplate.migrateDefault(saved)
            if (saved != migrated) preferences.edit().putString("filename_template", migrated).apply()
            return migrated
        }
        set(value) {
            preferences.edit()
                .putString("filename_template", FileNameTemplate.withoutLegacyLocation(value))
                .apply()
        }
}
