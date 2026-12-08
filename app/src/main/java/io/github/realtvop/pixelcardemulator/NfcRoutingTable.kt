package io.github.realtvop.pixelcardemulator

internal const val RfManagementGroup = 0x01
internal const val RfSetListenModeRouting = 0x01
internal const val RfGetListenModeRouting = 0x02

internal const val RoutingTypeTech = 0x00
internal const val RoutingTypeProtocol = 0x01
internal const val RoutingTypeAid = 0x02

internal const val TechNfcA: Byte = 0x00
internal const val ProtocolIsoDep: Byte = 0x04
internal const val NfceeDh: Byte = 0x00

/**
 * NCI power state mask for DH (`0x00`): clears Switched-Off (`0x02`) and Battery-Off (`0x04`)
 * bits which are invalid for the host processor and rejected by some NFC controllers.
 */
internal const val DhPowerStateMask = 0x39

/** One TLV entry in an NCI `RF_SET_LISTEN_MODE_ROUTING` / `RF_GET_LISTEN_MODE_ROUTING` table. */
data class NciRoutingEntry(
    val type: Byte,
    val value: ByteArray,
) {
    val baseType: Int get() = type.toInt() and 0x0F
    val nfceeId: Int? get() = value.firstOrNull()?.toInt()?.and(0xFF)
    val powerState: Int? get() = value.getOrNull(1)?.toInt()?.and(0xFF)

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is NciRoutingEntry) return false
        return type == other.type && value.contentEquals(other.value)
    }

    override fun hashCode(): Int = 31 * type.toInt() + value.contentHashCode()
}

/** Parses one `RF_GET_LISTEN_MODE_ROUTING_NTF` payload (`[more, count, (type, len, value)...]`). */
fun parseRoutingNtfPayload(payload: ByteArray): Pair<Boolean, List<NciRoutingEntry>> {
    if (payload.size < 2) return false to emptyList()
    val more = (payload[0].toInt() and 0xFF) != 0
    val count = payload[1].toInt() and 0xFF
    var offset = 2
    val entries = buildList {
        repeat(count) {
            if (offset + 2 > payload.size) return@repeat
            val type = payload[offset++]
            val len = payload[offset++].toInt() and 0xFF
            if (offset + len > payload.size) return@repeat
            add(NciRoutingEntry(type, payload.copyOfRange(offset, offset + len)))
            offset += len
        }
    }
    return more to entries
}

/** Encodes routing entries as concatenated TLV bytes for lossless snapshot persistence. */
fun encodeRoutingEntries(entries: List<NciRoutingEntry>): ByteArray {
    val totalSize = entries.sumOf { 2 + it.value.size }
    val out = ByteArray(totalSize)
    var offset = 0
    entries.forEach { entry ->
        out[offset++] = entry.type
        out[offset++] = entry.value.size.toByte()
        entry.value.copyInto(out, offset)
        offset += entry.value.size
    }
    return out
}

/** Decodes concatenated TLV bytes produced by [encodeRoutingEntries]. */
fun decodeRoutingEntries(bytes: ByteArray): List<NciRoutingEntry> {
    var offset = 0
    return buildList {
        while (offset + 2 <= bytes.size) {
            val type = bytes[offset++]
            val len = bytes[offset++].toInt() and 0xFF
            if (offset + len > bytes.size) break
            add(NciRoutingEntry(type, bytes.copyOfRange(offset, offset + len)))
            offset += len
        }
    }
}

/**
 * Splits [entries] into one or more `RF_SET_LISTEN_MODE_ROUTING_CMD` payloads (`[more, count, tlvs...]`),
 * respecting NCI control packet payload limits.
 */
fun buildSetRoutingPayloads(
    entries: List<NciRoutingEntry>,
    maxPayloadBytes: Int = 248,
): List<ByteArray> {
    if (entries.isEmpty()) return listOf(byteArrayOf(0x00, 0x00))

    val chunks = mutableListOf<List<NciRoutingEntry>>()
    var current = mutableListOf<NciRoutingEntry>()
    var currentBytes = 2
    for (entry in entries) {
        val tlvSize = 2 + entry.value.size
        if (current.isNotEmpty() && (currentBytes + tlvSize > maxPayloadBytes || current.size >= 255)) {
            chunks.add(current)
            current = mutableListOf()
            currentBytes = 2
        }
        current.add(entry)
        currentBytes += tlvSize
    }
    if (current.isNotEmpty()) chunks.add(current)

    return chunks.mapIndexed { index, chunk ->
        val more: Byte = if (index < chunks.lastIndex) 0x01 else 0x00
        val size = 2 + chunk.sumOf { 2 + it.value.size }
        val payload = ByteArray(size)
        payload[0] = more
        payload[1] = chunk.size.toByte()
        var offset = 2
        chunk.forEach { entry ->
            payload[offset++] = entry.type
            payload[offset++] = entry.value.size.toByte()
            entry.value.copyInto(payload, offset)
            offset += entry.value.size
        }
        payload
    }
}

/**
 * Rewrites `TECHNOLOGY_A`, `PROTOCOL_ISO_DEP`, and `Empty_AID` routing entries to target Host/DH (`0x00`),
 * preserving all other entries (such as Google Pay AIDs and Tech B/F). Ensures a Tech A -> DH entry
 * exists even if none was present.
 */
fun rewriteRoutingForHost(entries: List<NciRoutingEntry>): List<NciRoutingEntry> {
    var hasTechA = false
    val rewritten = entries.map { entry ->
        val isTechA = entry.baseType == RoutingTypeTech &&
            entry.value.size >= 3 &&
            entry.value[2] == TechNfcA
        val isIsoDep = entry.baseType == RoutingTypeProtocol &&
            entry.value.size >= 3 &&
            entry.value[2] == ProtocolIsoDep
        val isEmptyAid = entry.baseType == RoutingTypeAid && entry.value.size == 2

        if (isTechA || isIsoDep || isEmptyAid) {
            if (isTechA) hasTechA = true
            val newValue = entry.value.copyOf()
            newValue[0] = NfceeDh
            val maskedPower = (newValue[1].toInt() and DhPowerStateMask).let { if (it == 0) 0x01 else it }
            newValue[1] = maskedPower.toByte()
            // Clear block-route flag (0x40) on Tech A so DH listen mode isn't blocked.
            val newType = if (isTechA) (entry.type.toInt() and 0xBF).toByte() else entry.type
            NciRoutingEntry(newType, newValue)
        } else {
            entry
        }
    }
    return if (hasTechA) {
        rewritten
    } else {
        rewritten + NciRoutingEntry(RoutingTypeTech.toByte(), byteArrayOf(NfceeDh, 0x39, TechNfcA))
    }
}

fun formatRoutingSummary(entries: List<NciRoutingEntry>): String {
    fun formatTarget(entry: NciRoutingEntry?): String {
        if (entry == null) return "not set"
        val id = entry.nfceeId ?: return "invalid"
        val pwr = entry.powerState ?: 0
        val label = when (id) {
            0x00 -> "DH"
            0x82 -> "eSE"
            0x83 -> "UICC"
            else -> "NFCEE"
        }
        return "0x%02X (%s, pwr=%02X)".format(id, label, pwr)
    }

    val techA = entries.firstOrNull {
        it.baseType == RoutingTypeTech && it.value.size >= 3 && it.value[2] == TechNfcA
    }
    val isoDep = entries.firstOrNull {
        it.baseType == RoutingTypeProtocol && it.value.size >= 3 && it.value[2] == ProtocolIsoDep
    }
    val emptyAid = entries.firstOrNull {
        it.baseType == RoutingTypeAid && it.value.size == 2
    }
    return buildString {
        appendLine("  Tech A: ${formatTarget(techA)}")
        appendLine("  ISO-DEP: ${formatTarget(isoDep)}")
        appendLine("  Empty AID: ${formatTarget(emptyAid)}")
        append("  Total Entries: ${entries.size}")
    }
}
