package org.lineageos.recorder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.lineageos.recorder.utils.FileNameTemplate
import java.time.LocalDateTime

class FileNameTemplateTest {
    private val time = LocalDateTime.of(2026, 12, 22, 9, 5, 7)

    @Test fun defaultTemplateIncludesShortYearAndChineseWeekday() {
        val name = FileNameTemplate.render(FileNameTemplate.DEFAULT, time, "录音")
        assertEquals("261222_090507_周二", name)
    }

    @Test fun customFourDigitYearRemainsSupported() {
        val name = FileNameTemplate.render("会议_{yyyy}{MM}{dd}", time, "录音")
        assertEquals("会议_20261222", name)
    }

    @Test fun sanitizeRejectsPathTraversalAndSeparators() {
        val sanitized = FileNameTemplate.sanitize("../a/b\\c")
        assertTrue(!sanitized.contains('/'))
        assertTrue(!sanitized.contains('\\'))
        assertTrue(!sanitized.contains(".."))
    }

    @Test fun emptyTemplateFallsBackToDefault() {
        assertEquals(
            "261222_090507_周二",
            FileNameTemplate.render("", time, "录音"),
        )
    }
    @Test fun legacyLocationTokensAreRemovedFromDefaultsAndCustomNames() {
        assertEquals(FileNameTemplate.DEFAULT, FileNameTemplate.migrateDefault("{loc}_{yyyy}{MM}{dd}_{HH}{mm}{ss}"))
        assertEquals(FileNameTemplate.DEFAULT, FileNameTemplate.migrateDefault("{yyyy}{MM}{dd}_{HH}{mm}{ss}_{loc}"))
        assertEquals("会议_{yyyy}{MM}{dd}", FileNameTemplate.withoutLegacyLocation("会议_{loc}_{yyyy}{MM}{dd}"))
        assertEquals("261222_090507_周二", FileNameTemplate.render("{loc}", time, "录音"))
    }
    @Test fun everyWeekdayIsChineseRegardlessOfSystemLocale() {
        val previous = java.util.Locale.getDefault()
        try {
            java.util.Locale.setDefault(java.util.Locale.US)
            val monday = LocalDateTime.of(2026, 12, 21, 9, 5, 7)
            listOf("周一", "周二", "周三", "周四", "周五", "周六", "周日").forEachIndexed { index, day ->
                assertEquals(day, FileNameTemplate.render("{EEE}", monday.plusDays(index.toLong()), "录音"))
            }
            assertEquals("270101_000000_周五", FileNameTemplate.render(FileNameTemplate.DEFAULT,
                LocalDateTime.of(2027, 1, 1, 0, 0), "录音"))
        } finally { java.util.Locale.setDefault(previous) }
    }
    @Test fun previousTimestampDefaultMigratesButOtherCustomTemplatesRemain() {
        assertEquals(FileNameTemplate.DEFAULT, FileNameTemplate.migrateDefault("{yyyy}{MM}{dd}_{HH}{mm}{ss}"))
        assertEquals("会议_{yyyy}{MM}{dd}", FileNameTemplate.migrateDefault("会议_{yyyy}{MM}{dd}"))
    }
}
