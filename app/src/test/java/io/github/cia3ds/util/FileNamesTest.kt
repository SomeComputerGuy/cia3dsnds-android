// SPDX-License-Identifier: GPL-3.0-only

package io.github.cia3ds.util

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FileNamesTest {

    @Test
    fun bundleNames() {
        assertTrue("game.bcci".isBundleName())
        assertTrue("GAME.BCCI".isBundleName())
        assertTrue("game.bcxi".isBundleName())
        assertTrue("game.BCIA".isBundleName())
        assertTrue("folder/game.bcci".isBundleName())
        assertFalse("game.bcci.bak".isBundleName())
        assertFalse("game.bcc".isBundleName())
        assertFalse("game.cci".isBundleName())
        assertFalse("bcci".isBundleName())
        assertFalse("".isBundleName())
    }

    @Test
    fun packRomNames() {
        assertTrue("game.cia".isPackRomName())
        assertTrue("GAME.CIA".isPackRomName())
        assertTrue("game.cci".isPackRomName())
        assertTrue("game.3ds".isPackRomName())
        assertTrue("game.cxi".isPackRomName())
        assertTrue("folder/GAME.CXI".isPackRomName())
        assertTrue("game.app".isPackRomName())
        assertFalse("game.bcci".isPackRomName())
        assertFalse("game.nds".isPackRomName())
        assertFalse("game.cia.bak".isPackRomName())
        assertFalse("game.zip".isPackRomName())
        assertFalse("".isPackRomName())
    }
}
