// SPDX-License-Identifier: GPL-3.0-only

package io.github.cia3ds.jni

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NoOpDecisionTest {

    private fun ndsInfo(
        secure: NdsAreaState = NdsAreaState.Decrypted,
        modcrypt: NdsAreaState = NdsAreaState.Unknown,
        family: NdsFamily = NdsFamily.Nds,
        trimAvailable: Boolean = false,
        isTwlCia: Boolean = false,
    ) = NdsInfo(
        family = family,
        secure = secure,
        modcrypt = modcrypt,
        trimAvailable = trimAvailable,
        isTwlCia = isTwlCia,
    )

    private fun ndsNoOp(
        info: NdsInfo,
        inputName: String,
        format: NdsOutputFormat = NdsOutputFormat.Nds,
    ): Boolean = alreadyDecryptedNoOp(
        NdsVerdict.Nds(info), inputName, OutputFormat.Cia, format, null,
    )

    @Test
    fun decryptedNdsSameExtensionUntrimmedSkips() {
        assertTrue(ndsNoOp(ndsInfo(), "game.nds"))
        assertTrue(ndsNoOp(ndsInfo(), "GAME.NDS"))
    }

    @Test
    fun decryptedNdsTrimOnSkipsOnlyWhenTrimCannotTrim() {
        assertFalse(
            ndsNoOp(ndsInfo(trimAvailable = true), "game.nds", NdsOutputFormat.NdsTrimmed)
        )
        assertTrue(
            ndsNoOp(ndsInfo(trimAvailable = false), "game.nds", NdsOutputFormat.NdsTrimmed)
        )
    }

    @Test
    fun decryptedNdsExtensionChangeConverts() {
        assertFalse(ndsNoOp(ndsInfo(), "game.nds", NdsOutputFormat.Dsi))
        assertFalse(ndsNoOp(ndsInfo(), "game.srl", NdsOutputFormat.Nds))
    }

    @Test
    fun encryptedUnknownAndHomebrewNdsNeverSkip() {
        assertFalse(ndsNoOp(ndsInfo(secure = NdsAreaState.Encrypted), "game.nds"))
        assertFalse(ndsNoOp(ndsInfo(secure = NdsAreaState.Unknown), "game.nds"))
        assertFalse(
            ndsNoOp(
                ndsInfo(secure = NdsAreaState.None, modcrypt = NdsAreaState.None),
                "game.nds",
            )
        )
        assertFalse(
            ndsNoOp(
                ndsInfo(
                    secure = NdsAreaState.None,
                    modcrypt = NdsAreaState.None,
                    family = NdsFamily.DsiOnly,
                ),
                "game.dsi",
                NdsOutputFormat.Dsi,
            )
        )
    }

    @Test
    fun dsiModcryptAbsentToSkipDecryptedNeedsFlagRepair() {
        val dsi = NdsFamily.DsiOnly
        assertFalse(
            ndsNoOp(
                ndsInfo(family = dsi, modcrypt = NdsAreaState.Decrypted),
                "game.dsi",
                NdsOutputFormat.Dsi,
            )
        )
        assertTrue(
            ndsNoOp(
                ndsInfo(family = dsi, modcrypt = NdsAreaState.None),
                "game.dsi",
                NdsOutputFormat.Dsi,
            )
        )
        assertFalse(
            ndsNoOp(
                ndsInfo(family = dsi, modcrypt = NdsAreaState.Unknown),
                "game.dsi",
                NdsOutputFormat.Dsi,
            )
        )
        assertFalse(
            ndsNoOp(
                ndsInfo(family = dsi, modcrypt = NdsAreaState.Encrypted),
                "game.dsi",
                NdsOutputFormat.Dsi,
            )
        )
        assertFalse(
            ndsNoOp(
                ndsInfo(family = dsi, modcrypt = NdsAreaState.Decrypted),
                "game.dsi",
                NdsOutputFormat.Nds,
            )
        )
    }

    @Test
    fun twlCiaInputNeverSkips() {
        assertFalse(ndsNoOp(ndsInfo(isTwlCia = true), "game.cia"))
        assertFalse(
            ndsNoOp(ndsInfo(isTwlCia = true), "game.cia", NdsOutputFormat.Dsi)
        )
    }

    private fun profile(
        isNcsd: Boolean,
        kind: TitleKind = TitleKind.Game,
        alreadyDecrypted: Boolean = true,
    ) = CiaProfile(
        kind = kind,
        alreadyDecrypted = alreadyDecrypted,
        isNcsd = isNcsd,
    )

    private fun threeDsNoOp(p: CiaProfile, format: OutputFormat): Boolean =
        alreadyDecryptedNoOp(
            NdsVerdict.NotNds, "game.cia", format, NdsOutputFormat.Nds, p,
        )

    @Test
    fun decryptedCiaToCiaSkipsOtherContainersConvert() {
        assertTrue(threeDsNoOp(profile(isNcsd = false), OutputFormat.Cia))
        assertFalse(threeDsNoOp(profile(isNcsd = false), OutputFormat.Cci))
        assertFalse(threeDsNoOp(profile(isNcsd = false), OutputFormat.ThreeDs))
    }

    @Test
    fun decryptedNonGameCiaToRebuildSkipsLikeNative() {
        for (kind in listOf(
            TitleKind.Patch, TitleKind.Demo, TitleKind.System,
            TitleKind.DLC, TitleKind.Unknown,
        )) {
            assertTrue(
                "kind=$kind",
                threeDsNoOp(profile(isNcsd = false, kind = kind), OutputFormat.Cci),
            )
            assertTrue(
                "kind=$kind",
                threeDsNoOp(profile(isNcsd = false, kind = kind), OutputFormat.ThreeDs),
            )
            assertTrue(
                "kind=$kind",
                threeDsNoOp(profile(isNcsd = false, kind = kind), OutputFormat.Cia),
            )
        }
    }

    @Test
    fun decryptedNcsdTo3dsOrCciSkipsToCiaConverts() {
        assertTrue(threeDsNoOp(profile(isNcsd = true), OutputFormat.Cci))
        assertTrue(threeDsNoOp(profile(isNcsd = true), OutputFormat.ThreeDs))
        assertFalse(threeDsNoOp(profile(isNcsd = true), OutputFormat.Cia))
        assertTrue(
            threeDsNoOp(
                profile(isNcsd = true, kind = TitleKind.Patch),
                OutputFormat.ThreeDs,
            )
        )
    }

    @Test
    fun cciAndThreeDsDecideIdentically() {
        for (isNcsd in listOf(false, true)) {
            for (kind in TitleKind.entries) {
                for (decrypted in listOf(false, true)) {
                    val p = profile(isNcsd, kind, decrypted)
                    assertEquals(
                        "isNcsd=$isNcsd kind=$kind decrypted=$decrypted",
                        OutputFormat.Cci.isNoOp(isNcsd, kind, decrypted),
                        OutputFormat.ThreeDs.isNoOp(isNcsd, kind, decrypted),
                    )
                }
            }
        }
    }

    @Test
    fun encrypted3dsNeverSkips() {
        assertFalse(
            threeDsNoOp(profile(false, alreadyDecrypted = false), OutputFormat.Cia)
        )
        assertFalse(
            threeDsNoOp(profile(false, alreadyDecrypted = false), OutputFormat.Cci)
        )
        assertFalse(
            threeDsNoOp(profile(true, alreadyDecrypted = false), OutputFormat.ThreeDs)
        )
        assertFalse(
            threeDsNoOp(profile(true, alreadyDecrypted = false), OutputFormat.Cia)
        )
    }

    @Test
    fun undecidableVerdictsNeverSkip() {
        val decryptedProfile = profile(isNcsd = true)
        assertFalse(
            alreadyDecryptedNoOp(
                NdsVerdict.Nds(), "game.nds",
                OutputFormat.Cia, NdsOutputFormat.Nds, decryptedProfile,
            )
        )
        assertFalse(
            alreadyDecryptedNoOp(
                NdsVerdict.NotNds, "game.cia",
                OutputFormat.Cia, NdsOutputFormat.Nds, null,
            )
        )
        assertFalse(
            alreadyDecryptedNoOp(
                NdsVerdict.Unknown, "game.cia",
                OutputFormat.Cia, NdsOutputFormat.Nds, decryptedProfile,
            )
        )
    }

    @Test
    fun ndsVerdictDecidesOverProfile() {
        assertTrue(
            alreadyDecryptedNoOp(
                NdsVerdict.Nds(ndsInfo()), "game.nds",
                OutputFormat.ThreeDs, NdsOutputFormat.Nds,
                profile(isNcsd = false, alreadyDecrypted = false),
            )
        )
    }
}
