// SPDX-License-Identifier: GPL-3.0-only

package io.github.cia3ds.util

import io.github.cia3ds.jni.NdsAreaState
import io.github.cia3ds.jni.NdsFamily
import io.github.cia3ds.jni.NdsInfo
import io.github.cia3ds.jni.NdsVerdict
import org.junit.Assert.assertEquals
import org.junit.Test

class SpaceCheckTest {

    @Test
    fun plainPipeInputIsChargedItsStagedCopy() {
        assertEquals(3.0, spaceHeadroomMultiplier(isNds = false), 0.0)
        assertEquals(
            4.0,
            spaceHeadroomMultiplier(isNds = false, needsStaging = true),
            0.0,
        )
        assertEquals(
            3000L to 1000L,
            spaceChargeBytes(1000L, isNds = false, needsStaging = true),
        )
    }

    @Test
    fun ndsAndTwlBasesAlreadyCountTheirStagedCopy() {
        assertEquals(
            2.5,
            spaceHeadroomMultiplier(isNds = true, needsStaging = true),
            0.0,
        )
        assertEquals(
            3.0,
            spaceHeadroomMultiplier(
                isNds = true, isTwlCia = true, needsStaging = true,
            ),
            0.0,
        )
    }

    @Test
    fun zipTempAddsInEveryBranchAtPreExtractPeak() {
        assertEquals(
            4.0,
            spaceHeadroomMultiplier(isNds = false, zipTemp = true),
            0.0,
        )
        assertEquals(
            3.5,
            spaceHeadroomMultiplier(isNds = true, zipTemp = true),
            0.0,
        )
    }

    @Test
    fun unknownInputSizeChargesNothing() {
        assertEquals(
            0L to 0L,
            spaceChargeBytes(-1L, isNds = false, needsStaging = true),
        )
    }

    private fun ndsInfo(isTwlCia: Boolean) = NdsInfo(
        family = NdsFamily.Nds,
        secure = NdsAreaState.Unknown,
        modcrypt = NdsAreaState.Unknown,
        trimAvailable = false,
        isTwlCia = isTwlCia,
    )

    @Test
    fun settledVerdictsChargeWhatTheySettledAs() {
        assertEquals(false to false, spaceFlagsForVerdict(NdsVerdict.NotNds, isCiaName = true))
        assertEquals(false to false, spaceFlagsForVerdict(NdsVerdict.NotNds, isCiaName = false))
        assertEquals(
            true to true,
            spaceFlagsForVerdict(NdsVerdict.Nds(ndsInfo(isTwlCia = true)), isCiaName = true),
        )
        assertEquals(
            true to false,
            spaceFlagsForVerdict(NdsVerdict.Nds(ndsInfo(isTwlCia = false)), isCiaName = false),
        )
        assertEquals(true to true, spaceFlagsForVerdict(NdsVerdict.Nds(), isCiaName = true))
        assertEquals(true to false, spaceFlagsForVerdict(NdsVerdict.Nds(), isCiaName = false))
    }

    @Test
    fun unknownChargesFalseToFalseWhateverTheName() {
        assertEquals(
            false to false,
            spaceFlagsForVerdict(NdsVerdict.Unknown, isCiaName = true),
        )
        assertEquals(
            false to false,
            spaceFlagsForVerdict(NdsVerdict.Unknown, isCiaName = false),
        )
    }
}
