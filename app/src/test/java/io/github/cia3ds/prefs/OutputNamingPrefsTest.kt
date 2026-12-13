// SPDX-License-Identifier: GPL-3.0-only

package io.github.cia3ds.prefs

import io.github.cia3ds.jni.OutputFormat
import org.junit.Assert.assertEquals
import org.junit.Test

class OutputNamingPrefsTest {

    @Test
    fun insertedNameIsNotRescannedForTokens() {
        // A file literally named "{format}" is data, not template:
        // the default template must keep it intact instead of
        // substituting the token inside the inserted name.
        assertEquals(
            "{format}-decrypted.cia",
            applyTemplate("{name}-decrypted", "{format}", "decrypted", OutputFormat.Cia),
        )
        assertEquals(
            "a{format}b-cia.cia",
            applyTemplate("{name}-{format}", "a{format}b", "decrypted", OutputFormat.Cia),
        )
        assertEquals(
            "{name}-decrypted.cia",
            applyTemplate("{name}-decrypted", "{name}", "decrypted", OutputFormat.Cia),
        )
    }

    @Test
    fun templateTokensStillSubstituteAndTrailingExtensionStrips() {
        assertEquals(
            "Game-decrypted.cia",
            applyTemplate("{name}-decrypted", "Game", "decrypted", OutputFormat.Cia),
        )
        assertEquals(
            "Game.cia",
            applyTemplate("{name}.{format}", "Game", "decrypted", OutputFormat.Cia),
        )
        assertEquals(
            "Game.cia",
            applyTemplate("{name}.cia", "Game", "decrypted", OutputFormat.Cia),
        )
    }

    @Test
    fun builtNameStripsSeparatorsAndControls() {
        // A picked display name (or template) carrying a path
        // separator or a control character must not reach SAF
        // createFile verbatim.
        assertEquals(
            "ab-decrypted.cia",
            applyTemplate("{name}-decrypted", "a/b", "decrypted", OutputFormat.Cia),
        )
        assertEquals(
            "ab-decrypted.cia",
            applyTemplate("{name}-decrypted", "a\\b", "decrypted", OutputFormat.Cia),
        )
        assertEquals(
            "ab-decrypted.cia",
            applyTemplate("{name}-decrypted", "a\nb", "decrypted", OutputFormat.Cia),
        )
    }

    @Test
    fun builtNameCapsAt255Utf8BytesAndGuardsDotSegments() {
        // Stem + ".cia" fits 255 UTF-8 bytes: a 300-byte stem caps
        // at 251 bytes beside the 4-byte extension.
        assertEquals(
            "a".repeat(251) + ".cia",
            applyTemplate("{name}", "a".repeat(300), "decrypted", OutputFormat.Cia),
        )
        // A stem that is only a dot segment (or blank once
        // stripped) falls back to the caller's fallback stem
        // instead of naming the output ".".
        assertEquals(
            "fallback.cia",
            applyTemplate("{name}", "..", "fallback", OutputFormat.Cia),
        )
        assertEquals(
            "fallback.cia",
            applyTemplate("{name}", ".", "fallback", OutputFormat.Cia),
        )
        assertEquals(
            "fallback.cia",
            applyTemplate("{name}", "", "fallback", OutputFormat.Cia),
        )
    }
}
