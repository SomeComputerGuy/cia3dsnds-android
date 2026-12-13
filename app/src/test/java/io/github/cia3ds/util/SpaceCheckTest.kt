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
        // Direct fd: measured 2.0x cache + 1.0x destination.
        assertEquals(3.0, spaceHeadroomMultiplier(isNds = false), 0.0)
        // Pipe-backed fd: the native side stages (and retains)
        // one whole input copy in cache on top of that peak.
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
        // The pipe stage is the same copy those bases count, not
        // an extra one.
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

    // --- spaceFlagsForVerdict: the verdict-to-charge mapping ---

    private fun ndsInfo(isTwlCia: Boolean) = NdsInfo(
        family = NdsFamily.Nds,
        secure = NdsAreaState.Unknown,
        modcrypt = NdsAreaState.Unknown,
        trimAvailable = false,
        isTwlCia = isTwlCia,
    )

    @Test
    fun settledVerdictsChargeWhatTheySettledAs() {
        // A 3DS (NotNds) verdict: plain base either name.
        assertEquals(false to false, spaceFlagsForVerdict(NdsVerdict.NotNds, isCiaName = true))
        assertEquals(false to false, spaceFlagsForVerdict(NdsVerdict.NotNds, isCiaName = false))
        // A full sniff's info carries isTwlCia, whichever the name.
        assertEquals(
            true to true,
            spaceFlagsForVerdict(NdsVerdict.Nds(ndsInfo(isTwlCia = true)), isCiaName = true),
        )
        assertEquals(
            true to false,
            spaceFlagsForVerdict(NdsVerdict.Nds(ndsInfo(isTwlCia = false)), isCiaName = false),
        )
        // A prefix-settled Nds carries no info: the .cia name is
        // its only signal and charges as DSiWare.
        assertEquals(true to true, spaceFlagsForVerdict(NdsVerdict.Nds(), isCiaName = true))
        assertEquals(true to false, spaceFlagsForVerdict(NdsVerdict.Nds(), isCiaName = false))
    }

    @Test
    fun unknownChargesFalseToFalseWhateverTheName() {
        // Unknown must not charge a .cia name as DSiWare: the TWL
        // base would suppress the staging extra and the callers'
        // staging probe, undercharging a pipe-backed plain .cia
        // (settled peak 4.0x) at 3.0x. False-to-false keeps the
        // probe eligible: 3.0x direct, the true 4.0x worst case
        // when staging.
        assertEquals(
            false to false,
            spaceFlagsForVerdict(NdsVerdict.Unknown, isCiaName = true),
        )
        assertEquals(
            false to false,
            spaceFlagsForVerdict(NdsVerdict.Unknown, isCiaName = false),
        )
        val (isNds, isTwlCia) = spaceFlagsForVerdict(NdsVerdict.Unknown, isCiaName = true)
        assertEquals(
            3.0,
            spaceHeadroomMultiplier(isNds = isNds, isTwlCia = isTwlCia),
            0.0,
        )
        assertEquals(
            4.0,
            spaceHeadroomMultiplier(
                isNds = isNds, isTwlCia = isTwlCia, needsStaging = true,
            ),
            0.0,
        )
    }

    @Test
    fun enormousPairSaturatesToLowNotUnknown() {
        // Same-volume pool: the summed need saturates at
        // Long.MAX_VALUE instead of wrapping negative into the
        // Unknown reading, so a forged enormous charge refuses.
        val volumes = SpaceVolumes(
            SpaceVolume(1000L, 1L),
            SpaceVolume(1000L, 1L),
        )
        assertEquals(
            SpaceCheckResult.Low(1000L, Long.MAX_VALUE),
            volumes.checkFreeSpace(Long.MAX_VALUE, Long.MAX_VALUE),
        )
    }

    @Test
    fun unmeasuredSideWithAChargeReadsUnknown() {
        // A failed refresh downgrades its side to null: with a
        // nonzero charge on that side the summed total must not
        // be charged against the one known pool.
        val noDest = SpaceVolumes(SpaceVolume(10_000L, 1L), null)
        assertEquals(
            SpaceCheckResult.Unknown,
            noDest.checkFreeSpace(8_000L, 4_000L),
        )
        val noCache = SpaceVolumes(null, SpaceVolume(10_000L, 2L))
        assertEquals(
            SpaceCheckResult.Unknown,
            noCache.checkFreeSpace(8_000L, 4_000L),
        )
        // A missing side carrying no charge needs no measurement:
        // the known pool gates the total (here, cache only).
        assertEquals(
            SpaceCheckResult.Ok(10_000L, 4_000L),
            noDest.checkFreeSpace(4_000L, 0L),
        )
        assertEquals(
            SpaceCheckResult.Low(10_000L, 12_000L),
            noDest.checkFreeSpace(12_000L, 0L),
        )
    }

    @Test
    fun chargedSideWithAnUnreadFsidReadsUnknown() {
        // Both pools measured, one fsid unreadable: the summed
        // total must not be charged against the smaller pool,
        // which would refuse a job distinct volumes each fit.
        val noCacheFsid = SpaceVolumes(
            SpaceVolume(4_000L, null),
            SpaceVolume(10_000L, 2L),
        )
        assertEquals(
            SpaceCheckResult.Unknown,
            noCacheFsid.checkFreeSpace(4_000L, 4_000L),
        )
        val noDestFsid = SpaceVolumes(
            SpaceVolume(10_000L, 1L),
            SpaceVolume(4_000L, null),
        )
        assertEquals(
            SpaceCheckResult.Unknown,
            noDestFsid.checkFreeSpace(4_000L, 4_000L),
        )
        // An uncharged side's unread fsid needs no measurement:
        // the known pool gates the total, as for a null volume.
        assertEquals(
            SpaceCheckResult.Ok(4_000L, 4_000L),
            noDestFsid.checkFreeSpace(4_000L, 0L),
        )
        assertEquals(
            SpaceCheckResult.Low(4_000L, 12_000L),
            noCacheFsid.checkFreeSpace(0L, 12_000L),
        )
    }
}
