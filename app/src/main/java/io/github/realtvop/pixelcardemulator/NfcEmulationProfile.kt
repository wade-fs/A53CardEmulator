package io.github.realtvop.pixelcardemulator

import androidx.annotation.StringRes

/**
 * Low-level NFC-A listen-mode parameters programmed into the controller or OEM extension:
 * - [bitFrameSdd]: NCI `LA_BIT_FRAME_SDD` (ATQA byte 1 lower 5 bits, e.g. `0x04`).
 * - [platformConfig]: NCI `LA_PLATFORM_CONFIG` (ATQA byte 2 lower 4 bits, e.g. `0x00`).
 * - [selInfo]: NCI `LA_SEL_INFO` (SAK byte, e.g. `0x08` for MIFARE Classic 1K, `0x20` for ISO-DEP).
 * - [rats]: NCI `LI_A_RATS_TB1` (RATS TB1, `0x00` for non-ISO-DEP cards, `0x40` for Type 4A).
 */
data class NfcAParams(
    val bitFrameSdd: Byte,
    val platformConfig: Byte,
    val selInfo: Byte,
    val rats: Byte,
    val configControl: Byte = 0x00,
) {
    fun formatSummary(): String {
        val base = "SDD=%02X · CFG=%02X · SAK=%02X · RATS=%02X".format(
            bitFrameSdd.toInt() and 0xFF,
            platformConfig.toInt() and 0xFF,
            selInfo.toInt() and 0xFF,
            rats.toInt() and 0xFF,
        )
        return if (configControl != 0.toByte()) {
            "$base · CTRL=%02X".format(configControl.toInt() and 0xFF)
        } else {
            base
        }
    }

    companion object {
        val Pixel = NfcAParams(0x04, 0x00, 0x00, 0x00)
        val SamsungDhType4A = NfcAParams(0x04, 0x00, 0x20, 0x40, configControl = 0x01)
        val MifareClassic1K = NfcAParams(0x04, 0x00, 0x08, 0x00)
        val MifareClassic4K = NfcAParams(0x02, 0x00, 0x18, 0x00)
        val Type4A = NfcAParams(0x04, 0x00, 0x20, 0x40)
        val CtsType4A = NfcAParams(0x06, 0x0C, 0x20, 0x40)

        /**
         * Derives listen-mode parameters from a physical card's `NfcA.atqa` (2 bytes) and `NfcA.sak`.
         * Masks out UID-size and RFU bits in ATQA so the controller receives clean `LA_BIT_FRAME_SDD`
         * and `LA_PLATFORM_CONFIG` values.
         */
        fun fromAtqaSak(atqa: ByteArray, sak: Short): NfcAParams {
            require(atqa.size >= 2) { "ATQA must contain at least 2 bytes" }
            val sdd = (atqa[0].toInt() and 0x1F).toByte()
            val platform = (atqa[1].toInt() and 0x0F).toByte()
            val sakByte = (sak.toInt() and 0xFF).toByte()
            val rats = if ((sak.toInt() and 0x20) != 0) 0x40.toByte() else 0x00.toByte()
            return NfcAParams(
                bitFrameSdd = sdd,
                platformConfig = platform,
                selInfo = sakByte,
                rats = rats,
            )
        }
    }
}

enum class EmulationProfilePreset(
    val storageId: String,
    @param:StringRes val labelRes: Int,
    val fixedParams: NfcAParams?,
    val uidOnly: Boolean = false,
) {
    Auto("auto", R.string.profile_auto, null),
    SamsungDhType4A("samsung_dh_type_4a", R.string.profile_samsung_dh_type_4a, NfcAParams.SamsungDhType4A),
    MifareClassic1K("mifare_1k", R.string.profile_mifare_1k, NfcAParams.MifareClassic1K),
    MifareClassic4K("mifare_4k", R.string.profile_mifare_4k, NfcAParams.MifareClassic4K),
    Minimal("minimal", R.string.profile_minimal, NfcAParams.Pixel),
    Type4A("type_4a", R.string.profile_type_4a, NfcAParams.Type4A),
    CtsType4A("cts_type_4a", R.string.profile_cts_type_4a, NfcAParams.CtsType4A),
    UidOnly("uid_only", R.string.profile_uid_only, null, uidOnly = true),
    Custom("custom", R.string.profile_custom, null),
    ;

    companion object {
        fun fromStorageId(id: String?): EmulationProfilePreset =
            entries.firstOrNull { it.storageId == id } ?: Auto
    }
}

data class CardEmulationConfig(
    val preset: EmulationProfilePreset = EmulationProfilePreset.Auto,
    val customParams: NfcAParams? = null,
) {
    val isUidOnly: Boolean
        get() = preset.uidOnly

    fun resolveParams(deviceDefault: NfcAParams): NfcAParams? = when (preset) {
        EmulationProfilePreset.Auto -> deviceDefault
        EmulationProfilePreset.UidOnly -> null
        EmulationProfilePreset.Custom -> customParams ?: deviceDefault
        else -> preset.fixedParams ?: deviceDefault
    }
}

fun String.reverseHexBytes(): String {
    require(length % 2 == 0) { "Hex value must contain complete bytes" }
    return chunked(2).reversed().joinToString(separator = "")
}

fun String.parseHexByteOrNull(): Byte? {
    if (length != 2) return null
    return toIntOrNull(16)?.toByte()
}

fun Byte.toHexByte(): String = "%02X".format(toInt() and 0xFF)

fun ByteArray.toSpacedHex(): String = joinToString(separator = " ") { "%02X".format(it.toInt() and 0xFF) }
