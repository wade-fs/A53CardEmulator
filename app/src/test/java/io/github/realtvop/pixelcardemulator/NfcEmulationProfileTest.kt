package io.github.realtvop.pixelcardemulator

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NfcEmulationProfileTest {
    @Test
    fun fromAtqaSakDerivesMifareClassic1K() {
        val params = NfcAParams.fromAtqaSak(byteArrayOf(0x04, 0x00), 0x08)
        assertEquals(NfcAParams.MifareClassic1K, params)
    }

    @Test
    fun fromAtqaSakDerivesMifareClassic4K() {
        val params = NfcAParams.fromAtqaSak(byteArrayOf(0x02, 0x00), 0x18)
        assertEquals(NfcAParams.MifareClassic4K, params)
    }

    @Test
    fun fromAtqaSakMasksUidSizeBitsFor7ByteNtag() {
        val params = NfcAParams.fromAtqaSak(byteArrayOf(0x44, 0x00), 0x00)
        assertEquals(NfcAParams.Pixel, params)
    }

    @Test
    fun fromAtqaSakSetsRatsForIsoDepDesfire() {
        val params = NfcAParams.fromAtqaSak(byteArrayOf(0x44, 0x03), 0x20)
        assertEquals(0x04.toByte(), params.bitFrameSdd)
        assertEquals(0x03.toByte(), params.platformConfig)
        assertEquals(0x20.toByte(), params.selInfo)
        assertEquals(0x40.toByte(), params.rats)
    }

    @Test
    fun fromAtqaSakHandlesDualMifareAndIsoDep() {
        val params = NfcAParams.fromAtqaSak(byteArrayOf(0x04, 0x00), 0x28)
        assertEquals(0x28.toByte(), params.selInfo)
        assertEquals(0x40.toByte(), params.rats)
    }

    @Test
    fun resolveParamsRespectsPresets() {
        val fallback = NfcAParams.CtsType4A
        assertEquals(fallback, CardEmulationConfig(EmulationProfilePreset.Auto).resolveParams(fallback))
        assertEquals(
            NfcAParams.MifareClassic1K,
            CardEmulationConfig(EmulationProfilePreset.MifareClassic1K).resolveParams(fallback),
        )
        assertNull(CardEmulationConfig(EmulationProfilePreset.UidOnly).resolveParams(fallback))

        val custom = NfcAParams(0x01, 0x02, 0x08, 0x00)
        assertEquals(
            custom,
            CardEmulationConfig(EmulationProfilePreset.Custom, custom).resolveParams(fallback),
        )
        assertEquals(
            fallback,
            CardEmulationConfig(EmulationProfilePreset.Custom, null).resolveParams(fallback),
        )
    }

    @Test
    fun storageIdRoundTripFallsBackToAuto() {
        EmulationProfilePreset.entries.forEach { preset ->
            assertEquals(preset, EmulationProfilePreset.fromStorageId(preset.storageId))
        }
        assertEquals(EmulationProfilePreset.Auto, EmulationProfilePreset.fromStorageId("unknown"))
        assertEquals(EmulationProfilePreset.Auto, EmulationProfilePreset.fromStorageId(null))
    }

    @Test
    fun reverseHexBytesReverses4And7And10ByteUids() {
        assertEquals("B7214E9C", "9C4E21B7".reverseHexBytes())
        assertEquals("805E917B24A204", "04A2247B915E80".reverseHexBytes())
        assertEquals("51017E4CB9226A3DF108", "08F13D6A22B94C7E0151".reverseHexBytes())
    }

    @Test
    fun parseHexByteAndFormatting() {
        assertEquals(0x08.toByte(), "08".parseHexByteOrNull())
        assertEquals(0xFF.toByte(), "ff".parseHexByteOrNull())
        assertNull("8".parseHexByteOrNull())
        assertNull("GG".parseHexByteOrNull())
        assertEquals("08", 0x08.toByte().toHexByte())
        assertEquals("FF", 0xFF.toByte().toHexByte())
    }

    @Test
    fun samsungDhType4AParamsIncludeConfigControl() {
        val params = NfcAParams.SamsungDhType4A
        assertEquals(0x04.toByte(), params.bitFrameSdd)
        assertEquals(0x00.toByte(), params.platformConfig)
        assertEquals(0x20.toByte(), params.selInfo)
        assertEquals(0x40.toByte(), params.rats)
        assertEquals(0x01.toByte(), params.configControl)
        assertEquals("SDD=04 · CFG=00 · SAK=20 · RATS=40 · CTRL=01", params.formatSummary())
        assertEquals(
            params,
            CardEmulationConfig(EmulationProfilePreset.SamsungDhType4A).resolveParams(NfcAParams.CtsType4A),
        )
    }
}
