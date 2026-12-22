/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.recorder

import android.app.Application
import androidx.appcompat.app.AppCompatDelegate
import com.google.android.material.color.DynamicColors
import org.lineageos.recorder.utils.PreferencesManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.lineageos.recorder.repository.RecordingsRepository

class RecorderApplication : Application() {
    private val recoveryScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    override fun onCreate() {
        super.onCreate()
        AppCompatDelegate.setDefaultNightMode(PreferencesManager(this).themeMode)
        DynamicColors.applyToActivitiesIfAvailable(this)
        recoveryScope.launch { RecordingsRepository.recoverPending(this@RecorderApplication) }
    }
}
