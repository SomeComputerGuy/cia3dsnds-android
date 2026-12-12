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
            applyTemplate("{name}-decrypted", "{format}", OutputFormat.Cia),
        )
        assertEquals(
            "a{format}b-cia.cia",
            applyTemplate("{name}-{format}", "a{format}b", OutputFormat.Cia),
        )
        assertEquals(
            "{name}-decrypted.cia",
            applyTemplate("{name}-decrypted", "{name}", OutputFormat.Cia),
        )
    }

    @Test
    fun templateTokensStillSubstituteAndTrailingExtensionStrips() {
        assertEquals(
            "Game-decrypted.cia",
            applyTemplate("{name}-decrypted", "Game", OutputFormat.Cia),
        )
        assertEquals(
            "Game.cia",
            applyTemplate("{name}.{format}", "Game", OutputFormat.Cia),
        )
        assertEquals(
            "Game.cia",
            applyTemplate("{name}.cia", "Game", OutputFormat.Cia),
        )
    }

    @Test
    fun builtNameStripsSeparatorsAndControls() {
        // A picked display name (or template) carrying a path
        // separator or a control character must not reach SAF
        // createFile verbatim.
        assertEquals(
            "ab-decrypted.cia",
            applyTemplate("{name}-decrypted", "a/b", OutputFormat.Cia),
        )
        assertEquals(
            "ab-decrypted.cia",
            applyTemplate("{name}-decrypted", "a\\b", OutputFormat.Cia),
        )
        assertEquals(
            "ab-decrypted.cia",
            applyTemplate("{name}-decrypted", "a\nb", OutputFormat.Cia),
        )
    }

    @Test
    fun builtNameCapsAt255Utf8BytesAndGuardsDotSegments() {
        // Stem + ".cia" fits 255 UTF-8 bytes: a 300-byte stem caps
        // at 251 bytes beside the 4-byte extension.
        assertEquals(
            "a".repeat(251) + ".cia",
            applyTemplate("{name}", "a".repeat(300), OutputFormat.Cia),
        )
        // A stem that is only a dot segment (or blank once
        // stripped) falls back instead of naming the output ".".
        assertEquals(
            "decrypted.cia",
            applyTemplate("{name}", "..", OutputFormat.Cia),
        )
        assertEquals(
            "decrypted.cia",
            applyTemplate("{name}", ".", OutputFormat.Cia),
        )
    }
}
