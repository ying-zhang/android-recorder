/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.recorder.utils

import android.Manifest.permission
import android.app.Activity
import android.content.DialogInterface
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.annotation.StringRes
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.lineageos.recorder.R

class PermissionManager(private val activity: Activity) {
    /**
     * Recording only requires the microphone. Notifications and phone state are optional
     * enhancements and must never block recording.
     */
    fun requestEssentialPermissions(): Boolean {
        if (hasRecordAudioPermission()) {
            return false
        }
        activity.requestPermissions(arrayOf(permission.RECORD_AUDIO), REQUEST_CODE)
        return true
    }

    fun requestPhonePermission() {
        if (!hasPhoneReadStatusPermission()) {
            activity.requestPermissions(arrayOf(permission.READ_PHONE_STATE), REQUEST_CODE_PHONE)
        }
    }

    fun hasEssentialPermissions(): Boolean = hasRecordAudioPermission()

    fun hasRecordAudioPermission(): Boolean {
        return activity.checkSelfPermission(permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
    }

    fun hasPhoneReadStatusPermission(): Boolean {
        return activity.checkSelfPermission(permission.READ_PHONE_STATE) ==
                PackageManager.PERMISSION_GRANTED
    }

    fun onEssentialPermissionsDenied() {
        if (activity.shouldShowRequestPermissionRationale(permission.RECORD_AUDIO)) {
            showPermissionRationale(R.string.dialog_permissions_mic) {
                requestEssentialPermissions()
            }
        } else {
            showPermissionError(R.string.snack_permissions_no_permission)
        }
    }

    fun onPhonePermissionDenied() {
        if (activity.shouldShowRequestPermissionRationale(permission.READ_PHONE_STATE)) {
            showPermissionRationale(R.string.dialog_permissions_phone) {
                requestPhonePermission()
            }
        } else {
            showPermissionError(R.string.snack_permissions_phone_denied)
        }
    }

    private fun showPermissionRationale(
        @StringRes messageRes: Int,
        requestAgain: Runnable
    ) {
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.dialog_permissions_title)
            .setMessage(messageRes)
            .setPositiveButton(
                R.string.dialog_permissions_ask
            ) { dialog: DialogInterface, _: Int ->
                dialog.dismiss()
                requestAgain.run()
            }
            .setNegativeButton(R.string.dialog_permissions_dismiss, null)
            .show()
    }

    private fun showPermissionError(@StringRes messageRes: Int) {
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.dialog_permissions_title)
            .setMessage(messageRes)
            .setPositiveButton(R.string.dialog_permissions_open_settings) { _, _ ->
                openAppSettings()
            }
            .setNegativeButton(R.string.dialog_permissions_dismiss, null)
            .show()
    }

    private fun openAppSettings() {
        val intent = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", activity.packageName, null),
        )
        activity.startActivity(intent)
    }

    companion object {
        const val REQUEST_CODE = 440
        const val REQUEST_CODE_PHONE = 441
    }
}
