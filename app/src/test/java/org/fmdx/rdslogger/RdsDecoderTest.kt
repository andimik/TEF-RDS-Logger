package org.fmdx.rdslogger

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RdsDecoderTest {

    @Test
    fun psComesFromBlockDOnly() {
        val decoder = MainViewModel.RdsDecoder()
        val blockA = 0x1234
        val blockB = 0x0000 // group type 0A
        val blockC = 0x4142 // should be ignored for PS
        val blockD = 0x4344 // "CD"
        val frame = "%04X%04X%04X%04X".format(blockA, blockB, blockC, blockD)

        repeat(3) { decoder.ingest(frame) } // commit PS after repeats

        val snapshot = decoder.snapshots().single()
        assertEquals("CD      ", snapshot.ps)
        assertNull(snapshot.ecc)
    }

    @Test
    fun psPreservesLeadingAndTrailingSpaces() {
        val decoder = MainViewModel.RdsDecoder()
        repeat(3) {
            decoder.ingest(buildGroup(groupType = 0, blockB = 0, blockD = 0x2041))
            decoder.ingest(buildGroup(groupType = 0, blockB = 1, blockD = 0x4243))
            decoder.ingest(buildGroup(groupType = 0, blockB = 2, blockD = 0x4445))
            decoder.ingest(buildGroup(groupType = 0, blockB = 3, blockD = 0x4620))
        }

        assertEquals(" ABCDEF ", decoder.snapshots().single().ps)
    }

    @Test
    fun longPsComesFromCompleteGroup15AOnly() {
        val decoder = MainViewModel.RdsDecoder()
        val longPs = "LONG PROGRAM SERVICE 12345678901"
        assertEquals(32, longPs.length)

        decoder.ingest(buildLongPsFrame(segment = 0, text = "WRONG GROUP 15B DATA HERE 123456", versionB = true))
        assertNull(decoder.snapshots().single().longPs)

        repeat(7) { segment ->
            decoder.ingest(buildLongPsFrame(segment, longPs))
        }
        assertNull(decoder.snapshots().single().longPs)

        decoder.ingest(buildLongPsFrame(segment = 7, text = longPs))
        assertEquals(longPs, decoder.snapshots().single().longPs)
    }

    @Test
    fun eccDecodedFromType1aVariant0() {
        val decoder = MainViewModel.RdsDecoder()
        val blockA = 0x1ABC
        val blockB = 0x1000 // group type 1A
        val ecc = 0xE1
        // variant 0, ECC carried in block D (data LSB) with data MSB nibble in block C
        val blockC = ecc
        val blockD = 0x0000
        val frame = "%04X%04X%04X%04X".format(blockA, blockB, blockC, blockD)

        decoder.ingest(frame)

        val snapshot = decoder.snapshots().single()
        assertEquals(ecc, snapshot.ecc)
        assertEquals("Greece", snapshot.eccCountry)
    }

    @Test
    fun eccIsReadFromBlockCLowByteAndInvalidCodeIsUnknown() {
        val decoder = MainViewModel.RdsDecoder()
        decoder.ingest("540410200E050000")

        val snapshot = decoder.snapshots().single()
        assertEquals(0x05, snapshot.ecc)
        assertEquals("Unknown", snapshot.eccCountry)
    }

    @Test
    fun eccCountryLookupUsesThePiCountryCode() {
        val decoder = MainViewModel.RdsDecoder()
        val frame = "%04X%04X%04X%04X".format(0xD123, 0x1000, 0x00E0, 0x0000)

        decoder.ingest(frame)

        assertEquals("Germany", decoder.snapshots().single().eccCountry)
    }

    @Test
    fun zeroEccFallsBackToPiCountryCode() {
        val decoder = MainViewModel.RdsDecoder()
        val frame = "%04X%04X%04X%04X".format(0x5123, 0x1000, 0x0000, 0x0000)

        decoder.ingest(frame)

        assertEquals("Italy", decoder.snapshots().single().eccCountry)
    }

    @Test
    fun licIsDecodedFromGroup1aVariant3() {
        val decoder = MainViewModel.RdsDecoder()
        decoder.ingest(buildGroup(groupType = 1, blockC = 0x3009))

        val snapshot = decoder.snapshots().single()
        assertEquals(0x09, snapshot.lic)
        assertEquals("English", snapshot.licLanguage)
    }

    @Test
    fun tmcIsDetectedFromGroup8aAndOdaAid() {
        val decoder = MainViewModel.RdsDecoder()
        decoder.ingest(buildGroup(groupType = 8))
        assertTrue(decoder.snapshots().single().tmc)

        val group8BDecoder = MainViewModel.RdsDecoder()
        group8BDecoder.ingest(buildGroup(groupType = 8, blockB = 0x8800))
        assertFalse(group8BDecoder.snapshots().single().tmc)

        val odaDecoder = MainViewModel.RdsDecoder()
        odaDecoder.ingest(buildGroup(groupType = 3, blockD = 0x4D44))
        assertTrue(odaDecoder.snapshots().single().tmc)
    }

    @Test
    fun diFlagsLabelCompressedAndArtificialHeadAreDistinct() {
        val decoder = MainViewModel.RdsDecoder()
        val frames = listOf(
            build0ADiFrame(diIndex = 3, diBit = 0), // mono
            build0ADiFrame(diIndex = 1, diBit = 1), // compressed on
            build0ADiFrame(diIndex = 2, diBit = 1), // artificial head on
            build0ADiFrame(diIndex = 0, diBit = 1)  // dynamic PTY on
        )
        frames.forEach { decoder.ingest(it) }

        val flags = decoder.snapshots().single().di.associateBy { it.label }
        assertEquals("On", flags["Artificial head"]?.value)
        assertEquals("On", flags["Compressed"]?.value)
    }

    @Test
    fun dynamicPtyReflectsBitState() {
        val decoder = MainViewModel.RdsDecoder()
        decoder.ingest(build0ADiFrame(diIndex = 0, diBit = 0, pty = 18)) // dynamic PTY off
        val flags = decoder.snapshots().single().di.associateBy { it.label }
        assertEquals("Static", flags["Dynamic PTY"]?.value)
        decoder.ingest(build0ADiFrame(diIndex = 0, diBit = 1, pty = 5)) // dynamic PTY on
        val updated = decoder.snapshots().single().di.associateBy { it.label }
        assertEquals("Dynamic", updated["Dynamic PTY"]?.value)
        assertEquals(5, decoder.snapshots().single().pty)
    }

    @Test
    fun diStereoFlagUsesZeroForMonoAndOneForStereo() {
        val decoder = MainViewModel.RdsDecoder()
        decoder.ingest(build0ADiFrame(diIndex = 3, diBit = 0))
        var flags = decoder.snapshots().single().di.associateBy { it.label }
        assertEquals("Mono", flags["Stereo/Mono"]?.value)

        decoder.ingest(build0ADiFrame(diIndex = 3, diBit = 1))
        flags = decoder.snapshots().single().di.associateBy { it.label }
        assertEquals("Stereo", flags["Stereo/Mono"]?.value)
    }

    @Test
    fun diFlagsAreNotChangedByGroup0B() {
        val decoder = MainViewModel.RdsDecoder()
        decoder.ingest(build0ADiFrame(diIndex = 3, diBit = 1))
        decoder.ingest(build0ADiFrame(diIndex = 3, diBit = 0, versionB = true))

        val flags = decoder.snapshots().single().di.associateBy { it.label }
        assertEquals("Stereo", flags["Stereo/Mono"]?.value)
    }

    @Test
    fun taIsNotChangedByRadiotextAbFlag() {
        val decoder = MainViewModel.RdsDecoder()
        decoder.ingest(build0ADiFrame(diIndex = 0, diBit = 0, ta = true))
        decoder.ingest(buildGroup(groupType = 2, blockB = 0x2010))

        assertEquals(true, decoder.snapshots().single().ta)
    }

    @Test
    fun radiotextPreservesPreviousFlagAndReplacesItWhenReused() {
        val decoder = MainViewModel.RdsDecoder()
        decoder.ingest(buildGroup(
            groupType = 2,
            blockB = (2 shl 12),
            blockC = 0x4131,
            blockD = 0x4132
        ))
        decoder.ingest(buildGroup(
            groupType = 2,
            blockB = (2 shl 12) or 1,
            blockC = 0x4133,
            blockD = 0x4134
        ))

        var snapshot = decoder.snapshots().single()
        assertEquals("A1A2A3A4", snapshot.rt)
        assertEquals("A1A2A3A4", snapshot.rtA)
        assertNull(snapshot.rtB)
        assertEquals(false, snapshot.rtAB)

        decoder.ingest(buildGroup(
            groupType = 2,
            blockB = (2 shl 12) or 0x0010,
            blockC = 0x4231,
            blockD = 0x4232
        ))
        decoder.ingest(buildGroup(
            groupType = 2,
            blockB = (2 shl 12) or 0x0011,
            blockC = 0x4233,
            blockD = 0x4234
        ))

        snapshot = decoder.snapshots().single()
        assertEquals("B1B2B3B4", snapshot.rt)
        assertEquals("A1A2A3A4", snapshot.rtA)
        assertEquals("B1B2B3B4", snapshot.rtB)
        assertEquals(true, snapshot.rtAB)

        decoder.ingest(buildGroup(
            groupType = 2,
            blockB = (2 shl 12),
            blockC = 0x4E45,
            blockD = 0x5700
        ))

        snapshot = decoder.snapshots().single()
        assertEquals("NEW", snapshot.rt)
        assertEquals("NEW", snapshot.rtA)
        assertEquals("B1B2B3B4", snapshot.rtB)
        assertEquals(false, snapshot.rtAB)
    }

    @Test
    fun radiotextDecodesEbuCharacters() {
        val decoder = MainViewModel.RdsDecoder()
        decoder.ingest(buildGroup(
            groupType = 2,
            blockC = (0xD7 shl 8) or 'R'.code
        ))

        assertEquals("ÖR", decoder.snapshots().single().rtA)
    }

    @Test
    fun repeatedAfCountDoesNotClearAccumulatedFrequencies() {
        val decoder = MainViewModel.RdsDecoder()
        decoder.ingest(buildGroup(groupType = 0, blockC = 0xE201))
        decoder.ingest(buildGroup(groupType = 0, blockC = 0x0002))
        decoder.ingest(buildGroup(groupType = 0, blockC = 0xE201))

        assertEquals(listOf("87.6", "87.7"), decoder.snapshots().single().af)
    }

    @Test
    fun afMethodBRetainsAlternativesForRepeatedTransmitterPairs() {
        val decoder = MainViewModel.RdsDecoder()
        decoder.ingest(buildGroup(groupType = 0, blockC = 0xE201))
        decoder.ingest(buildGroup(groupType = 0, blockC = 0x0102))
        decoder.ingest(buildGroup(groupType = 0, blockC = 0x0103))

        assertEquals(emptyList<String>(), decoder.snapshots().single().af)
        assertEquals(
            mapOf("87.6" to listOf("87.7", "87.8")),
            decoder.snapshots().single().afMethodB
        )
    }

    private fun build0ADiFrame(
        diIndex: Int,
        diBit: Int,
        pty: Int = 0,
        ta: Boolean = false,
        versionB: Boolean = false
    ): String {
        val blockA = 0x1234
        val blockB = (if (versionB) 0x0800 else 0) or
            (pty shl 5) or
            (if (ta) 0x0010 else 0) or
            (diBit shl 2) or
            (diIndex and 0x3)
        val blockC = 0x0000
        val blockD = 0x0000
        return "%04X%04X%04X%04X".format(blockA, blockB, blockC, blockD)
    }

    private fun buildGroup(
        groupType: Int,
        blockB: Int = groupType shl 12,
        blockC: Int = 0,
        blockD: Int = 0
    ): String {
        return "%04X%04X%04X%04X".format(0x1234, blockB, blockC, blockD)
    }

    private fun buildLongPsFrame(segment: Int, text: String, versionB: Boolean = false): String {
        val start = segment * 4
        val blockC = (text[start].code shl 8) or text[start + 1].code
        val blockD = (text[start + 2].code shl 8) or text[start + 3].code
        val blockB = (15 shl 12) or (if (versionB) 0x0800 else 0) or segment
        return "%04X%04X%04X%04X".format(0x1234, blockB, blockC, blockD)
    }
}
