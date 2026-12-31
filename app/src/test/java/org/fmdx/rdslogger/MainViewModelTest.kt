package org.fmdx.rdslogger

import java.io.File
import java.net.InetAddress
import java.nio.file.Files
import java.time.ZoneOffset
import java.time.ZonedDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MainViewModelTest {

    private val viewModel = MainViewModel()

    @Test
    fun formatLine_groupsEveryFourCharacters() {
        val formatted = viewModel.formatLine("1a2b3c4d5e6f7a7b")

        assertEquals("1A2B 3C4D 5E6F 7A7B", formatted)
    }

    @Test
    fun parseRdsBlockStatuses_marksErasedBlocksInvalid() {
        val statuses = parseRdsBlockStatuses("1A2B ---- 5E6F 7A7B @2026/12/12 14:40:00")

        assertEquals(listOf(true, false, true, true), statuses?.map { it.isValid })
        assertEquals(null, parseRdsBlockStatuses("1A2B ---- 5E6F"))
    }

    @Test
    fun buildFileName_usesFirstBlockPrefix() {
        val fileName = viewModel.buildFileName(listOf("1A2B 3C4D 5E6F 7A7B @2024/10/08 12:00:00"))

        assertTrue("Expected timestamped filename with prefix", Regex("^1A2B_\\d{8}_\\d{6}\\.spy$").matches(fileName))
    }

    @Test
    fun buildFileName_skipsFramesWithInvalidPiBlocks() {
        val fileName = viewModel.buildFileName(
            listOf(
                "---- 3C4D 5E6F 7A7B @2024/10/08 12:00:00",
                "9203 3C4D 5E6F 7A7B @2024/10/08 12:00:01"
            )
        )

        assertTrue("Expected first valid PI prefix", Regex("^9203_\\d{8}_\\d{6}\\.spy$").matches(fileName))
    }

    @Test
    fun buildFileName_fallsBackToRdsWhenPrefixInvalid() {
        val fileName = viewModel.buildFileName(listOf("--- invalid"))

        assertTrue("Expected fallback prefix", Regex("^rds_\\d{8}_\\d{6}\\.spy$").matches(fileName))
    }

    @Test
    fun distinctIpv4Addresses_removesDuplicatesAndIgnoresIpv6() {
        val addresses = listOf(
            InetAddress.getByName("192.168.1.10"),
            InetAddress.getByName("2001:db8::1"),
            InetAddress.getByName("192.168.1.10"),
            InetAddress.getByName("192.168.1.20")
        )

        assertEquals(
            listOf("192.168.1.10", "192.168.1.20"),
            distinctIpv4Addresses(addresses)
        )
    }

    @Test
    fun isTefLogbookBroadcast_acceptsTefChipRowsOnly() {
        assertTrue(isTefLogbookBroadcast("TEF6686,2.20,0,2026-12-06,87.6"))
        assertFalse(isTefLogbookBroadcast("Other_device,2.20,0,2026-12-06,87.6"))
        assertFalse(isTefLogbookBroadcast("TEF6686"))
    }

    @Test
    fun withNormalizedFrequency_addsZeroDecimalToWholeNumbersAndUsesCommaSeparator() {
        assertEquals("97,0", SaveMetadata(frequency = "97").withNormalizedFrequency().frequency)
        assertEquals("97,0", SaveMetadata(frequency = "97.0").withNormalizedFrequency().frequency)
        assertEquals("97,0", SaveMetadata(frequency = "97,0").withNormalizedFrequency().frequency)
    }

    @Test
    fun buildMetadataHeader_formatsTimestampAndEscapesAttributeValues() {
        val timestamp = ZonedDateTime.of(2024, 10, 8, 9, 19, 52, 0, ZoneOffset.UTC)
        val metadata = SaveMetadata(
            userName = """A&B"<""",
            location = "Town",
            notes = "Line 1\nLine 2",
            frequency = "87.6"
        )

        val header = viewModel.buildMetadataHeader(metadata, timestamp)

        assertEquals(
            """<recorder="TEF-RDS-Logger v${BuildConfig.VERSION_NAME}" date="2024-10-08" time="09-19-52" source="1" name="A&amp;B&quot;&lt;" location="Town" notes="Line 1&#10;Line 2" frequency="87,6">""",
            header
        )
    }

    @Test
    fun buildSpyReport_formatsDecodedStationAndGroupStatistics() {
        val service = RdsSnapshot(
            pi = "9203",
            ps = "TEST",
            rt = "Hello",
            pty = 1,
            ptyLabel = "News",
            tp = true,
            ta = false,
            ms = true,
            af = listOf("87.5"),
            rtPlus = listOf(
                "Item.Artist = Davide Damiani e Federico Pecchia",
                "Item.Title = Pecchia e Damiani"
            ),
            rtPlusRawData = listOf(4, 20, 33, 1, 0, 16),
            ct = "2025-02-09 12:34 (UTC+05:30)",
            ctErrorSeconds = -20,
            ctErrorText = "-20 s"
        )
        val groupCounts = LongArray(32).apply {
            this[0] = 3
            this[5] = 1
        }
        val createdAt = ZonedDateTime.of(2025, 2, 9, 15, 30, 57, 0, ZoneOffset.UTC)

        val report = viewModel.buildSpyReport(
            metadata = SaveMetadata(frequency = "106.0"),
            service = service,
            groupCounts = groupCounts,
            receivedBlockCount = 40,
            errorBlockCount = 2,
            createdAt = createdAt,
            receivedSince = "2025/02/09 15:28:45"
        )

        assertTrue(report.contains("Frequency       : 106,0 MHz"))
        assertTrue(report.contains("PI   = 9203"))
        assertTrue(report.contains("Best BER        : not available (not provided by receiver)"))
        assertTrue(report.contains("CRC block errors: 5,0% (2 of 40 blocks)"))
        assertTrue(report.contains("Clock Time = 2025-02-09 12:34 (UTC+05:30)"))
        assertTrue(report.contains("Time Error = -20 s"))
        assertTrue(report.contains("Tag 1    = Item.Artist = Davide Damiani e Federico Pecchia"))
        assertTrue(report.contains("Tag 2    = Item.Title = Pecchia e Damiani"))
        assertTrue(report.contains("Raw Data = 4,20,33,1,0,16"))
        assertTrue(report.contains(" 0A = 75,0 %  (3 of 4)"))
        assertTrue(report.contains(" 2B = 25,0 %  (1 of 4)"))
        assertTrue(report.contains(" 10A = 0,0 %"))
    }

    @Test
    fun reportFileName_keepsSpyBasenameAndChangesExtension() {
        assertEquals("9203_-_2025-02-09_15-30-51.txt", viewModel.reportFileName("9203_-_2025-02-09_15-30-51.spy"))
    }

    @Test
    fun handleIncomingPayload_parsesRdsSpyBlocks() {
        viewModel.handleIncomingPayload("G:\n1A2B3C4D5E6F7A7B\n")

        val lines = viewModel.uiState.value.lines
        assertEquals(1, lines.size)
        assertTrue("Expected formatted payload with timestamp", lines.first().startsWith("1A2B 3C4D 5E6F 7A7B @"))
    }

    @Test
    fun parseSpyFrame_acceptsSpyRowsAndSkipsMetadata() {
        assertEquals(
            "1A2B3C4D5E6F7A7B",
            viewModel.parseSpyFrame("1a2b 3c4d 5e6f 7a7b @2024/10/08 12:00:00")
        )
        assertEquals(null, viewModel.parseSpyFrame("""<recorder="TEF-RDS-Logger">"""))
        assertEquals(null, viewModel.parseSpyFrame("1A2B 3C4D invalid"))
    }

    @Test
    fun playbackDelayMillis_matchesFourPlaybackRates() {
        assertEquals(175L, viewModel.playbackDelayMillis(PlaybackRate.HALF_SPEED))
        assertEquals(88L, viewModel.playbackDelayMillis(PlaybackRate.NORMAL_SPEED))
        assertEquals(44L, viewModel.playbackDelayMillis(PlaybackRate.DOUBLE_SPEED))
        assertEquals(0L, viewModel.playbackDelayMillis(PlaybackRate.LOAD_ALL))
        assertEquals(PlaybackRate.NORMAL_SPEED, UiState().playbackRate)
        assertEquals(PlaybackRate.LOAD_ALL, PlaybackRate.atSliderPosition(3f))
    }

    @Test
    fun handleIncomingPayload_countsCrcErrorsIncludingSuppressedDuplicateGroups() {
        val group = "1A2B----5E6F7A7B"
        viewModel.handleIncomingPayload("G:\n$group\n")
        viewModel.handleIncomingPayload("G:\n$group\n")

        val state = viewModel.uiState.value
        assertEquals(8L, state.receivedBlockCount)
        assertEquals(2L, state.errorBlockCount)
        assertEquals(1, state.totalLines)

        viewModel.handleIncomingPayload("G:\nRESET-------\n")
        assertEquals(0L, viewModel.uiState.value.receivedBlockCount)
        assertEquals(0L, viewModel.uiState.value.errorBlockCount)
    }

    @Test
    fun clearLines_clearsDecodedServicesAndResetsDecoder() {
        viewModel.handleIncomingPayload("G:\n1A2B3C4D5E6F7A7B\n")
        assertEquals(listOf("1A2B"), viewModel.uiState.value.decodedServices.map { it.pi })

        viewModel.clearLines()

        assertTrue(viewModel.uiState.value.decodedServices.isEmpty())
        assertEquals(0L, viewModel.uiState.value.receivedBlockCount)
        viewModel.handleIncomingPayload("G:\n2A2B3C4D5E6F7A7B\n")
        assertEquals(listOf("2A2B"), viewModel.uiState.value.decodedServices.map { it.pi })
    }

    @Test
    fun handleIncomingPayload_ignoresMalformedBlockMarkers() {
        viewModel.handleIncomingPayload("G:\n1A2B3C4D5E6F7A--\n")

        assertEquals(0L, viewModel.uiState.value.receivedBlockCount)
        assertEquals(0L, viewModel.uiState.value.errorBlockCount)
    }

    @Test
    fun handleIncomingPayload_suppressesOnlyConsecutiveDuplicateLogLines() {
        val firstFrame = "1A2B3C4D5E6F7A7B"
        val otherFrame = "1A2B3C4D5E6F7A7C"

        viewModel.handleIncomingPayload("G:\n$firstFrame\n")
        viewModel.handleIncomingPayload("G:\n$firstFrame\n")
        viewModel.handleIncomingPayload("G:\n$otherFrame\n")
        viewModel.handleIncomingPayload("G:\n$firstFrame\n")

        assertEquals(3, viewModel.uiState.value.totalLines)

        viewModel.clearLines()
        viewModel.handleIncomingPayload("G:\n$firstFrame\n")
        assertEquals(1, viewModel.uiState.value.totalLines)
    }

    @Test
    fun handleIncomingPayload_keepsTotalLinesWhileWindowingDisplay() {
        repeat(1002) {
            val blockD = "%04X".format(it)
            viewModel.handleIncomingPayload("G:\n1A2B3C4D5E6F$blockD\n")
        }

        val state = viewModel.uiState.value
        assertEquals(1002, state.totalLines)
        assertEquals(1000, state.lines.size)
    }

    @Test
    fun listSavedLogs_includesSpyFilesSortedNewestFirst() {
        val directory = Files.createTempDirectory("saved-logs").toFile()
        try {
            File(directory, "older.spy").apply {
                writeText("old")
                setLastModified(1_000L)
            }
            File(directory, "notes.txt").writeText("not a log")
            val newerLog = File(directory, "newer.SPY").apply {
                writeText("new")
                setLastModified(2_000L)
            }

            val logs = requireNotNull(viewModel.listSavedLogs(directory))

            assertEquals(listOf("newer.SPY", "older.spy"), logs.map { it.name })
            assertEquals(3L, logs.last().sizeBytes)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun decodeLine_parsesPiGroupAndPty() {
        val decoded = MainViewModel.decodeLine("1A2B 3C4D 5E6F 7A7B @2024/10/08 12:00:00")

        requireNotNull(decoded)
        assertEquals("1A2B", decoded.pi)
        assertEquals("3B", decoded.group)
        assertEquals((0x3C4D shr 5) and 0x1F, decoded.pty)
    }
}
