package org.fmdx.rdslogger

import android.content.Context
import android.content.ContentValues
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import androidx.annotation.VisibleForTesting
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

data class UiState(
    val ipAddress: String = "",
    val discoveredIps: List<String> = emptyList(),
    val saveMetadata: SaveMetadata = SaveMetadata(),
    val isRunning: Boolean = false,
    val isSaving: Boolean = false,
    val isLoadingSavedLogs: Boolean = false,
    val lines: List<String> = emptyList(),
    val totalLines: Int = 0,
    val receivedBlockCount: Long = 0,
    val errorBlockCount: Long = 0,
    val decodedServices: List<RdsSnapshot> = emptyList(),
    val savedLogDirectory: String = "",
    val savedLogs: List<SavedLogInfo> = emptyList()
)

data class SaveMetadata(
    val userName: String = "",
    val location: String = "",
    val notes: String = "",
    val frequency: String = ""
)

internal fun SaveMetadata.withNormalizedFrequency(): SaveMetadata {
    val normalizedFrequency = frequency.replace('.', ',')
    val frequencyWithDecimal = if (normalizedFrequency.matches(Regex("[0-9]+"))) {
        "$normalizedFrequency,0"
    } else {
        normalizedFrequency
    }
    return copy(frequency = frequencyWithDecimal)
}

internal fun distinctIpv4Addresses(addresses: Iterable<InetAddress>): List<String> =
    addresses.filterIsInstance<Inet4Address>().mapNotNull { it.hostAddress }.distinct()

internal fun isTefLogbookBroadcast(message: String): Boolean =
    ',' in message &&
        message.substringBefore(',') in setOf("TEF6686", "TEF6687", "TEF6688", "TEF6689")

data class SavedLogInfo(
    val name: String,
    val sizeBytes: Long,
    val lastModified: Long
)

sealed interface UiEvent {
    data class Message(val text: String) : UiEvent
}

class MainViewModel : ViewModel() {
    private val _uiState = MutableStateFlow(UiState())
    val uiState: StateFlow<UiState> = _uiState.asStateFlow()

    private val eventsChannel = Channel<UiEvent>(Channel.BUFFERED)
    val events = eventsChannel.receiveAsFlow()

    private var tefSocket: Socket? = null
    private var tefJob: Job? = null
    private var ipDiscoveryStarted = false
    private var ipEditVersion = 0
    private var userStopped = false
    private val allLines = mutableListOf<String>()
    private var lastLoggedFrame: String? = null
    private val rdsDecoder = RdsDecoder()

    private val rdsSpyDataRegex = Regex("^(?:[0-9a-fA-F]{4}|----){4}$")
    private val timestampFormatter = DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm:ss", Locale.getDefault())
    private val filenameFormatter = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss", Locale.getDefault())
    private val headerDateFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd", Locale.ROOT)
    private val headerTimeFormatter = DateTimeFormatter.ofPattern("HH-mm-ss", Locale.ROOT)
    private val tefWifiPort = 7373
    private val tefDiscoveryPort = 9100
    private val tefDiscoveryWindowMillis = 5_000L
    private val tefDiscoveryPollMillis = 1_000
    private val tefHandshakeCommand = "?F\n"
    private val maxLines = 1000
    private val sharedLogFolderName = "TEF RDS Logger"
    private val sharedLogRelativePath = "${Environment.DIRECTORY_DOWNLOADS}/$sharedLogFolderName/"

    fun updateIp(ip: String) {
        ipEditVersion++
        _uiState.update { it.copy(ipAddress = ip) }
    }

    fun startIpDiscovery(context: Context) {
        if (ipDiscoveryStarted) return
        ipDiscoveryStarted = true
        val initialIpEditVersion = ipEditVersion

        viewModelScope.launch {
            try {
                val addresses = withContext(Dispatchers.IO) {
                    receiveTefAddresses(context.applicationContext)
                }
                if (
                    ipEditVersion != initialIpEditVersion ||
                    tefJob?.isActive == true ||
                    _uiState.value.isRunning
                ) {
                    return@launch
                }

                when (addresses.size) {
                    0 -> sendMessage("No TEF broadcast detected; enter the receiver IP manually")
                    1 -> {
                        updateIp(addresses.single())
                    }
                    else -> _uiState.update { it.copy(discoveredIps = addresses) }
                }
            } catch (e: IOException) {
                sendMessage("UDP discovery failed; enter the IP manually: ${e.localizedMessage ?: "network error"}")
            } catch (e: SecurityException) {
                sendMessage("UDP discovery failed; enter the IP manually: ${e.localizedMessage ?: "permission denied"}")
            }
        }
    }

    fun selectDiscoveredIp(ip: String) {
        if (ip !in _uiState.value.discoveredIps) return
        _uiState.update { it.copy(ipAddress = ip, discoveredIps = emptyList()) }
        ipEditVersion++
    }

    fun dismissDiscoveredIpSelection() {
        _uiState.update { it.copy(discoveredIps = emptyList()) }
    }

    fun updateSaveMetadata(metadata: SaveMetadata) {
        _uiState.update { it.copy(saveMetadata = metadata) }
    }

    fun start(ip: String = _uiState.value.ipAddress) {
        val trimmedIp = ip.trim()
        if (trimmedIp.isEmpty()) {
            sendMessage("Enter a valid host")
            return
        }
        if (_uiState.value.isRunning) return

        userStopped = false
        resetLog()
        connectTefWifi(trimmedIp)
    }

    fun stop() {
        userStopped = true
        tefJob?.cancel()
        tefSocket?.close()
        tefSocket = null
        _uiState.update { it.copy(isRunning = false) }
    }

    fun clearLines() {
        synchronized(allLines) {
            allLines.clear()
            lastLoggedFrame = null
        }
        _uiState.update {
            it.copy(
                lines = emptyList(),
                totalLines = 0,
                receivedBlockCount = 0,
                errorBlockCount = 0
            )
        }
    }

    fun saveToFile(context: Context, metadata: SaveMetadata) {
        val snapshot = _uiState.value
        if (snapshot.isRunning) {
            sendMessage("Stop capture before saving")
            return
        }
        val allSnapshot = synchronized(allLines) { allLines.toList() }
        if (allSnapshot.isEmpty()) {
            sendMessage("No data to save")
            return
        }

        _uiState.update { it.copy(isSaving = true) }

        viewModelScope.launch(Dispatchers.IO) {
            val fileName = buildFileName(allSnapshot)
            val linesToSave = buildList {
                add(buildMetadataHeader(metadata, ZonedDateTime.now(ZoneId.systemDefault())))
                addAll(allSnapshot)
            }

            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    saveToSharedDownloads(context, fileName, linesToSave)
                } else {
                    val file = File(logDirectory(context), fileName)
                    BufferedWriter(FileWriter(file)).use { writer ->
                        linesToSave.forEach { writer.appendLine(it) }
                    }
                }
                sendMessage("Saved to file: $fileName")
            } catch (e: IOException) {
                sendMessage("Failed to save file: ${e.localizedMessage ?: "storage error"}")
            } catch (e: SecurityException) {
                sendMessage("Failed to save file: ${e.localizedMessage ?: "permission denied"}")
            } finally {
                _uiState.update { it.copy(isSaving = false) }
            }
        }
    }

    fun loadSavedLogs(context: Context) {
        val isSharedStorage = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
        val directory = if (isSharedStorage) null else logDirectory(context)
        _uiState.update {
            it.copy(
                isLoadingSavedLogs = true,
                savedLogDirectory = directory?.absolutePath ?: sharedLogRelativePath,
                savedLogs = emptyList()
            )
        }

        viewModelScope.launch(Dispatchers.IO) {
            val logs = try {
                if (isSharedStorage) listSharedSavedLogs(context) else listSavedLogs(requireNotNull(directory))
            } catch (_: SecurityException) {
                null
            }
            if (logs == null) {
                _uiState.update { it.copy(isLoadingSavedLogs = false) }
                sendMessage("Unable to read saved logs")
            } else {
                _uiState.update { it.copy(isLoadingSavedLogs = false, savedLogs = logs) }
            }
        }
    }

    private fun saveToSharedDownloads(context: Context, fileName: String, lines: List<String>) {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
            // Avoid MediaStore appending a MIME-derived extension such as ".txt".
            put(MediaStore.MediaColumns.MIME_TYPE, "application/vnd.fmdx.rds-spy")
            put(MediaStore.MediaColumns.RELATIVE_PATH, sharedLogRelativePath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }

        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("Could not create the log file")

        try {
            val output = resolver.openOutputStream(uri)
                ?: throw IOException("Could not open the log file")
            BufferedWriter(OutputStreamWriter(output, Charsets.UTF_8)).use { writer ->
                lines.forEach { writer.appendLine(it) }
            }

            val publishValues = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }
            if (resolver.update(uri, publishValues, null, null) == 0) {
                throw IOException("Could not publish the log file")
            }
        } catch (e: IOException) {
            resolver.delete(uri, null, null)
            throw e
        } catch (e: SecurityException) {
            resolver.delete(uri, null, null)
            throw e
        }
    }

    private suspend fun receiveTefAddresses(context: Context): List<String> {
        val connectivityManager = context.getSystemService(ConnectivityManager::class.java)
            ?: throw IOException("Connectivity service is unavailable")
        val wifiNetwork = findWifiNetwork(connectivityManager)
        val wifiManager = context.getSystemService(WifiManager::class.java)
            ?: throw IOException("Wi-Fi service is unavailable")
        val multicastLock = wifiManager.createMulticastLock("tef_rds_logger_ip_discovery").apply {
            setReferenceCounted(false)
            acquire()
        }

        try {
            DatagramSocket(null).use { socket ->
                wifiNetwork?.bindSocket(socket)
                val anyIpv4Address = InetAddress.getByAddress(byteArrayOf(0, 0, 0, 0))
                socket.bind(InetSocketAddress(anyIpv4Address, tefDiscoveryPort))
                val deadline = SystemClock.elapsedRealtime() + tefDiscoveryWindowMillis
                val addresses = mutableListOf<InetAddress>()
                val buffer = ByteArray(1500)

                while (true) {
                    currentCoroutineContext().ensureActive()
                    val now = SystemClock.elapsedRealtime()
                    val remainingMillis = deadline - now
                    if (remainingMillis <= 0) break
                    socket.soTimeout = minOf(remainingMillis, tefDiscoveryPollMillis.toLong()).toInt()

                    val packet = DatagramPacket(buffer, buffer.size)
                    try {
                        socket.receive(packet)
                        val payload = String(packet.data, packet.offset, packet.length, Charsets.UTF_8)
                        if (isTefLogbookBroadcast(payload)) {
                            addresses.add(packet.address)
                        }
                    } catch (_: SocketTimeoutException) { }
                }

                return distinctIpv4Addresses(addresses)
            }
        } finally {
            if (multicastLock.isHeld) multicastLock.release()
        }
    }

    private suspend fun findWifiNetwork(connectivityManager: ConnectivityManager): Network? {
        val activeNetwork = connectivityManager.activeNetwork
        if (
            activeNetwork != null &&
            connectivityManager.getNetworkCapabilities(activeNetwork)
                ?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        ) {
            return activeNetwork
        }

        val availableWifi = CompletableDeferred<Network>()
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                availableWifi.complete(network)
            }
        }
        var callbackRegistered = false
        try {
            connectivityManager.registerNetworkCallback(
                NetworkRequest.Builder()
                    .clearCapabilities()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .build(),
                callback
            )
            callbackRegistered = true
            return withTimeoutOrNull(3_000) { availableWifi.await() }
        } finally {
            if (callbackRegistered) {
                connectivityManager.unregisterNetworkCallback(callback)
            }
        }
    }

    private fun listSharedSavedLogs(context: Context): List<SavedLogInfo>? {
        val projection = arrayOf(
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_MODIFIED
        )
        val cursor = context.contentResolver.query(
            MediaStore.Downloads.EXTERNAL_CONTENT_URI,
            projection,
            "${MediaStore.MediaColumns.RELATIVE_PATH} = ?",
            arrayOf(sharedLogRelativePath),
            "${MediaStore.MediaColumns.DATE_MODIFIED} DESC"
        ) ?: return null

        return cursor.use {
            val nameColumn = it.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
            val sizeColumn = it.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
            val modifiedColumn = it.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_MODIFIED)
            buildList {
                while (it.moveToNext()) {
                    val name = it.getString(nameColumn)
                    if (name.endsWith(".spy", ignoreCase = true)) {
                        add(
                            SavedLogInfo(
                                name = name,
                                sizeBytes = it.getLong(sizeColumn),
                                lastModified = it.getLong(modifiedColumn) * 1000
                            )
                        )
                    }
                }
            }
        }
    }

    @VisibleForTesting
    internal fun listSavedLogs(directory: File): List<SavedLogInfo>? {
        if (!directory.exists()) return emptyList()
        val files = directory.listFiles() ?: return null
        return files
            .filter { it.isFile && it.extension.equals("spy", ignoreCase = true) }
            .map { SavedLogInfo(it.name, it.length(), it.lastModified()) }
            .sortedByDescending { it.lastModified }
    }

    private fun logDirectory(context: Context): File =
        context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir

    internal fun sharedLogDocumentId(): String =
        "primary:${sharedLogRelativePath.trimEnd('/')}"

    private fun appendLine(formattedLine: String) {
        val timestamp = ZonedDateTime.now(ZoneId.systemDefault()).format(timestampFormatter)
        val withTime = "$formattedLine @$timestamp"
        val appended = synchronized(allLines) {
            if (formattedLine == lastLoggedFrame) {
                false
            } else {
                lastLoggedFrame = formattedLine
                allLines.add(withTime)
                true
            }
        }
        if (!appended) return

        _uiState.update { current ->
            val updated = (current.lines + withTime).takeLast(maxLines)
            current.copy(lines = updated, totalLines = current.totalLines + 1)
        }
    }

    private fun resetLog() {
        synchronized(allLines) {
            allLines.clear()
            lastLoggedFrame = null
        }
        rdsDecoder.reset()
        _uiState.update {
            it.copy(
                lines = emptyList(),
                totalLines = 0,
                receivedBlockCount = 0,
                errorBlockCount = 0,
                decodedServices = emptyList()
            )
        }
    }

    @VisibleForTesting
    internal fun formatLine(line: String): String {
        val upper = line.uppercase(Locale.getDefault())
        return upper.chunked(4).joinToString(" ")
    }

    @VisibleForTesting
    internal fun buildFileName(lines: List<String>): String {
        val prefix = lines.firstOrNull()
            ?.take(4)
            ?.takeIf { it.all { ch -> ch.isLetterOrDigit() && ch != '-' } }
            ?: "rds"
        val timestamp = ZonedDateTime.now(ZoneId.systemDefault()).format(filenameFormatter)
        return "${prefix}_$timestamp.spy"
    }

    @VisibleForTesting
    internal fun buildMetadataHeader(metadata: SaveMetadata, timestamp: ZonedDateTime): String {
        val date = timestamp.format(headerDateFormatter)
        val time = timestamp.format(headerTimeFormatter)
        val frequency = metadata.withNormalizedFrequency().frequency
        return """<recorder="${escapeXmlAttribute("TEF-RDS-Logger v${BuildConfig.VERSION_NAME}")}" date="$date" time="$time" source="1" name="${escapeXmlAttribute(metadata.userName)}" location="${escapeXmlAttribute(metadata.location)}" notes="${escapeXmlAttribute(metadata.notes)}" frequency="${escapeXmlAttribute(frequency)}">"""
    }

    private fun escapeXmlAttribute(value: String): String = value
        .replace("&", "&amp;")
        .replace("\"", "&quot;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("'", "&apos;")
        .replace("\r", "&#13;")
        .replace("\n", "&#10;")
        .replace("\t", "&#9;")

    private fun sendMessage(message: String) {
        viewModelScope.launch {
            eventsChannel.send(UiEvent.Message(message))
        }
    }

    override fun onCleared() {
        super.onCleared()
        stop()
    }

    private fun connectTefWifi(host: String) {
        tefJob?.cancel()
        tefJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                val socket = Socket()
                tefSocket = socket
                socket.connect(InetSocketAddress(host, tefWifiPort), 5_000)
                _uiState.update { it.copy(isRunning = true, lines = emptyList()) }

                val writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream()))
                writer.write(tefHandshakeCommand)
                writer.flush()

                val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
                while (isActive && !socket.isClosed) {
                    val line = reader.readLine() ?: break
                    val trimmed = line.trim()
                    if (trimmed.isEmpty()) continue
                    if (trimmed == "G:") {
                        val dataLine = reader.readLine() ?: break
                        handleIncomingPayload("G:\n${dataLine.trim()}")
                    } else if (trimmed.startsWith("G:")) {
                        handleIncomingPayload(trimmed)
                    }
                }
            } catch (t: Throwable) {
                if (!userStopped) {
                    sendMessage("Connection failed: ${t.localizedMessage ?: "unknown error"}")
                }
            } finally {
                tefSocket?.close()
                tefSocket = null
                if (!userStopped) {
                    _uiState.update { it.copy(isRunning = false) }
                }
            }
        }
    }

    @VisibleForTesting
    internal fun handleIncomingPayload(payload: String) {
        val lines = payload.replace("\r", "").lines()
        var idx = 0
        while (idx < lines.size) {
            if (lines[idx].trim() == "G:" && idx + 1 < lines.size) {
                val dataLine = lines[idx + 1].trim()
                if (dataLine.startsWith("RESET")) {
                    resetLog()
                } else if (rdsSpyDataRegex.matches(dataLine)) {
                    val errorBlocks = dataLine.chunked(4).count { it == "----" }
                    _uiState.update {
                        it.copy(
                            receivedBlockCount = it.receivedBlockCount + 4,
                            errorBlockCount = it.errorBlockCount + errorBlocks
                        )
                    }
                    appendLine(formatLine(dataLine))
                    rdsDecoder.ingest(dataLine)?.let {
                        _uiState.update { current ->
                            current.copy(decodedServices = rdsDecoder.snapshots())
                        }
                    }
                }
                idx += 2
            } else {
                idx++
            }
        }
    }

    @VisibleForTesting
    internal class RdsDecoder {
        private val services = mutableMapOf<String, RdsServiceState>()
        private val rtPlusAid = 0x4BD7
        private var hasRtPlus = false

        fun reset() {
            services.clear()
            hasRtPlus = false
        }

        fun ingest(hexLine: String): RdsServiceState? {
            val sanitized = hexLine.trim()
            if (sanitized.length != 16 || !sanitized.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) return null
            val words = sanitized.chunked(4).map { it.toInt(16) }
            val pi = "%04X".format(words[0])
            val groupType = (words[1] shr 12) and 0xF
            val versionB = (words[1] and 0x0800) != 0
            val pty = (words[1] shr 5) and 0x1F
            val tp = (words[1] and 0x0400) != 0
            val ta = (words[1] and 0x0010) != 0
            val state = services.getOrPut(pi) { RdsServiceState(pi) }
            state.pty = pty
            state.tp = tp
            state.ta = ta

            when (groupType) {
                0 -> handleBasicTuning(state, words, versionB)
                2 -> handleRadiotext(state, words, versionB)
                10 -> handlePtyn(state, words)
                3 -> handleOda(words)
                1 -> {
                    handlePin(state, words, versionB)
                    handleSlowLabeling(state, words, versionB)
                }
                11 -> handleRtPlus(state, words, versionB)
                14 -> handleEon(state, words, versionB)
                15 -> handleLongPs(state, words, versionB)
                4 -> handleCt(state, words, versionB)
            }
            return state
        }

        fun snapshots(): List<RdsSnapshot> {
            return services.values.map { state ->
                RdsSnapshot(
                    pi = state.pi,
                    ps = state.psString(),
                    rt = state.rtString(),
                    pty = state.pty,
                    ptyLabel = state.pty?.let { ptyLabels[it] },
                    tp = state.tp,
                    ta = state.ta,
                    ms = state.ms,
                    af = state.afList(),
                    longPs = state.longPsString(),
                    rtPlus = state.rtPlusTags.toList(),
                    ptyn = state.ptynString(),
                    di = state.diFlags(),
                    eon = state.eonList(),
                    ecc = state.ecc,
                    lic = state.lic,
                    pin = state.pin,
                    ct = state.ct
                )
            }.sortedBy { it.pi }
        }

        private fun handleBasicTuning(state: RdsServiceState, words: List<Int>, versionB: Boolean) {
            val segment = words[1] and 0x3
            val c = words[2]
            val d = words[3]
            state.ms = (words[1] and 0x0008) != 0
            val chars = if (versionB) {
                listOf(d shr 8, d and 0xFF)
            } else {
                listOf(c shr 8, c and 0xFF, d shr 8, d and 0xFF)
            }
            val psChars = state.ps.toMutableList()
            chars
                // PS is always conveyed in block D; ignore block C contents per IEC 62106 / UECP SLC layout
                .takeLast(2)
                .forEachIndexed { idx, code ->
                    val pos = segment * 2 + idx
                    if (pos < psChars.size && code in 0x20..0x7E) {
                        psChars[pos] = code.toChar()
                    }
                }
            state.ps = psChars.joinToString("")
            // DI bit in block B (bit2) with segment address in bits0-1
            val diIndex = words[1] and 0x3
            val diValue = (words[1] shr 2) and 0x1
            val diMutable = state.di.toMutableList()
            if (diIndex in diMutable.indices) {
                val previous = diMutable[diIndex]
                diMutable[diIndex] = diValue
                if (previous != diValue) {
                    logDiUpdate(state.pi, diIndex, diValue, words)
                }
            }
            state.di = diMutable
            state.updatePs()

            if (!versionB) {
                val byte1 = c shr 8
                val byte2 = c and 0xFF
                decodeAfByte(state, byte1)
                decodeAfByte(state, byte2)
            }
        }

        private fun decodeAfByte(state: RdsServiceState, value: Int) {
            when {
                value in 1..204 -> {
                    if (state.afCount > 0 && state.afs.size >= state.afCount) return
                    val freq = 87.5 + (value.toDouble() / 10.0)
                    state.afs.add("%.1f".format(Locale.US, freq))
                }
                value in 224..249 -> {
                    state.afCount = value - 224
                    state.afs.clear()
                }
            }
        }

        private fun handleRadiotext(state: RdsServiceState, words: List<Int>, versionB: Boolean) {
            val abFlag = (words[1] and 0x0010) != 0
            if (abFlag != state.rtAB) {
                state.rtAB = abFlag
                state.clearRt()
            }
            val segment = words[1] and 0x0F
            if (versionB) {
                val pos = segment * 2
                writeRtChars(state, pos, listOf(words[3] shr 8, words[3] and 0xFF))
            } else {
                val pos = segment * 4
                writeRtChars(state, pos, listOf(words[2] shr 8, words[2] and 0xFF, words[3] shr 8, words[3] and 0xFF))
            }
        }

        private fun writeRtChars(state: RdsServiceState, start: Int, chars: List<Int>) {
            val rtChars = state.rt.toMutableList()
            chars.forEachIndexed { idx, code ->
                val pos = start + idx
                if (pos in rtChars.indices) {
                    val ch = mapValidChar(code) ?: return@forEachIndexed
                    rtChars[pos] = ch
                }
            }
            state.rt = rtChars.joinToString("")
        }

        private fun handlePtyn(state: RdsServiceState, words: List<Int>) {
            val segment = words[1] and 0x0F
            val chars = listOf(words[2] shr 8, words[2] and 0xFF)
            val ptynChars = state.ptyn.toMutableList()
            chars.forEachIndexed { idx, code ->
                val pos = segment * 2 + idx
                if (pos in ptynChars.indices) {
                    val ch = mapValidChar(code) ?: return@forEachIndexed
                    ptynChars[pos] = ch
                }
            }
            state.ptyn = ptynChars.joinToString("")
        }

        private fun handleOda(words: List<Int>) {
            // Group 3A: AID in block D
            val aid = words[3]
            if (aid == rtPlusAid) hasRtPlus = true
        }

        private fun handlePin(state: RdsServiceState, words: List<Int>, versionB: Boolean) {
            if (versionB) return
            state.pin = "%04X".format(words[3])
        }

        private fun handleSlowLabeling(state: RdsServiceState, words: List<Int>, versionB: Boolean) {
            if (versionB) return
            val blockC = words[2]
            val blockD = words[3]
            val variant = (blockC shr 12) and 0x7
            val data = ((blockC and 0xF) shl 8) or (blockD and 0xFF)
            // Variant 0 of type 1A carries the Extended Country Code (ECC) per UECP/IEC 62106.
            if (variant == 0) {
                state.ecc = data and 0xFF
            }
        }

        private fun handleEon(state: RdsServiceState, words: List<Int>, versionB: Boolean) {
            if (versionB) return
            val otherPi = "%04X".format(words[2])
            state.eonPis.add(otherPi)
        }

        private fun logDiUpdate(pi: String, index: Int, value: Int, words: List<Int>) {
            val blocks = words.joinToString(" ") { "%04X".format(it) }
            Log.d(
                TAG,
                "DI update pi=$pi idx=$index value=$value blocks=$blocks"
            )
        }

        private fun handleCt(state: RdsServiceState, words: List<Int>, versionB: Boolean) {
            if (versionB) return
            val mjd = (words[2] shl 15) or (words[3] shr 1)
            val minute = ((words[3] and 0x01) shl 5) + ((words[2] shr 0) and 0x1F)
            val hour = (words[3] shr 6) and 0x1F
            val offsetSign = if ((words[3] and 0x20) != 0) -1 else 1
            val offsetHalfHours = (words[3] shr 0) and 0x1F
            val offsetMinutes = offsetHalfHours * 30 * offsetSign
            val date = mjdToDate(mjd) ?: return
            val time = try {
                java.time.LocalTime.of(hour, minute)
            } catch (_: Throwable) {
                return
            }
            val formatted = "$date ${time.toString().padEnd(5, '0')} (UTC${if (offsetMinutes >= 0) "+" else ""}${offsetMinutes / 60})"
            state.ct = formatted
        }

        private fun handleRtPlus(state: RdsServiceState, words: List<Int>, versionB: Boolean) {
            if (versionB || !hasRtPlus) return
            val tag1Content = (words[2] shr 12) and 0x0F
            val tag1Start = (words[2] shr 6) and 0x3F
            val tag1Len = words[2] and 0x3F
            val tag2Content = (words[3] shr 12) and 0x0F
            val tag2Start = (words[3] shr 6) and 0x3F
            val tag2Len = words[3] and 0x3F
            state.rtPlusTags.clear()
            listOf(
                rtPlusLabel(tag1Content, state.rt, tag1Start, tag1Len),
                rtPlusLabel(tag2Content, state.rt, tag2Start, tag2Len)
            ).forEach { label ->
                if (label != null) state.rtPlusTags.add(label)
            }
        }

        private fun rtPlusLabel(contentType: Int, rt: String, start: Int, len: Int): String? {
            if (len <= 0 || start < 0 || start + len > rt.length) return null
            val text = rt.drop(start).take(len).trim()
            if (text.isEmpty()) return null
            val label = when (contentType) {
                1 -> "Item.Title"
                4 -> "Artist"
                31 -> "Info"
                32 -> "News"
                36 -> "Sport"
                39 -> "Weather"
                else -> "Tag$contentType"
            }
            return "$label: $text"
        }

        private fun handleLongPs(state: RdsServiceState, words: List<Int>, versionB: Boolean) {
            if (!versionB) return
            val segment = words[1] and 0x0F
            val chars = listOf(words[3] shr 8, words[3] and 0xFF)
            val pos = segment * 2
            val longPsChars = state.longPs.toMutableList()
            chars.forEachIndexed { idx, code ->
                val target = pos + idx
                if (target in longPsChars.indices) {
                    val ch = mapValidChar(code) ?: return@forEachIndexed
                    longPsChars[target] = ch
                }
            }
            state.longPs = longPsChars.joinToString("")
        }

        private fun mapValidChar(code: Int): Char? {
            return when (code) {
                in 0x20..0x7E -> code.toChar()
                0x00 -> ' '
                else -> null
            }
        }

        private fun mjdToDate(mjd: Int): java.time.LocalDate? {
            if (mjd <= 0) return null
            var k = mjd + 2400001 + 68569
            val n = (4 * k) / 146097
            k -= (146097 * n + 3) / 4
            val i = (4000 * (k + 1)) / 1461001
            k = k - (1461 * i) / 4 + 31
            val j = (80 * k) / 2447
            val day = k - (2447 * j) / 80
            k = j / 11
            val month = j + 2 - 12 * k
            val year = 100 * (n - 49) + i + k
            return try {
                java.time.LocalDate.of(year, month, day)
            } catch (_: Throwable) {
                null
            }
        }

        companion object {
            private const val TAG = "RdsDecoder"
        }
    }

    internal data class RdsServiceState(
        val pi: String,
        var ps: String = " ".repeat(8),
        var psCandidate: String = "",
        var psRepeat: Int = 0,
        var psCommitted: String? = null,
        var rt: String = " ".repeat(64),
        var rtAB: Boolean = false,
        var ptyn: String = " ".repeat(8),
        val afs: MutableSet<String> = linkedSetOf(),
        var afCount: Int = 0,
        var pty: Int? = null,
        var tp: Boolean? = null,
        var ta: Boolean? = null,
        var ms: Boolean? = null,
        var longPs: String = " ".repeat(64),
        val rtPlusTags: MutableList<String> = mutableListOf(),
        var di: List<Int> = listOf(-1, -1, -1, -1),
        val eonPis: MutableSet<String> = linkedSetOf(),
        var ecc: Int? = null,
        var lic: String? = null,
        var pin: String? = null,
        var ct: String? = null
    ) {
        fun psString(): String? = psCommitted ?: ps.trim().takeIf { it.isNotEmpty() }
        fun rtString(): String? = rt.trim().takeIf { it.isNotEmpty() }
        fun afList(): List<String> = afs.toList()
        fun longPsString(): String? = longPs.trim().takeIf { it.isNotEmpty() }
        fun ptynString(): String? = ptyn.trim().takeIf { it.isNotEmpty() }
        fun eonList(): List<String> = eonPis.toList()
        fun diFlags(): List<DiFlag> {
            if (di.none { it >= 0 }) return emptyList()
            val labels = listOf("Stereo/Mono", "Artificial head", "Compressed", "Dynamic PTY")
            val flags = mutableListOf<DiFlag>()
            di.forEachIndexed { idx, bit ->
                if (bit >= 0 && idx in labels.indices) {
                    val value = when (idx) {
                        0 -> if (bit == 1) "Stereo" else "Mono"
                        1 -> if (bit == 1) "On" else "Off"
                        2 -> if (bit == 1) "On" else "Off"
                        3 -> if (bit == 1) "Dynamic" else "Static"
                        else -> return@forEachIndexed
                    }
                    flags.add(DiFlag(labels[idx], value))
                }
            }
            return flags
        }
        fun clearRt() {
            rt = " ".repeat(64)
        }

        fun updatePs() {
            val candidate = ps.trim()
            if (candidate.length < 4 || candidate.isBlank()) return
            if (candidate != psCandidate) {
                psCandidate = candidate
                psRepeat = 1
            } else {
                psRepeat++
            }
            if (psRepeat >= 3) {
                psCommitted = psCandidate
            }
        }
    }

    companion object {
        fun decodeLine(line: String): DecodedGroup? {
            val payload = line.substringBefore("@").replace(" ", "").trim()
            if (payload.length != 16 || !payload.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) return null
            val chunks = payload.chunked(4)
            val words = chunks.map { it.toInt(16) }
            val blockB = words[1]
            val groupType = (blockB shr 12) and 0xF
            val version = if ((blockB and 0x0800) != 0) 'B' else 'A'
            val pty = (blockB shr 5) and 0x1F
            val pi = "%04X".format(words[0])
            val groupCode = "%X$version".format(groupType)
            return DecodedGroup(pi = pi, group = groupCode, pty = pty, raw = line)
        }

        fun decodeLines(lines: List<String>, limit: Int = 200): List<DecodedGroup> {
            return lines.takeLast(limit).mapNotNull { decodeLine(it) }
        }

        private val ptyLabels = listOf(
            "None", "News", "Current Affairs", "Information", "Sport", "Education",
            "Drama", "Culture", "Science", "Varied", "Pop Music", "Rock Music",
            "Easy Listening", "Light Classical", "Serious Classical", "Other Music",
            "Weather", "Finance", "Children’s", "Social Affairs", "Religion", "Phone-In",
            "Travel", "Leisure", "Jazz", "Country", "National Music", "Oldies",
            "Folk", "Documentary", "Alarm Test", "Alarm"
        )
    }
}

data class DecodedGroup(
    val pi: String,
    val group: String,
    val pty: Int,
    val raw: String
)

data class RdsSnapshot(
    val pi: String,
    val ps: String?,
    val rt: String?,
    val pty: Int?,
    val ptyLabel: String?,
    val tp: Boolean?,
    val ta: Boolean?,
    val ms: Boolean?,
    val af: List<String>,
    val longPs: String? = null,
    val rtPlus: List<String> = emptyList(),
    val ptyn: String? = null,
    val di: List<DiFlag> = emptyList(),
    val eon: List<String> = emptyList(),
    val ecc: Int? = null,
    val lic: String? = null,
    val pin: String? = null,
    val ct: String? = null
)

data class DiFlag(val label: String, val value: String)
