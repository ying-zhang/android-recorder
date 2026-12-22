/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.recorder.utils

import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Renders user-configurable (e.g. Chinese) recording file name templates.
 *
 * Supported placeholders: {yy} {yyyy} {MM} {dd} {HH} {mm} {ss} {EEE}
 * Example: "{yy}{MM}{dd}_{HH}{mm}{ss}_{EEE}" -> "261222_090507_周二"
 */
object FileNameTemplate {
    const val DEFAULT = "{yy}{MM}{dd}_{HH}{mm}{ss}_{EEE}"

    private val YEAR = DateTimeFormatter.ofPattern("yyyy", Locale.ROOT)
    private val SHORT_YEAR = DateTimeFormatter.ofPattern("yy", Locale.ROOT)
    private val WEEKDAYS = listOf("周一", "周二", "周三", "周四", "周五", "周六", "周日")
    private val MONTH = DateTimeFormatter.ofPattern("MM", Locale.ROOT)
    private val DAY = DateTimeFormatter.ofPattern("dd", Locale.ROOT)
    private val HOUR = DateTimeFormatter.ofPattern("HH", Locale.ROOT)
    private val MINUTE = DateTimeFormatter.ofPattern("mm", Locale.ROOT)
    private val SECOND = DateTimeFormatter.ofPattern("ss", Locale.ROOT)

    private val INVALID_CHARS = Regex("[\\\\/:*?\"<>|%$\\x00-\\x1F]")

    fun render(
        template: String,
        now: LocalDateTime,
        fallbackName: String,
    ): String {
        val source = withoutLegacyLocation(template)
        val rendered = source
            .replace("{yyyy}", now.format(YEAR))
            .replace("{yy}", now.format(SHORT_YEAR))
            .replace("{EEE}", WEEKDAYS[now.dayOfWeek.value - 1])
            .replace("{MM}", now.format(MONTH))
            .replace("{dd}", now.format(DAY))
            .replace("{HH}", now.format(HOUR))
            .replace("{mm}", now.format(MINUTE))
            .replace("{ss}", now.format(SECOND))

        return sanitize(rendered).ifBlank { sanitize(fallbackName).ifBlank { "Recording" } }
    }

    /** Retire old location tokens without renaming files or discarding other custom text. */
    fun withoutLegacyLocation(template: String): String {
        if (!template.contains("{loc}")) return template.ifBlank { DEFAULT }
        return template.replace(Regex("""[_ -]*\{loc\}[_ -]*"""), "_")
            .trim('_', ' ', '-').ifBlank { DEFAULT }
    }

    /** Upgrade only the previous exact default; preserve other custom naming choices. */
    fun migrateDefault(template: String): String {
        val cleaned = withoutLegacyLocation(template)
        return if (cleaned == "{yyyy}{MM}{dd}_{HH}{mm}{ss}") DEFAULT else cleaned
    }

    /** Removes characters that are invalid in file names or format strings. */
    fun sanitize(name: String): String = name
        .replace(INVALID_CHARS, "_")
        .trim()
        .trim('.')
        .take(100)
}
