/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.recorder

import android.content.DialogInterface
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.viewModels
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.launch
import org.lineageos.recorder.utils.PreferencesManager
import org.lineageos.recorder.viewmodels.RecordingsViewModel

class DeleteLastActivity : ComponentActivity() {
    // View models
    private val model: RecordingsViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        setFinishOnTouchOutside(true)

        val preferences = PreferencesManager(this)
        val uri = preferences.lastItemUri ?: run {
            finish()
            return
        }

        var handled = false
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.delete_title)
            .setMessage(R.string.move_to_recently_deleted)
            .setPositiveButton(R.string.delete, null as DialogInterface.OnClickListener?)
            .setNegativeButton(R.string.cancel, null)
            .setOnDismissListener {
                if (!handled) {
                    finish()
                }
            }
            .create()
        dialog.show()
        dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE)?.setOnClickListener { button ->
            button.isEnabled = false
            lifecycleScope.launch {
                val ok = model.deleteRecordings(uri)
                if (ok && preferences.lastItemUri == uri) {
                    preferences.lastItemUri = null
                }
                Toast.makeText(
                    this@DeleteLastActivity,
                    if (ok) R.string.recording_moved_to_trash else R.string.delete_failed,
                    Toast.LENGTH_SHORT,
                ).show()
                handled = true
                dialog.dismiss()
                finish()
            }
        }
    }
}
