// SPDX-License-Identifier: GPL-3.0-only

package io.github.cia3ds.service

import android.net.FakeUri
import android.net.Uri
import io.github.cia3ds.jni.OutputFormat
import io.github.cia3ds.util.ArchiveKind
import io.github.cia3ds.util.StagedArchiveSession
import io.github.cia3ds.util.isNoSpaceError
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PackJobTest {

    // The Android stub jar throws on every Uri factory and
    // constructor, and Uri itself is abstract (so it cannot be
    // allocated directly): the charges only ever read a part's
    // sizes/kind, never call into the Uri, so the tests allocate
    // a constructor-free FakeUri token (android.net test fake)
    // to build requests on the JVM.
    private fun dummyUri(): Uri {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val theUnsafe = unsafeClass.getDeclaredField("theUnsafe")
            .apply { isAccessible = true }
        val unsafe = theUnsafe.get(null)
        val allocate = unsafeClass.getMethod(
            "allocateInstance", Class::class.java,
        )
        return allocate.invoke(unsafe, FakeUri::class.java) as Uri
    }

    private fun part(
        size: Long,
        needsDecrypt: Boolean = false,
        archive: Boolean = false,
        label: String = "base",
    ): PackPartRequest = PackPartRequest(
        label = label,
        source = if (archive) {
            BatchSource.ArchiveEntry(
                dummyUri(), "game.cci", "game.cci", 0,
                ArchiveKind.Zip, StagedArchiveSession(),
            )
        } else {
            BatchSource.Direct(dummyUri())
        },
        displayName = "game.cci",
        sizeBytes = size,
        needsDecrypt = needsDecrypt,
        decryptFormat = if (needsDecrypt) OutputFormat.Cci else null,
        entryName = "00040000000EDF00 - Game.cci",
        producedExtension = "cci",
    )

    @Test
    fun archiveSizeHandCases() {
        // Metadata block + per-entry 512 header + padded data +
        // two zero end blocks.
        assertEquals(1536L, bundleArchiveSize(emptyList(), 0))
        assertEquals(2048L, bundleArchiveSize(listOf(0L), 0))
        assertEquals(2560L, bundleArchiveSize(listOf(511L), 0))
        assertEquals(2560L, bundleArchiveSize(listOf(512L), 0))
        assertEquals(3584L, bundleArchiveSize(listOf(513L), 100))
        assertEquals(2048L, bundleArchiveSize(emptyList(), 100))
    }

    @Test
    fun packChargesDecryptPeakOnlyLargestPart() {
        val parts = listOf(
            part(1000L, needsDecrypt = true),
            part(100L, needsDecrypt = true, label = "update"),
        )
        val (cache, dest) = packSpaceCharges(parts, 10)
        // Parts decrypt into the bundle one at a time, so only
        // the largest part's 2.0x decrypt peak charges -- the
        // produced temps no longer stack (was 1000 + 100 temps
        // plus the peak).
        assertEquals(2000L, cache)
        assertEquals(
            bundleArchiveSize(listOf(1000L, 100L), 10),
            dest,
        )
        assertEquals(4608L, dest)
    }

    @Test
    fun packChargesArchiveTermAndUnknownContributesZero() {
        val archivePart = part(500L, needsDecrypt = false, archive = true)
        val unknown = part(-1L, needsDecrypt = true, label = "dlc")
        val (cache, dest) = packSpaceCharges(listOf(archivePart, unknown), 0)
        // The archive part's own extract temp is its whole peak; the
        // unknown-size decrypt part
        // contributes 0 to both its temp and the peak (an
        // estimate-time gap the service's recheck closes with
        // the actual size once the part resolves).
        assertEquals(500L, cache)
        assertEquals(
            bundleArchiveSize(listOf(500L, 0L), 0),
            dest,
        )
    }

    @Test
    fun packChargesAllUnknownReadsUnknown() {
        val (cache, dest) = packSpaceCharges(
            listOf(part(-1L), part(-1L, label = "update")),
            10,
        )
        assertEquals(0L, cache)
        assertEquals(0L, dest)
        // The needsDecrypt variant (a pipe-backed encrypted CIA
        // at unknown size) reads Unknown too: the charge must
        // mirror spaceChargeBytes for every part kind, never a
        // fabricated archive-only Ok gate.
        val (cache2, dest2) = packSpaceCharges(
            listOf(part(-1L, needsDecrypt = true)),
            10,
        )
        assertEquals(0L, cache2)
        assertEquals(0L, dest2)
        val (cache3, dest3) = packSpaceCharges(
            listOf(
                part(-1L, needsDecrypt = true),
                part(-1L, needsDecrypt = true, label = "dlc"),
            ),
            10,
        )
        assertEquals(0L, cache3)
        assertEquals(0L, dest3)
    }

    @Test
    fun packRemainingChargesInFlightPartAtActualSize() {
        // The in-flight (just-staged) unknown-size decrypt part
        // prices at its actual size: the 2.0x peak 6000 on cache
        // (no standing output temp anymore), and the destination
        // at the actual size -- not its -1 estimate's 0. The
        // metadata entry is already written (its block out of the
        // free total), so the destination charge is the archive
        // minus that block.
        val parts = listOf(part(-1L, needsDecrypt = true))
        val metadataWritten = bundleArchiveSize(emptyList(), 10) - 1024L
        val (cache, dest) = packRemainingSpaceCharges(
            parts, emptyList(), 10, inFlightSize = 3000L,
            archiveBytesWritten = metadataWritten,
        )
        assertEquals(6000L, cache)
        assertEquals(
            bundleArchiveSize(listOf(3000L), 10) - metadataWritten, dest,
        )
    }

    @Test
    fun packRemainingInFlightArchivePartSkipsArchiveTerm() {
        // An archive in-flight part's extract temp is already written
        // (already out of the free total), so only its decrypt
        // temp + peak charge, with no second archive term. The future
        // known archive part still charges its extract temp.
        val parts = listOf(
            part(-1L, needsDecrypt = true, archive = true),
            part(500L, needsDecrypt = true, archive = true, label = "update"),
        )
        val metadataWritten = bundleArchiveSize(emptyList(), 0) - 1024L
        val (cache, dest) = packRemainingSpaceCharges(
            parts, emptyList(), 0, inFlightSize = 3000L,
            archiveBytesWritten = metadataWritten,
        )
        // In-flight: its 2.0x peak 6000 (its archive temp is already
        // written, out of the free total). Future part's peak is
        // 2.0x500 + its 500 archive temp = 1500, under the in-flight
        // peak: peaks do not stack across parts.
        assertEquals(6000L, cache)
        assertEquals(
            bundleArchiveSize(listOf(3000L, 500L), 0) - metadataWritten, dest,
        )
    }

    @Test
    fun packRemainingInFlightAfterResolvedPrefix() {
        val parts = listOf(
            part(1000L, needsDecrypt = true),
            part(-1L, needsDecrypt = true, label = "dlc"),
        )
        // Metadata + the resolved first part's block are already
        // written and out of the free total.
        val written = bundleArchiveSize(listOf(900L), 10) - 1024L
        val (cache, dest) = packRemainingSpaceCharges(
            parts, listOf(900L), 10, inFlightSize = 3000L,
            archiveBytesWritten = written,
        )
        assertEquals(6000L, cache)
        assertEquals(bundleArchiveSize(listOf(900L, 3000L), 10) - written, dest)
    }

    @Test
    fun noSpaceErrorDetectedByMessageAndCause() {
        assertTrue(
            isNoSpaceError(
                java.io.IOException("write failed: No space left on device")
            ),
        )
        assertTrue(
            isNoSpaceError(
                java.io.IOException(
                    "wrap",
                    java.io.IOException("ENOSPC (28)"),
                ),
            ),
        )
        // The union both callers now share: a lowercase "enospc"
        // wording reads as no-space too, not only the archive
        // side's spelling.
        assertTrue(
            isNoSpaceError(java.io.IOException("write failed: enospc")),
        )
        assertTrue(
            !isNoSpaceError(java.io.IOException("provider stream died"))
        )
    }

    @Test
    fun packChargesNoDecryptNoCache() {
        val (cache, _) = packSpaceCharges(listOf(part(1000L)), 10)
        assertEquals(0L, cache)
    }

    @Test
    fun packChargesEightGiBExact() {
        val size = 8L * 1024 * 1024 * 1024
        val (cache, dest) = packSpaceCharges(
            listOf(part(size, needsDecrypt = true)),
            100,
        )
        assertEquals(size * 2, cache)
        assertTrue(dest > size)
        // Exact: meta block (512+512) + entry block (512+size)
        // + 1024 end blocks; size is a 512 multiple.
        assertEquals(512L + 512L + 512L + size + 1024L, dest)
    }

    @Test
    fun packChargesSaturateNearLongMax() {
        // A forged/archive-declared size just past Long.MAX/2: the
        // 2.0x peak doubling and every cache sum saturate at
        // Long.MAX_VALUE instead of wrapping into a small (or
        // negative) charge that would pass the space gate.
        val huge = Long.MAX_VALUE / 2 + 1
        val (cache, dest) = packSpaceCharges(
            listOf(part(huge, needsDecrypt = true)),
            10,
        )
        assertEquals(Long.MAX_VALUE, cache)
        // The destination for one such part still fits (the
        // archive math saturates only past it) and stays exact.
        // (Cache saturates through the 2.0x peak alone now.)
        assertEquals(bundleArchiveSize(listOf(huge), 10), dest)
        val (cache2, dest2) = packRemainingSpaceCharges(
            listOf(part(-1L, needsDecrypt = true)),
            emptyList(), 10, inFlightSize = huge,
        )
        assertEquals(Long.MAX_VALUE, cache2)
        assertEquals(bundleArchiveSize(listOf(huge), 10), dest2)
    }

    @Test
    fun packRemainingChargesAllResolvedIsEndBlocksOnly() {
        val parts = listOf(
            part(1000L, needsDecrypt = true),
            part(100L, archive = true, label = "update"),
        )
        // Both resolved at their actual (produced) sizes and
        // appended: nothing is left to write to cache, and the
        // destination charge is only the not-yet-written remainder
        // -- the two end blocks -- never the whole archive again
        // (its bytes are already out of the free total). This is
        // the before-finish-blocks recheck.
        val written = bundleArchiveSize(listOf(900L, 100L), 10) - 1024L
        val (cache, dest) = packRemainingSpaceCharges(
            parts, listOf(900L, 100L), 10, archiveBytesWritten = written,
        )
        assertEquals(0L, cache)
        assertEquals(1024L, dest)
    }

    @Test
    fun packRemainingChargesResolvedPrefixChargesOnlyFutureWork() {
        val parts = listOf(
            part(-1L, needsDecrypt = true),
            part(500L, needsDecrypt = true, archive = true, label = "update"),
            part(200L, label = "dlc"),
        )
        // The first part resolved at its actual 3000 bytes (its
        // unknown estimate charged 0 at preflight): it was
        // appended and its temps deleted, so the recheck charges
        // only the future archive+decrypt part's peak (2.0x500 +
        // archive temp 500) to cache, and the destination the
        // archive remainder -- the future blocks plus the end
        // blocks, the written metadata + first blocks already out
        // of the free total.
        val written = bundleArchiveSize(listOf(3000L), 0) - 1024L
        val (cache, dest) = packRemainingSpaceCharges(
            parts, listOf(3000L), 0, archiveBytesWritten = written,
        )
        assertEquals(1500L, cache)
        assertEquals(
            bundleArchiveSize(listOf(3000L, 500L, 200L), 0) - written,
            dest,
        )
    }

    @Test
    fun packRemainingChargesNothingResolvedMatchesPreflightEstimates() {
        val parts = listOf(
            part(1000L, needsDecrypt = true),
            part(-1L, label = "dlc"),
        )
        assertEquals(
            packSpaceCharges(parts, 10),
            packRemainingSpaceCharges(parts, emptyList(), 10),
        )
    }

    @Test
    fun packChargesManyDecryptPartsPeakDoesNotStack() {
        // Three encrypted parts of similar size: the cache charge
        // is the largest one's 2.0x peak alone, never the sum --
        // each part's temp is deleted before the next decrypt.
        val parts = listOf(
            part(1000L, needsDecrypt = true),
            part(900L, needsDecrypt = true, label = "update"),
            part(800L, needsDecrypt = true, label = "dlc"),
        )
        val (cache, dest) = packSpaceCharges(parts, 10)
        assertEquals(2000L, cache)
        assertEquals(
            bundleArchiveSize(listOf(1000L, 900L, 800L), 10),
            dest,
        )
        // An archive decrypt part charges its extract temp beside its
        // own peak only.
        val (archiveCache, _) = packSpaceCharges(
            listOf(part(500L, needsDecrypt = true, archive = true)),
            10,
        )
        assertEquals(1500L, archiveCache)
    }

    @Test
    fun unpackCharges() {
        assertEquals(
            0L to 300L,
            unpackSpaceCharges(selectedBytes = 300L),
        )
        assertEquals(
            0L to 0L,
            unpackSpaceCharges(selectedBytes = -1L),
        )
    }

    private fun wiiuPart(
        sizeBytes: Long,
        dataBytes: Long = 0L,
        fileCount: Int = 0,
        inputSizeBytes: Long = 0L,
        stagedBytes: Long = 0L,
    ): WiiuPackPart = WiiuPackPart(
        label = "base",
        kind = WiiuPackSourceKind.Disc,
        displayName = "game.wux",
        sizeBytes = sizeBytes,
        stagedBytes = stagedBytes,
        dataBytes = dataBytes,
        fileCount = fileCount,
        inputSizeBytes = inputSizeBytes,
    )

    @Test
    fun wiiuChargesBoundPlaintextNotCompressedInput() {
        // A .wux far smaller compressed than its plaintext: the
        // destination charge is the WUA bound over the probe's
        // dataBytes (the Decrypt tab's charge), never the
        // compressed file size that used to sail the preflight.
        val plaintext = 25L * 1024 * 1024 * 1024
        val (_, dest) = wiiuPackSpaceCharges(
            listOf(
                wiiuPart(
                    sizeBytes = plaintext,
                    dataBytes = plaintext,
                    fileCount = 1018,
                    inputSizeBytes = 100L * 1024 * 1024,
                ),
            ),
        )
        val bound = io.github.cia3ds.util.wiiuSpaceDestBytes(
            io.github.cia3ds.jni.WiiuOp.Wua, plaintext, 0L, 1018,
        )
        assertEquals(bound, dest)
        assertTrue(dest > plaintext)
    }

    @Test
    fun wiiuChargesFallbackToInputSizeWhenUnknown() {
        // No probe bytes: the picked input's own size charges,
        // and a legacy sizeBytes-only part charges its sizeBytes.
        val (cache, dest) = wiiuPackSpaceCharges(
            listOf(
                wiiuPart(sizeBytes = 500L, inputSizeBytes = 700L),
                wiiuPart(sizeBytes = 300L),
            ),
        )
        assertEquals(0L, cache)
        assertEquals(1000L, dest)
    }

    @Test
    fun wiiuChargesCacheIsStagedBytes() {
        val (cache, _) = wiiuPackSpaceCharges(
            listOf(wiiuPart(sizeBytes = 10L, stagedBytes = 40L)),
        )
        assertEquals(40L, cache)
    }

    @Test
    fun continueLowSpaceCarriesOnTheRequest() {
        // The low-space Continue's flag rides the request the
        // dialog charged (continueLowSpace copies it set), so
        // the service skips its Low refusals for that job; a
        // check that cleared never sets it.
        val request = PackJobRequest(
            mode = PackJobMode.Pack,
            displayName = "game.wua",
        )
        assertEquals(false, request.ignoreLowSpace)
        val continued = request.copy(ignoreLowSpace = true)
        assertEquals(true, continued.ignoreLowSpace)
        // The refusal gate the service branches apply: Low stands
        // only without the Continue (Ok/Unknown never refuse).
        val low = io.github.cia3ds.util.SpaceCheckResult.Low(
            available = 10L, needed = 100L,
        )
        assertEquals(
            low,
            io.github.cia3ds.util.wiiuSpaceRefusal(
                request.ignoreLowSpace, low,
            ),
        )
        assertNull(
            io.github.cia3ds.util.wiiuSpaceRefusal(
                continued.ignoreLowSpace, low,
            ),
        )
        assertNull(
            io.github.cia3ds.util.wiiuSpaceRefusal(
                continued.ignoreLowSpace,
                io.github.cia3ds.util.SpaceCheckResult.Ok(100L, 10L),
            ),
        )
    }

    @Test
    fun refreshedSessionIsFreshAndNullStaysNull() {
        // The job closed the pick session at job end; the landed
        // part must carry a fresh one into its next run, never
        // the closed instance.
        val pickSession = StagedArchiveSession()
        val refreshed = refreshedArchiveSession(pickSession)
        assertNotNull(refreshed)
        assertNotSame(pickSession, refreshed)
        assertNull(refreshedArchiveSession(null))
    }
}
