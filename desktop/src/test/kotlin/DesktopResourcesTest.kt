package io.github.cia3ds.desktop

import io.github.cia3ds.R
import io.github.cia3ds.ResourceNames
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DesktopResourcesTest {
    @Test
    fun everyResourceLoads() {
        ResourceNames.string.indices.forEach {
            assertFalse(ResourceNames.string[it], DesktopResources.string(it).contains("\\"))
        }
        ResourceNames.plurals.indices.forEach { DesktopResources.plural(it, 2, 2, 2, 2) }
        ResourceNames.drawable.forEach { assertTrue(DesktopResources.drawableBytes(it).isNotEmpty()) }
    }

    @Test
    fun formatsArguments() {
        assertEquals("CIA/NDS Decryptor", DesktopResources.string(R.string.app_name))
    }
}
