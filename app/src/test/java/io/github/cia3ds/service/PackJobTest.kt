// SPDX-License-Identifier: GPL-3.0-only

package io.github.cia3ds.service

import android.net.FakeUri
import android.net.Uri
import io.github.cia3ds.jni.OutputFormat
import io.github.cia3ds.util.ArchiveKind
import io.github.cia3ds.util.StagedArchiveSession
import io.github.cia3ds.util.isNoSpaceError
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PackJobTest {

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
    }

    @Test
    fun packRemainingChargesInFlightPartAtActualSize() {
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
        val parts = listOf(
            part(-1L, needsDecrypt = true, archive = true),
            part(500L, needsDecrypt = true, archive = true, label = "update"),
        )
        val metadataWritten = bundleArchiveSize(emptyList(), 0) - 1024L
        val (cache, dest) = packRemainingSpaceCharges(
            parts, emptyList(), 0, inFlightSize = 3000L,
            archiveBytesWritten = metadataWritten,
        )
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
        assertEquals(512L + 512L + 512L + size + 1024L, dest)
    }

    @Test
    fun packRemainingChargesAllResolvedIsEndBlocksOnly() {
        val parts = listOf(
            part(1000L, needsDecrypt = true),
            part(100L, archive = true, label = "update"),
        )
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
    fun packChargesArchiveDecryptPartPeak() {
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
}
