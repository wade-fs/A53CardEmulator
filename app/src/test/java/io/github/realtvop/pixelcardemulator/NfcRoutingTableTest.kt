package io.github.realtvop.pixelcardemulator

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NfcRoutingTableTest {
    private val sampleSamsungTable = listOf(
        // AID to DH (0x00)
        NciRoutingEntry(0x02, byteArrayOf(0x00, 0x39, 0xA0.toByte(), 0x00, 0x00, 0x04, 0x76)),
        // AID to NDEF-NFCEE (0x15)
        NciRoutingEntry(0x02, byteArrayOf(0x15, 0x3B, 0xD2.toByte(), 0x76, 0x00, 0x00, 0x85.toByte(), 0x01, 0x01)),
        // Empty AID to eSE (0x82)
        NciRoutingEntry(0x12, byteArrayOf(0x82.toByte(), 0x3B)),
        // System Code FEFE to eSE (0x82)
        NciRoutingEntry(0x03, byteArrayOf(0x82.toByte(), 0x00, 0xFE.toByte(), 0xFE.toByte())),
        // Protocol ISO-DEP to eSE (0x82)
        NciRoutingEntry(0x01, byteArrayOf(0x82.toByte(), 0x3B, 0x04)),
        // Tech A to eSE (0x82)
        NciRoutingEntry(0x00, byteArrayOf(0x82.toByte(), 0x3B, 0x00)),
        // Tech B to eSE (0x82)
        NciRoutingEntry(0x00, byteArrayOf(0x82.toByte(), 0x3B, 0x01)),
        // Tech F to eSE (0x82)
        NciRoutingEntry(0x00, byteArrayOf(0x82.toByte(), 0x3B, 0x02)),
    )

    @Test
    fun parseRoutingNtfPayloadReadsEntriesAndMoreFlag() {
        val raw = encodeRoutingEntries(sampleSamsungTable)
        val payload = byteArrayOf(0x01, sampleSamsungTable.size.toByte()) + raw
        val (more, parsed) = parseRoutingNtfPayload(payload)
        assertTrue(more)
        assertEquals(sampleSamsungTable, parsed)

        val (moreDone, parsedDone) = parseRoutingNtfPayload(byteArrayOf(0x00, 0x00))
        assertFalse(moreDone)
        assertTrue(parsedDone.isEmpty())
    }

    @Test
    fun rewriteRoutingForHostRedirectsTechAIsoDepAndEmptyAidToDh() {
        val rewritten = rewriteRoutingForHost(sampleSamsungTable)
        assertEquals(sampleSamsungTable.size, rewritten.size)

        // Google Pay AID & NDEF AID untouched
        assertEquals(sampleSamsungTable[0], rewritten[0])
        assertEquals(sampleSamsungTable[1], rewritten[1])
        // Empty AID -> DH (0x00), power masked to 0x39 (no Switched-Off bit)
        assertEquals(0x00, rewritten[2].nfceeId)
        assertEquals(0x39, rewritten[2].powerState)
        // System Code untouched
        assertEquals(sampleSamsungTable[3], rewritten[3])
        // ISO-DEP -> DH (0x00)
        assertEquals(0x00, rewritten[4].nfceeId)
        assertEquals(0x39, rewritten[4].powerState)
        // Tech A -> DH (0x00)
        assertEquals(0x00, rewritten[5].nfceeId)
        assertEquals(0x39, rewritten[5].powerState)
        // Tech B & F untouched (still eSE 0x82)
        assertEquals(sampleSamsungTable[6], rewritten[6])
        assertEquals(sampleSamsungTable[7], rewritten[7])
    }

    @Test
    fun rewriteRoutingForHostAppendsTechAIfMissing() {
        val withoutTechA = sampleSamsungTable.filterNot {
            it.baseType == RoutingTypeTech && it.value.size >= 3 && it.value[2] == TechNfcA
        }
        val rewritten = rewriteRoutingForHost(withoutTechA)
        assertEquals(withoutTechA.size + 1, rewritten.size)
        val added = rewritten.last()
        assertEquals(RoutingTypeTech, added.baseType)
        assertEquals(0x00, added.nfceeId)
        assertEquals(TechNfcA, added.value[2])
    }

    @Test
    fun encodeAndDecodeRoundTrip() {
        val encoded = encodeRoutingEntries(sampleSamsungTable)
        val decoded = decodeRoutingEntries(encoded)
        assertEquals(sampleSamsungTable, decoded)
    }

    @Test
    fun buildSetRoutingPayloadsSplitsLargeTables() {
        val packets = buildSetRoutingPayloads(sampleSamsungTable, maxPayloadBytes = 25)
        assertTrue(packets.size > 1)
        for (i in 0 until packets.lastIndex) {
            assertEquals(1, packets[i][0].toInt() and 0xFF)
        }
        assertEquals(0, packets.last()[0].toInt() and 0xFF)
    }
}
