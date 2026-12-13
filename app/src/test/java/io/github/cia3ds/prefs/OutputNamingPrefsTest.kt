// SPDX-License-Identifier: GPL-3.0-only

package io.github.cia3ds.prefs

import io.github.cia3ds.jni.OutputFormat
import org.junit.Assert.assertEquals
import org.junit.Test

class OutputNamingPrefsTest {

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
        assertEquals(
            "a".repeat(251) + ".cia",
            applyTemplate("{name}", "a".repeat(300), OutputFormat.Cia),
        )
        assertEquals(
            "decrypted.cia",
            applyTemplate("{name}", "..", OutputFormat.Cia),
        )
        assertEquals(
            "decrypted.cia",
            applyTemplate("{name}", ".", OutputFormat.Cia),
        )
        assertEquals(
            "decrypted.cia",
            applyTemplate("{name}", "", OutputFormat.Cia),
        )
    }
}
