/* SPDX-License-Identifier: Apache-2.0 */
package org.lineageos.recorder

import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.provider.DocumentsContract
import android.text.TextUtils
import android.util.TypedValue
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.view.ViewCompat
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.textfield.TextInputEditText
import org.lineageos.recorder.utils.PermissionManager
import org.lineageos.recorder.utils.PreferencesManager

/** A regular settings page. Each change is saved immediately, including before theme recreation. */
class SettingsActivity : AppCompatActivity(R.layout.activity_settings) {
    private val preferences by lazy { PreferencesManager(this) }
    private val permissions by lazy { PermissionManager(this) }
    private lateinit var folderRow: View
    private lateinit var callSwitch: MaterialSwitch

    private val chooseFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            runCatching {
                contentResolver.takePersistableUriPermission(uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                preferences.storageTree = uri
                updateFolder()
            }.onFailure { Toast.makeText(this, R.string.settings_folder_failed, Toast.LENGTH_LONG).show() }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val root = findViewById<android.view.View>(R.id.settingsRoot)
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsetsCompat.CONSUMED
        }
        ViewCompat.requestApplyInsets(root)
        findViewById<MaterialToolbar>(R.id.toolbar).setNavigationOnClickListener { finish() }

        val appearance = section(R.string.settings_appearance)
        val modes = intArrayOf(AppCompatDelegate.MODE_NIGHT_NO, AppCompatDelegate.MODE_NIGHT_YES)
        choice(appearance, R.string.settings_theme_mode, R.array.recorder_theme_modes,
            modes.indexOf(preferences.themeMode).coerceAtLeast(0)) { index ->
            preferences.themeMode = modes[index]
            AppCompatDelegate.setDefaultNightMode(modes[index])
        }
        val recording = section(R.string.settings_recording)
        row(recording, R.string.settings_quality_summary).apply {
            summary.visibility = View.GONE
            minimumHeight = dp(56)
        }
        choice(recording, R.string.settings_channels, R.array.recorder_channels,
            preferences.audioChannels - 1) { preferences.audioChannels = it + 1 }
        val rates = PreferencesManager.SUPPORTED_BIT_RATES
        choice(recording, R.string.settings_bitrate, R.array.recorder_bitrates,
            rates.indexOf(preferences.bitRate).coerceAtLeast(0)) { preferences.bitRate = rates[it] }
        callSwitch = toggle(recording, R.string.settings_pause_on_call_title,
            preferences.pauseOnCall && permissions.hasPhoneReadStatusPermission(),
            R.string.settings_pause_on_call_summary) { enabled ->
            if (enabled && !permissions.hasPhoneReadStatusPermission()) {
                callSwitch.isChecked = false
                permissions.requestPhonePermission()
            } else preferences.pauseOnCall = enabled
        }

        val storage = section(R.string.settings_storage)
        folderRow = row(storage, R.string.settings_storage_folder).apply {
            onClick {
                MaterialAlertDialogBuilder(this@SettingsActivity).setTitle(R.string.settings_storage_folder)
                    .setItems(R.array.recorder_folder_actions) { _, index ->
                        if (index == 0) {
                            preferences.storageTree = null
                            updateFolder()
                        } else chooseFolder.launch(preferences.storageTree)
                    }.show()
            }
        }
        updateFolder()
        toggle(storage, R.string.settings_rename_after_recording, preferences.renameAfterRecording) {
            preferences.renameAfterRecording = it
        }
        row(storage, R.string.settings_filename_template).apply {
            summary.text = preferences.fileNameTemplate
            summary.maxLines = 2
            summary.ellipsize = TextUtils.TruncateAt.END
            onClick { editTemplate(this) }
        }
        val playback = section(R.string.settings_playback)
        toggle(playback, R.string.settings_use_earpiece_title, preferences.useEarpiece,
            R.string.settings_use_earpiece_summary) { preferences.useEarpiece = it }
    }

    private fun updateFolder() {
        val name = preferences.storageTree?.let { uri ->
            runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrDefault(uri.toString())
        } ?: "Recordings"
        folderRow.summary.text = name
    }

    private fun section(title: Int): LinearLayout {
        val sections = findViewById<LinearLayout>(R.id.settingsSections)
        sections.addView(TextView(this).apply {
            setText(title)
            textSize = 14f
            setTextColor(MaterialColors.getColor(this, com.google.android.material.R.attr.colorPrimary))
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(24), dp(24), dp(24), dp(8))
            ViewCompat.setAccessibilityHeading(this, true)
        })
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        sections.addView(content, LinearLayout.LayoutParams(-1, -2))
        return content
    }

    private val View.summary: TextView
        get() = findViewById(R.id.settingSummary)

    private fun row(parent: LinearLayout, title: Int): View =
        layoutInflater.inflate(R.layout.settings_row, parent, false).also {
            it.findViewById<TextView>(R.id.settingTitle).setText(title)
            parent.addView(it)
        }

    private fun View.onClick(action: () -> Unit) {
        val background = TypedValue()
        theme.resolveAttribute(androidx.appcompat.R.attr.selectableItemBackground, background, true)
        setBackgroundResource(background.resourceId)
        isFocusable = true
        ViewCompat.setScreenReaderFocusable(this, true)
        setOnClickListener { action() }
    }

    private fun choice(parent: LinearLayout, title: Int, options: Int, selected: Int, onChange: (Int) -> Unit) {
        val labels = resources.getStringArray(options)
        var current = selected
        val row = row(parent, title)
        row.summary.text = labels[current]
        row.onClick {
            MaterialAlertDialogBuilder(this).setTitle(title)
                .setSingleChoiceItems(labels, current) { dialog, index ->
                    current = index
                    row.summary.text = labels[index]
                    dialog.dismiss()
                    onChange(index)
                }.show()
        }
    }

    private fun toggle(parent: LinearLayout, title: Int, checked: Boolean,
        summary: Int = 0, onChange: (Boolean) -> Unit): MaterialSwitch {
        val row = row(parent, title)
        if (summary == 0) {
            row.summary.visibility = View.GONE
            row.minimumHeight = dp(64)
        } else row.summary.setText(summary)
        val toggle = row.findViewById<MaterialSwitch>(R.id.settingSwitch).apply {
            visibility = View.VISIBLE
            isChecked = checked
            isSaveEnabled = false
            setOnCheckedChangeListener { _, enabled -> onChange(enabled) }
        }
        row.onClick { toggle.toggle() }
        ViewCompat.setAccessibilityDelegate(row, object : AccessibilityDelegateCompat() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfoCompat) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = android.widget.Switch::class.java.name
                info.isCheckable = true
                info.isChecked = toggle.isChecked
            }
        })
        return toggle
    }

    private fun editTemplate(row: View) {
        val editor = layoutInflater.inflate(R.layout.settings_template_editor, null)
        val input = editor.findViewById<TextInputEditText>(R.id.templateInput)
        input.setText(preferences.fileNameTemplate)
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.settings_filename_template)
            .setView(editor)
            .setPositiveButton(R.string.save) { _, _ ->
                preferences.fileNameTemplate = input.text.toString()
                row.summary.text = preferences.fileNameTemplate
            }
            .setNeutralButton(R.string.settings_restore_default) { _, _ ->
                preferences.fileNameTemplate = ""
                row.summary.text = preferences.fileNameTemplate
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, results: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, results)
        when (requestCode) {
            PermissionManager.REQUEST_CODE_PHONE -> {
                callSwitch.isChecked = this.permissions.hasPhoneReadStatusPermission()
                if (!callSwitch.isChecked) this.permissions.onPhonePermissionDenied()
            }
        }
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
}
