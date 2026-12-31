package org.fmdx.rdslogger

import android.content.Context
import android.content.ContentValues
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.OpenableColumns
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
import java.time.Clock
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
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

enum class PlaybackRate(val label: String, val speedMultiplier: Double?) {
    HALF_SPEED("0.5x speed", 0.5),
    NORMAL_SPEED("1x speed", 1.0),
    DOUBLE_SPEED("2x speed", 2.0),
    LOAD_ALL("Load all", null);

    companion object {
        fun atSliderPosition(position: Float): PlaybackRate =
            entries[position.roundToInt().coerceIn(0, entries.lastIndex)]
    }
}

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
    val savedLogs: List<SavedLogInfo> = emptyList(),
    val isLoadingSpyLog: Boolean = false,
    val loadedSpyLog: String? = null,
    val isPlaying: Boolean = false,
    val playbackPosition: Int = 0,
    val playbackTotal: Int = 0,
    val playbackRate: PlaybackRate = PlaybackRate.NORMAL_SPEED
)

internal data class RdsBlockStatus(
    val value: String,
    val isValid: Boolean
)

internal fun parseRdsBlockStatuses(line: String): List<RdsBlockStatus>? {
    val payload = line.substringBefore('@').filterNot(Char::isWhitespace)
    if (payload.length != 16) return null

    val blocks = payload.chunked(4)
    if (blocks.any { block ->
            block != "----" && block.any { char ->
                char !in '0'..'9' && char.uppercaseChar() !in 'A'..'F'
            }
        }
    ) {
        return null
    }

    return blocks.map { block -> RdsBlockStatus(block, block != "----") }
}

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
    private var playbackFrames: List<String> = emptyList()
    private var playbackJob: Job? = null
    private var savedLogLoadJob: Job? = null

    private val rdsSpyDataRegex = Regex("^(?:[0-9a-fA-F]{4}|----){4}$")
    private val timestampFormatter = DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm:ss", Locale.getDefault())
    private val reportTimestampFormatter = DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm:ss", Locale.ROOT)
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

    private fun afFrequency(value: Int): String {
        val frequency = 87.5 + (value.toDouble() / 10.0)
        return "%.1f".format(Locale.US, frequency)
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
        playbackJob?.cancel()
        savedLogLoadJob?.cancel()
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
        playbackJob?.cancel()
        savedLogLoadJob?.cancel()
        resetLog()
    }

    fun setPlaybackRate(rate: PlaybackRate) {
        _uiState.update { it.copy(playbackRate = rate) }
    }

    fun togglePlayback() {
        if (_uiState.value.isPlaying) {
            playbackJob?.cancel()
            _uiState.update { it.copy(isPlaying = false) }
        } else if (playbackFrames.isNotEmpty() && _uiState.value.playbackPosition < playbackFrames.size) {
            startPlayback()
        } else if (playbackFrames.isNotEmpty()) {
            val name = _uiState.value.loadedSpyLog
            val frames = playbackFrames
            resetLog()
            playbackFrames = frames
            _uiState.update { it.copy(loadedSpyLog = name, playbackTotal = frames.size) }
            startPlayback()
        }
    }

    fun loadSavedSpyLog(context: Context, name: String) {
        if (_uiState.value.isRunning) {
            sendMessage("Stop capture before loading a log")
            return
        }
        playbackJob?.cancel()
        savedLogLoadJob?.cancel()
        _uiState.update { it.copy(isLoadingSpyLog = true, isPlaying = false) }
        savedLogLoadJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                val frames = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val uri = findSharedLogUri(context, name)
                        ?: throw IOException("Could not find the saved log")
                    context.contentResolver.openInputStream(uri)?.bufferedReader()?.use(::readSpyFrames)
                        ?: throw IOException("Could not open the saved log")
                } else {
                    val file = File(logDirectory(context), name)
                    if (!file.isFile) throw IOException("Could not find the saved log")
                    file.inputStream().bufferedReader().use(::readSpyFrames)
                }
                beginPlayback(name, frames)
            } catch (e: IOException) {
                _uiState.update { it.copy(isLoadingSpyLog = false) }
                sendMessage("Failed to load log: ${e.localizedMessage ?: "file error"}")
            } catch (e: SecurityException) {
                _uiState.update { it.copy(isLoadingSpyLog = false) }
                sendMessage("Failed to load log: ${e.localizedMessage ?: "permission denied"}")
            }
        }
    }

    fun loadSpyLog(context: Context, uri: Uri) {
        if (_uiState.value.isRunning) {
            sendMessage("Stop capture before loading a log")
            return
        }
        playbackJob?.cancel()
        savedLogLoadJob?.cancel()
        _uiState.update { it.copy(isLoadingSpyLog = true, isPlaying = false) }
        savedLogLoadJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                val name = queryDisplayName(context, uri)
                if (!name.endsWith(".spy", ignoreCase = true)) {
                    throw IOException("Select a .spy file")
                }
                val frames = context.contentResolver.openInputStream(uri)
                    ?.bufferedReader()
                    ?.use(::readSpyFrames)
                    ?: throw IOException("Could not open the selected file")
                beginPlayback(name, frames)
            } catch (e: IOException) {
                _uiState.update { it.copy(isLoadingSpyLog = false) }
                sendMessage("Failed to load log: ${e.localizedMessage ?: "file error"}")
            } catch (e: SecurityException) {
                _uiState.update { it.copy(isLoadingSpyLog = false) }
                sendMessage("Failed to load log: ${e.localizedMessage ?: "permission denied"}")
            }
        }
    }

    private fun queryDisplayName(context: Context, uri: Uri): String {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (index >= 0) return cursor.getString(index)
                }
            }
        return uri.lastPathSegment?.substringAfterLast('/') ?: "selected file"
    }

    private fun beginPlayback(name: String, frames: List<String>) {
        if (frames.isEmpty()) throw IOException("The file contains no valid RDS Spy frames")
        resetLog()
        playbackFrames = frames
        _uiState.update {
            it.copy(
                loadedSpyLog = name,
                isLoadingSpyLog = false,
                isPlaying = true,
                playbackTotal = frames.size,
                playbackRate = PlaybackRate.NORMAL_SPEED
            )
        }
        startPlayback()
    }

    private fun startPlayback() {
        playbackJob?.cancel()
        _uiState.update { it.copy(isPlaying = true) }
        playbackJob = viewModelScope.launch(Dispatchers.IO) {
            while (isActive) {
                val position = _uiState.value.playbackPosition
                val frame = playbackFrames.getOrNull(position) ?: break
                handleIncomingPayload("G:\n$frame\n")
                _uiState.update { it.copy(playbackPosition = position + 1) }
                playbackDelayMillis(_uiState.value.playbackRate)
                    .takeIf { it > 0L }
                    ?.let { delay(it) }
            }
            _uiState.update { it.copy(isPlaying = false) }
        }
    }

    @VisibleForTesting
    internal fun parseSpyFrame(line: String): String? {
        val payload = line.substringAfterLast("G:").substringBefore('@')
            .filterNot(Char::isWhitespace)
        if (!rdsSpyDataRegex.matches(payload)) return null
        return payload.uppercase(Locale.ROOT)
    }

    private fun readSpyFrames(reader: BufferedReader): List<String> =
        reader.lineSequence().mapNotNull(::parseSpyFrame).toList()

    @VisibleForTesting
    internal fun playbackDelayMillis(rate: PlaybackRate): Long =
        rate.speedMultiplier
            ?.let { (104_000.0 / (1187.5 * it)).roundToLong() }
            ?: 0L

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
            val createdAt = ZonedDateTime.now(ZoneId.systemDefault())
            val decoderSnapshot = synchronized(rdsDecoder) {
                rdsDecoder.snapshots() to rdsDecoder.groupCounts()
            }
            val currentPi = allSnapshot.lastOrNull()
                ?.substringBefore('@')
                ?.replace(" ", "")
                ?.take(4)
            val reportService = decoderSnapshot.first
                .firstOrNull { it.pi == currentPi }
                ?: decoderSnapshot.first.lastOrNull()
            val receivedSince = allSnapshot.firstOrNull()
                ?.substringAfter('@', "")
                ?.takeIf(String::isNotBlank)
                ?: createdAt.format(reportTimestampFormatter)
            val report = buildSpyReport(
                metadata = metadata,
                service = reportService,
                groupCounts = decoderSnapshot.second,
                receivedBlockCount = snapshot.receivedBlockCount,
                errorBlockCount = snapshot.errorBlockCount,
                createdAt = createdAt,
                receivedSince = receivedSince
            )
            val linesToSave = buildList {
                add(buildMetadataHeader(metadata, createdAt))
                addAll(allSnapshot)
            }

            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    saveToSharedDownloads(context, fileName, linesToSave)
                    saveToSharedDownloads(
                        context,
                        reportFileName(fileName),
                        report,
                        "text/plain"
                    )
                } else {
                    val directory = logDirectory(context)
                    BufferedWriter(FileWriter(File(directory, fileName))).use { writer ->
                        linesToSave.forEach(writer::appendLine)
                    }
                    BufferedWriter(
                        FileWriter(File(directory, reportFileName(fileName)))
                    ).use { writer ->
                        report.forEach { writer.appendLine(it) }
                    }
                }
                sendMessage("Saved log and report: ${fileName.substringBeforeLast('.')}")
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

    private fun saveToSharedDownloads(
        context: Context,
        fileName: String,
        lines: List<String>,
        mimeType: String = "application/vnd.fmdx.rds-spy"
    ) {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
            // Avoid MediaStore appending a MIME-derived extension such as ".txt".
            put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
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

    private fun findSharedLogUri(context: Context, name: String): Uri? {
        val cursor = context.contentResolver.query(
            MediaStore.Downloads.EXTERNAL_CONTENT_URI,
            arrayOf(MediaStore.MediaColumns._ID),
            "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND ${MediaStore.MediaColumns.RELATIVE_PATH} = ?",
            arrayOf(name, sharedLogRelativePath),
            null
        ) ?: return null
        return cursor.use {
            if (!it.moveToFirst()) return null
            MediaStore.Downloads.EXTERNAL_CONTENT_URI.buildUpon()
                .appendPath(it.getLong(0).toString())
                .build()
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
        synchronized(rdsDecoder) {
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
                    decodedServices = emptyList(),
                    isLoadingSpyLog = false,
                    loadedSpyLog = null,
                    isPlaying = false,
                    playbackPosition = 0,
                    playbackTotal = 0
                )
            }
            playbackFrames = emptyList()
        }
    }

    @VisibleForTesting
    internal fun formatLine(line: String): String {
        val upper = line.uppercase(Locale.getDefault())
        return upper.chunked(4).joinToString(" ")
    }

    @VisibleForTesting
    internal fun buildFileName(lines: List<String>): String {
        val prefix = lines.asSequence()
            .mapNotNull { line ->
                val candidate = line.substringBefore('@')
                    .filterNot(Char::isWhitespace)
                    .take(4)
                candidate.takeIf { pi ->
                    pi.length == 4 && pi.all { ch ->
                        ch in '0'..'9' || ch.uppercaseChar() in 'A'..'F'
                    }
                }?.uppercase(Locale.ROOT)
            }
            .firstOrNull()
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

    @VisibleForTesting
    internal fun reportFileName(spyFileName: String): String =
        "${spyFileName.substringBeforeLast('.', spyFileName)}.txt"

    @VisibleForTesting
    internal fun buildSpyReport(
        metadata: SaveMetadata,
        service: RdsSnapshot?,
        groupCounts: LongArray,
        receivedBlockCount: Long,
        errorBlockCount: Long,
        createdAt: ZonedDateTime,
        receivedSince: String
    ): List<String> {
        val separator = "=".repeat(79)
        val totalGroups = groupCounts.sum()
        val frequency = metadata.withNormalizedFrequency().frequency.ifBlank { "unknown" }
        val errorPercent = if (receivedBlockCount == 0L) {
            "n/a"
        } else {
            String.format(
                Locale.ROOT,
                "%.1f%%",
                errorBlockCount * 100.0 / receivedBlockCount
            ).replace('.', ',')
        }
        val ptyText = service?.pty?.let { code ->
            "${service.ptyLabel ?: "Unknown"} ($code)"
        }.orEmpty()
        val lines = mutableListOf(
            separator,
            "RDS Spy Report           * TEF RDS Logger *",
            separator,
            "Frequency       : $frequency MHz",
            "Created         : ${createdAt.format(reportTimestampFormatter)}",
            "Receiving since : $receivedSince",
            "Best BER        : not available (not provided by receiver)",
            "CRC block errors: $errorPercent ($errorBlockCount of $receivedBlockCount blocks)",
            separator,
            "",
            "---/ Program \\-----------------------------------------------------------------",
            "",
            "PI   = ${service?.pi.orEmpty()}",
            "PS   = ${service?.ps.orEmpty()}",
            "TP   = ${service?.tp?.let { it.asRdsBit().toString() }.orEmpty()}   TA = ${service?.ta?.let { it.asRdsBit().toString() }.orEmpty()}",
            "M/S  = ${service?.ms?.let { it.asRdsBit().toString() }.orEmpty()}",
            "ECC  = ${service?.ecc?.let { "%02X".format(Locale.ROOT, it) }.orEmpty()}",
            "LIC  = ${service?.lic?.let { "%02X".format(Locale.ROOT, it) }.orEmpty()}",
            "DI   = ${service?.di?.joinToString(", ") { "${it.label}: ${it.value}" }.orEmpty()}",
            "PIN  = ${service?.pin.orEmpty()}",
            "PTY  = $ptyText",
            "PTYN = ${service?.ptyn.orEmpty()}",
            "",
            "Clock Time = ${service?.ct.orEmpty()}",
            "Time Error = ${service?.ctErrorText ?: service?.ctErrorSeconds?.let { String.format(Locale.ROOT, "%+d s", it) } ?: "not measured"}",
            "",
            "PS History:",
            "",
            "PTY History:",
            "",
            "---/ Radiotext \\---------------------------------------------------------------",
            "",
            "RT A/0  = ${formatReportText(service?.rtA)}",
            "RT B/1  = ${formatReportText(service?.rtB)}",
            "RT Flag = ${service?.rtAB?.let { it.asRdsBit().toString() }.orEmpty()}",
            "",
            "RT Plus:"
        )
        service?.rtPlus.orEmpty().forEachIndexed { index, tag ->
            lines += "Tag ${index + 1}    = $tag"
        }
        lines += listOf(
            "Raw Data = ${service?.rtPlusRawData?.takeIf { it.isNotEmpty() }?.joinToString(",") ?: "not captured"}",
            "",
            "RT History:",
            "",
            "---/ Alternative Frequencies \\-------------------------------------------------",
            "",
            "AF Method A:"
        )
        service?.af.orEmpty().forEachIndexed { index, af ->
            lines += "List ${index + 1} = ${af.replace('.', ',')} MHz"
        }
        lines += listOf("", "AF Method B:")
        service?.afMethodB.orEmpty().entries.forEachIndexed { index, (transmitter, alternatives) ->
            lines += "List ${index + 1} = $transmitter MHz -> ${
                alternatives.joinToString(", ") { "${it.replace('.', ',')} MHz" }
            }"
        }
        lines += listOf("", "---/ EON \\---------------------------------------------------------------------", "")
        (0 until 4).forEach { index ->
            val eon = service?.eon?.getOrNull(index)
            val eonPty = eon?.pty?.let { code ->
                val label = eon.ptyLabel ?: "Unknown"
                "$label / $label ($code)"
            }.orEmpty()
            lines += "EON ${index + 1}:   PI  = ${eon?.pi.orEmpty()}"
            lines += "         PS  = ${eon?.ps.orEmpty()}"
            lines += "         TP  = ${eon?.tp?.let { it.asRdsBit().toString() }.orEmpty()}   TA = ${eon?.ta?.let { it.asRdsBit().toString() }.orEmpty()}"
            lines += "         PTY = $eonPty"
            lines += ""
        }
        lines += listOf("---/ Group Statistics \\--------------------------------------------------------", "", "Group Proportion:")
        repeat(32) { index ->
            val groupType = index / 2
            val version = if (index % 2 == 0) 'A' else 'B'
            val count = groupCounts.getOrElse(index) { 0L }
            val proportion = if (totalGroups == 0L) 0.0 else count * 100.0 / totalGroups
            val percentage = String.format(Locale.ROOT, "%.1f", proportion).replace('.', ',')
            val countDetails = if (count > 0) "  ($count of $totalGroups)" else ""
            val groupLabel = groupType.toString()
            lines += " $groupLabel$version = $percentage %$countDetails"
        }
        return lines
    }

    private fun formatReportText(value: String?): String =
        value.orEmpty()
            .replace("\r", "<0D>")
            .replace("\n", "<0A>")
            .replace(" ", "_")
            .take(64)
            .padEnd(64, '_')

    private fun Boolean.asRdsBit(): Int = if (this) 1 else 0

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
                    synchronized(rdsDecoder) {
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
                }
                idx += 2
            } else {
                idx++
            }
        }
    }

    @VisibleForTesting
    internal class RdsDecoder(private val clock: Clock = Clock.systemUTC()) {
        private val services = mutableMapOf<String, RdsServiceState>()
        private val groupCounts = LongArray(32)
        private val rtPlusAid = 0x4BD7
        private var hasRtPlus = false

        fun reset() {
            services.clear()
            groupCounts.fill(0L)
            hasRtPlus = false
        }

        fun ingest(hexLine: String): RdsServiceState? {
            val sanitized = hexLine.trim()
            if (sanitized.length != 16 || !sanitized.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) return null
            val words = sanitized.chunked(4).map { it.toInt(16) }
            val pi = "%04X".format(words[0])
            val groupType = (words[1] shr 12) and 0xF
            val versionB = (words[1] and 0x0800) != 0
            groupCounts[groupType * 2 + if (versionB) 1 else 0]++
            val pty = (words[1] shr 5) and 0x1F
            val tp = (words[1] and 0x0400) != 0
            val ta = (words[1] and 0x0010) != 0
            val state = services.getOrPut(pi) { RdsServiceState(pi) }
            state.pty = pty
            state.tp = tp
            if (groupType == 0) state.ta = ta

            when (groupType) {
                0 -> handleBasicTuning(state, words, versionB)
                2 -> handleRadiotext(state, words, versionB)
                10 -> handlePtyn(state, words)
                3 -> handleOda(state, words)
                1 -> {
                    handlePin(state, words, versionB)
                    handleSlowLabeling(state, words, versionB)
                }
                11 -> handleRtPlus(state, words, versionB)
                8 -> if (!versionB) state.tmc = true
                14 -> handleEon(state, words, versionB)
                15 -> handleLongPs(state, words, versionB)
                4 -> handleCt(state, words, versionB)
            }
            return state
        }

        fun groupCounts(): LongArray = groupCounts.copyOf()

        fun snapshots(): List<RdsSnapshot> {
            return services.values.map { state ->
                RdsSnapshot(
                    pi = state.pi,
                    ps = state.psString(),
                    rt = state.rtString(),
                    rtAB = state.rtAB,
                    rtA = state.rtAString(),
                    rtB = state.rtBString(),
                    pty = state.pty,
                    ptyLabel = state.pty?.let { ptyLabels[it] },
                    tp = state.tp,
                    ta = state.ta,
                    ms = state.ms,
                    af = if (state.afMethod == AfMethod.B) emptyList() else state.afList(),
                    afMethodB = state.afMethodBList(),
                    longPs = state.longPsString(),
                    rtPlus = state.rtPlusTags.toList(),
                    rtPlusRawData = state.rtPlusRawData.toList(),
                    ptyn = state.ptynString(),
                    di = state.diFlags(),
                    eon = state.eonList(),
                    ecc = state.ecc,
                    eccCountry = state.ecc?.let { lookupEccCountry(state.pi, it) },
                    lic = state.lic,
                    licLanguage = state.lic?.let { licLanguages[it] ?: "Unknown" },
                    tmc = state.tmc,
                    pin = state.pin,
                    ct = state.ct,
                    ctErrorSeconds = state.ctErrorSeconds,
                    ctErrorText = state.ctErrorText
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
                    if (pos < psChars.size) {
                        mapValidChar(code)?.let { psChars[pos] = it }
                    }
                }
            state.ps = psChars.joinToString("")
            if (!versionB) {
                // DI is decoded from 0A groups; 0B still carries PS but no AF/DI updates.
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
            }
            state.updatePs()

            if (!versionB) {
                handleAfPair(state, c shr 8, c and 0xFF)
            }
        }

        private fun handleAfPair(state: RdsServiceState, first: Int, second: Int) {
            val countCode = when {
                first in 224..249 -> first
                second in 224..249 -> second
                else -> null
            }
            if (countCode != null) {
                if (first in 224..249 && second in 1..204) {
                    state.currentAfBHead = afFrequency(second)
                }
                if (state.afMethod == AfMethod.B) {
                    state.afCount = countCode - 224
                } else {
                    state.afMethod = AfMethod.A
                    decodeAfByte(state, first)
                    decodeAfByte(state, second)
                }
                return
            }

            if (first in 1..204 && second in 1..204) {
                val firstFrequency = afFrequency(first)
                val secondFrequency = afFrequency(second)
                val head = state.currentAfBHead
                if (head != null && (firstFrequency == head || secondFrequency == head)) {
                    state.afMethod = AfMethod.B
                    state.afs.clear()
                }
                if (state.afMethod == AfMethod.B) {
                    if (firstFrequency != head && head != null) {
                        state.afMethodBFrequencies.getOrPut(head) { linkedSetOf() }.add(firstFrequency)
                    }
                    if (secondFrequency != head && head != null) {
                        state.afMethodBFrequencies.getOrPut(head) { linkedSetOf() }.add(secondFrequency)
                    }
                } else if (state.afMethod == AfMethod.A) {
                    decodeAfByte(state, first)
                    decodeAfByte(state, second)
                }
                return
            }

            if (state.afMethod == AfMethod.A) {
                decodeAfByte(state, first)
                decodeAfByte(state, second)
            }
        }

        private fun decodeAfByte(state: RdsServiceState, value: Int) {
            when {
                value in 1..204 -> {
                    if (state.afCount <= 0 || state.afs.size >= state.afCount) return
                    state.afs.add(afFrequency(value))
                }
                value in 224..249 -> {
                    val count = value - 224
                    if (state.afCount != count) {
                        state.afCount = count
                        state.afs.clear()
                    }
                }
            }
        }

        private fun afFrequency(value: Int): String {
            val frequency = 87.5 + (value.toDouble() / 10.0)
            return "%.1f".format(Locale.US, frequency)
        }

        private fun handleRadiotext(state: RdsServiceState, words: List<Int>, versionB: Boolean) {
            val abFlag = (words[1] and 0x0010) != 0
            if (abFlag != state.rtAB) {
                state.rtAB = abFlag
                state.clearRt()
                if (abFlag) {
                    state.clearRtB()
                } else {
                    state.clearRtA()
                }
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
            val target = if (state.rtAB) state.rtB else state.rtA
            val rtChars = target.toMutableList()
            chars.forEachIndexed { idx, code ->
                val pos = start + idx
                if (pos in rtChars.indices) {
                    val ch = mapValidChar(code) ?: return@forEachIndexed
                    rtChars[pos] = ch
                }
            }
            val updated = rtChars.joinToString("")
            if (state.rtAB) {
                state.rtB = updated
            } else {
                state.rtA = updated
            }
            state.rt = updated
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

        private fun handleOda(state: RdsServiceState, words: List<Int>) {
            // Group 3A: AID in block D
            val aid = words[3]
            if (aid == rtPlusAid) hasRtPlus = true
            if (aid in tmcAids) state.tmc = true
        }

        private val tmcAids = setOf(0x1C00, 0x4D2C, 0x4D44, 0x4E2C)

        private val licLanguages = mapOf(
            0x00 to "Unknown", 0x01 to "Albanian", 0x02 to "Breton", 0x03 to "Catalan",
            0x04 to "Croatian", 0x05 to "Welsh", 0x06 to "Czech", 0x07 to "Danish",
            0x08 to "German", 0x09 to "English", 0x0A to "Spanish", 0x0B to "Esperanto",
            0x0C to "Estonian", 0x0D to "Basque", 0x0E to "Faroese", 0x0F to "French",
            0x10 to "Frisian", 0x11 to "Irish", 0x12 to "Gaelic", 0x13 to "Galician",
            0x14 to "Icelandic", 0x15 to "Italian", 0x16 to "Lappish", 0x17 to "Latin",
            0x18 to "Latvian", 0x19 to "Luxembourgish", 0x1A to "Lithuanian", 0x1B to "Hungarian",
            0x1C to "Maltese", 0x1D to "Dutch", 0x1E to "Norwegian", 0x1F to "Occitan",
            0x20 to "Polish", 0x21 to "Portuguese", 0x22 to "Romanian", 0x23 to "Romansh",
            0x24 to "Serbian", 0x25 to "Slovak", 0x26 to "Slovene", 0x27 to "Finnish",
            0x28 to "Swedish", 0x29 to "Turkish", 0x2A to "Flemish", 0x2B to "Walloon",
            0x40 to "Background sound / Clean feed", 0x45 to "Zulu", 0x46 to "Vietnamese",
            0x47 to "Uzbek", 0x48 to "Urdu", 0x49 to "Ukrainian", 0x4A to "Thai",
            0x4B to "Telugu", 0x4C to "Tatar", 0x4D to "Tamil", 0x4E to "Tajik",
            0x4F to "Swahili", 0x50 to "Sranan Tongo", 0x51 to "Somali", 0x52 to "Sinhalese",
            0x53 to "Shona", 0x54 to "Serbo-Croatian", 0x55 to "Ruthenian", 0x56 to "Russian",
            0x57 to "Quechua", 0x58 to "Pashto", 0x59 to "Punjabi", 0x5A to "Persian",
            0x5B to "Papiamento", 0x5C to "Oriya", 0x5D to "Nepali", 0x5E to "Ndebele",
            0x5F to "Marathi", 0x60 to "Moldovan", 0x61 to "Malay", 0x62 to "Malagasy",
            0x63 to "Macedonian", 0x64 to "Laotian", 0x65 to "Korean", 0x66 to "Khmer",
            0x67 to "Kazakh", 0x68 to "Kannada", 0x69 to "Japanese", 0x6A to "Indonesian",
            0x6B to "Hindi", 0x6C to "Hebrew", 0x6D to "Hausa", 0x6E to "Guarani",
            0x6F to "Gujarati", 0x70 to "Greek", 0x71 to "Georgian", 0x72 to "Fulah",
            0x73 to "Dari", 0x74 to "Chuvash", 0x75 to "Chinese", 0x76 to "Burmese",
            0x77 to "Bulgarian", 0x78 to "Bengali", 0x79 to "Belarusian", 0x7A to "Bambara",
            0x7B to "Azerbaijani", 0x7C to "Assamese", 0x7D to "Armenian", 0x7E to "Arabic",
            0x7F to "Amharic"
        )

        private fun handlePin(state: RdsServiceState, words: List<Int>, versionB: Boolean) {
            if (versionB) return
            state.pin = "%04X".format(words[3])
        }

        private fun handleSlowLabeling(state: RdsServiceState, words: List<Int>, versionB: Boolean) {
            if (versionB) return
            val blockC = words[2]
            val variant = (blockC shr 12) and 0x7
            when (variant) {
                0 -> state.ecc = blockC and 0xFF
                3 -> state.lic = blockC and 0xFF
            }
        }

        private fun lookupEccCountry(pi: String, ecc: Int): String {
            // ECC is interpreted together with the PI's first hexadecimal digit.
            val piCountryCode = pi.firstOrNull()?.digitToIntOrNull(16) ?: return "Unknown"
            if (piCountryCode == 0) return "Unknown"
            val row = eccCountryCodes[ecc]
                ?: if (ecc == 0) eccCountryCodes.getValue(0xE0) else return "Unknown"
            val countryCode = row.split('|').getOrNull(piCountryCode - 1) ?: return "Unknown"
            if (countryCode == "--") return "Unknown"
            return specialEccCountries[countryCode]
                ?: Locale.Builder().setRegion(countryCode).build()
                    .getDisplayCountry(Locale.ENGLISH).ifBlank { "Unknown" }
        }

        private val eccCountryCodes = mapOf(
            0xA0 to "US|US|US|US|US|US|US|US|US|US|US|--|US|US|--",
            0xA1 to "--|--|--|--|--|--|--|--|--|--|CA|CA|CA|CA|GL",
            0xA2 to "AI|AG|BEQ|FK|BB|BZ|KY|CR|CU|AR|BR|BBM|BAN|GP|BS",
            0xA3 to "BO|CO|JM|MQ|--|PY|NI|--|PA|DM|DO|CL|GD|TC|GY",
            0xA4 to "GT|HN|AW|--|MS|TT|PE|SR|UY|KN|LC|SV|HT|VE|VG",
            0xA5 to "--|--|--|--|--|--|--|--|--|--|MX|VC|MX|MX|MX",
            0xA6 to "--|--|--|--|--|--|--|--|--|--|--|--|--|--|PM",
            0xD0 to "CM|CF|DJ|MG|ML|AO|GQ|GA|GN|ZA|BF|CG|TG|BJ|MW",
            0xD1 to "NA|LR|GH|MR|ST|CV|SN|GM|BI|SH|BW|KM|TZ|ET|NG",
            0xD2 to "SL|ZW|MZ|UG|SZ|KE|SO|NE|TD|GW|CD|CI|--|ZM|ER",
            0xD3 to "--|--|EH|CAB|RW|LS|--|SC|--|MU|--|SD|--|--|--",
            0xD4 to "--|--|--|--|--|--|--|--|--|SS|--|--|--|--|--",
            0xE0 to "DE|DZ|AD|IL|IT|BE|RU|PS|AL|AT|HU|MT|DE|--|EG",
            0xE1 to "GR|CY|SM|CH|JO|FI|LU|BG|DK|GI|IQ|GB|LY|RO|FR",
            0xE2 to "MA|CZ|PL|VA|SK|SY|TN|--|LI|IS|MC|LT|RS|ES|NO",
            0xE3 to "ME|IE|TR|--|TJ|--|--|NL|LV|LB|AZ|HR|KZ|SE|BY",
            0xE4 to "MD|EE|MK|--|--|UA|XK|PT|SI|AM|UZ|GE|--|TM|BA",
            0xE5 to "--|--|KG|--|--|--|--|--|--|--|--|--|--|--|--",
            0xF0 to "ACT|NSW|VIC|QLD|SAU|WAU|TAS|NT|SA|AF|MM|CN|KP|BH|MY",
            0xF1 to "KI|BT|BD|PK|FJ|OM|NR|IR|NZ|SB|BN|LK|TW|KR|HK",
            0xF2 to "KW|QA|KH|WS|IN|MO|VN|PH|JP|SG|MV|ID|AE|NP|VU",
            0xF3 to "LA|TH|TO|--|--|--|--|CN|PG|--|YE|--|--|FM|MN",
            0xF4 to "--|--|--|--|--|--|--|--|CN|--|MH|--|--|--|--"
        )

        private val specialEccCountries = mapOf(
            "BEQ" to "Brazil / Ecuador",
            "BBM" to "Brazil / Bermuda",
            "BAN" to "Brazil / Netherlands Antilles",
            "CAB" to "Cabinda",
            "ACT" to "Australia (Australian Capital Territory)",
            "NSW" to "Australia (New South Wales)",
            "VIC" to "Australia (Victoria)",
            "QLD" to "Australia (Queensland)",
            "SAU" to "Australia (South Australia)",
            "WAU" to "Australia (Western Australia)",
            "TAS" to "Australia (Tasmania)",
            "NT" to "Australia (Northern Territory)",
            "XK" to "Kosovo"
        )

        private fun handleEon(state: RdsServiceState, words: List<Int>, versionB: Boolean) {
            val otherPi = "%04X".format(words[3])
            val otherService = state.eonServices.getOrPut(otherPi) {
                RdsServiceState.EonServiceState(otherPi)
            }
            otherService.tp = (words[1] and 0x0010) != 0

            if (versionB) {
                otherService.ta = (words[1] and 0x0008) != 0
                return
            }

            when (words[1] and 0x000F) {
                in 0..3 -> {
                    val segment = words[1] and 0x0003
                    val position = segment * 2
                    val firstChar = mapValidChar(words[2] shr 8) ?: return
                    val secondChar = mapValidChar(words[2] and 0x00FF) ?: return
                    otherService.psCharacters[position] = firstChar
                    otherService.psCharacters[position + 1] = secondChar
                    otherService.psSegments = otherService.psSegments or (1 shl segment)
                }
                13 -> {
                    otherService.pty = (words[2] shr 11) and 0x1F
                    otherService.ta = (words[2] and 0x0001) != 0
                }
            }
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
            val mjd = ((words[1] and 0x0003) shl 15) or (words[2] shr 1)
            val hour = ((words[2] and 0x0001) shl 4) or (words[3] shr 12)
            val minute = (words[3] shr 6) and 0x003F
            val offsetSign = if ((words[3] and 0x20) != 0) -1 else 1
            val offsetHalfHours = words[3] and 0x001F
            val offsetMinutes = offsetHalfHours * 30 * offsetSign
            val date = mjdToDate(mjd) ?: return
            val time = try {
                java.time.LocalTime.of(hour, minute)
            } catch (_: java.time.DateTimeException) {
                return
            }
            val broadcastUtcTime = LocalDateTime.of(date, time)
            val broadcastTime = broadcastUtcTime.toInstant(ZoneOffset.UTC)
            val localTime = broadcastUtcTime.plusMinutes(offsetMinutes.toLong())
            val localClockTime = String.format(
                Locale.ROOT,
                "%s %02d:%02d",
                localTime.toLocalDate(),
                localTime.hour,
                localTime.minute
            )
            val absoluteOffsetMinutes = kotlin.math.abs(offsetMinutes)
            val offsetText = String.format(
                Locale.ROOT,
                "UTC%s%02d:%02d",
                if (offsetMinutes < 0) "-" else "+",
                absoluteOffsetMinutes / 60,
                absoluteOffsetMinutes % 60
            )
            state.ct = "$localClockTime ($offsetText)"
            val actualInstant = clock.instant()
            val errorSeconds =
                ((broadcastTime.toEpochMilli() - actualInstant.toEpochMilli()) / 1000.0).roundToLong()
            state.ctErrorSeconds = errorSeconds
            state.ctErrorText = formatCtTimeError(broadcastUtcTime, actualInstant, errorSeconds)
        }

        private fun formatCtTimeError(
            broadcastUtcTime: LocalDateTime,
            actualInstant: Instant,
            errorSeconds: Long
        ): String {
            if (kotlin.math.abs(errorSeconds) <= 60) {
                return String.format(Locale.ROOT, "%+d s", errorSeconds)
            }

            val actualUtcTime = actualInstant.truncatedTo(ChronoUnit.SECONDS)
                .atOffset(ZoneOffset.UTC)
                .toLocalDateTime()
            var start = if (broadcastUtcTime.isAfter(actualUtcTime)) actualUtcTime else broadcastUtcTime
            val end = if (broadcastUtcTime.isAfter(actualUtcTime)) broadcastUtcTime else actualUtcTime

            val years = ChronoUnit.YEARS.between(start, end)
            start = start.plusYears(years)
            val months = ChronoUnit.MONTHS.between(start, end)
            start = start.plusMonths(months)
            val days = ChronoUnit.DAYS.between(start, end)
            start = start.plusDays(days)
            val hours = ChronoUnit.HOURS.between(start, end)
            start = start.plusHours(hours)
            val minutes = ChronoUnit.MINUTES.between(start, end)
            start = start.plusMinutes(minutes)
            val seconds = ChronoUnit.SECONDS.between(start, end)
            val parts = listOf(
                years to "year",
                months to "month",
                days to "day",
                hours to "hour",
                minutes to "minute",
                seconds to "second"
            ).filter { it.first > 0 }

            return (if (errorSeconds > 0) "+" else "-") +
                parts.joinToString(", ") { (value, unit) ->
                    "$value $unit${if (value == 1L) "" else "s"}"
                }
        }

        private fun handleRtPlus(state: RdsServiceState, words: List<Int>, versionB: Boolean) {
            if (versionB || !hasRtPlus) return
            val tag1Content = ((words[1] and 0x0007) shl 3) or ((words[2] shr 13) and 0x0007)
            val tag1Start = (words[2] shr 7) and 0x003F
            val tag1EncodedLength = (words[2] shr 1) and 0x003F
            val tag2Content = ((words[2] and 0x0001) shl 5) or ((words[3] shr 11) and 0x001F)
            val tag2Start = (words[3] shr 5) and 0x003F
            val tag2EncodedLength = words[3] and 0x001F

            state.rtPlusTags.clear()
            listOf(
                rtPlusLabel(tag1Content, state.rt, tag1Start, tag1EncodedLength + 1),
                rtPlusLabel(tag2Content, state.rt, tag2Start, tag2EncodedLength + 1)
            ).forEach { label ->
                if (label != null) state.rtPlusTags.add(label)
            }
            state.rtPlusRawData = listOf(
                tag1Content,
                tag1Start,
                tag1EncodedLength,
                tag2Content,
                tag2Start,
                tag2EncodedLength
            )
        }

        private fun rtPlusLabel(contentType: Int, rt: String, start: Int, len: Int): String? {
            if (len <= 0 || start < 0 || start + len > rt.length) return null
            val text = rt.drop(start).take(len).trim()
            if (text.isEmpty()) return null
            val label = rtPlusContentTypeLabels.getOrElse(contentType) { "Unknown" }
            if (contentType == 0) return null
            return "$label = $text"
        }

        private val rtPlusContentTypeLabels = listOf(
            "Dummy",
            "Item.Title", "Item.Album", "Item.Tracknumber", "Item.Artist", "Item.Composition",
            "Item.Movement", "Item.Conductor", "Item.Composer", "Item.Band", "Item.Comment",
            "Item.Genre", "Info.News", "Info.NewsLocal", "Info.StockMarket", "Info.Sport",
            "Info.Lottery", "Info.Horoscope", "Info.DailyDiversion", "Info.Health",
            "Info.Event", "Info.Scene", "Info.Cinema", "Info.TV", "Info.DateTime",
            "Info.Weather", "Info.Traffic", "Info.Alarm", "Info.Advertisement", "Info.URL",
            "Info.Other", "StationName.Short", "StationName.Long", "Programme.Now",
            "Programme.Next", "Programme.Part", "Programme.Host", "Programme.EditorialStaff",
            "Programme.Frequency", "Programme.Homepage", "Programme.Subchannel",
            "Phone.Hotline", "Phone.Studio", "Phone.Other", "SMS.Studio", "SMS.Other",
            "Email.Hotline", "Email.Studio", "Email.Other", "MMS.Other", "Chat",
            "Chat.Centre", "Vote.Question", "Vote.Centre", "Unknown", "Unknown", "Unknown",
            "Unknown", "Unknown", "Place", "Appointment", "Identifier", "Purchase", "GetData"
        )

        private fun handleLongPs(state: RdsServiceState, words: List<Int>, versionB: Boolean) {
            if (versionB) return
            val segment = words[1] and 0x7
            val chars = listOf(
                words[2] shr 8,
                words[2] and 0xFF,
                words[3] shr 8,
                words[3] and 0xFF
            )
            val pos = segment * 4
            chars.forEachIndexed { idx, code ->
                val target = pos + idx
                if (target in state.longPsBytes.indices) {
                    state.longPsBytes[target] = code.toByte()
                }
            }
            state.longPsSegments = state.longPsSegments or (1 shl segment)
        }

        private fun mapValidChar(code: Int): Char? {
            if (code !in 0x20..0xFF) return null
            return ebuCharset[code - 0x20]
        }

        private val ebuCharset = (
            " !\"#¤%&'()*+,-./" +
                "0123456789:;<=>?" +
                "@ABCDEFGHIJKLMNO" +
                "PQRSTUVWXYZ[\\]―_" +
                "‖abcdefghijklmno" +
                "pqrstuvwxyz{|}¯ " +
                "áàéèíìóòúùÑÇŞβ¡Ĳ" +
                "âäêëîïôöûüñçşǧıĳ" +
                "ªα©‰Ǧěňőπ€£$←↑→↓" +
                "º¹²³±İńűµ¿÷°¼½¾§" +
                "ÁÀÉÈÍÌÓÒÚÙŘČŠŽÐĿ" +
                "ÂÄÊËÎÏÔÖÛÜřčšžđŀ" +
                "ÃÅÆŒŷÝÕØÞŊŔĆŚŹŦð" +
                "ãåæœŵýõøþŋŕćśźŧ "
            ).toCharArray()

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
        var rtA: String = " ".repeat(64),
        var rtB: String = " ".repeat(64),
        var rtAB: Boolean = false,
        var ptyn: String = " ".repeat(8),
        val afs: MutableSet<String> = linkedSetOf(),
        var afCount: Int = 0,
        var pty: Int? = null,
        var tp: Boolean? = null,
        var ta: Boolean? = null,
        var ms: Boolean? = null,
        var tmc: Boolean = false,
        val longPsBytes: MutableList<Byte> = MutableList(32) { ' '.code.toByte() },
        var longPsSegments: Int = 0,
        val rtPlusTags: MutableList<String> = mutableListOf(),
        var rtPlusRawData: List<Int> = emptyList(),
        var di: List<Int> = listOf(-1, -1, -1, -1),
        val eonServices: MutableMap<String, EonServiceState> = linkedMapOf(),
        var afMethod: AfMethod? = null,
        var currentAfBHead: String? = null,
        val afMethodBFrequencies: MutableMap<String, MutableSet<String>> = linkedMapOf(),
        var ecc: Int? = null,
        var lic: Int? = null,
        var pin: String? = null,
        var ct: String? = null,
        var ctErrorSeconds: Long? = null,
        var ctErrorText: String? = null
    ) {
        internal data class EonServiceState(
            val pi: String,
            val psCharacters: CharArray = CharArray(8) { ' ' },
            var psSegments: Int = 0,
            var tp: Boolean? = null,
            var ta: Boolean? = null,
            var pty: Int? = null
        ) {
            fun snapshot(ptyLabel: String?): EonServiceSnapshot = EonServiceSnapshot(
                pi = pi,
                ps = String(psCharacters).takeIf { psSegments == 0x0F },
                tp = tp,
                ta = ta,
                pty = pty,
                ptyLabel = ptyLabel
            )
        }

        fun psString(): String? = psCommitted ?: ps.takeIf { it.isNotBlank() }
        fun rtString(): String? = rt.trim().takeIf { it.isNotEmpty() }
        fun rtAString(): String? = rtA.trim().takeIf { it.isNotEmpty() }
        fun rtBString(): String? = rtB.trim().takeIf { it.isNotEmpty() }
        fun afList(): List<String> = afs.toList()
        fun afMethodBList(): Map<String, List<String>> =
            afMethodBFrequencies.mapValues { (_, frequencies) -> frequencies.toList() }
        fun longPsString(): String? {
            if (longPsSegments != 0xFF) return null
            val bytes = ByteArray(longPsBytes.size) { index -> longPsBytes[index] }
            return String(bytes, Charsets.UTF_8).trimEnd().takeIf { it.isNotBlank() }
        }
        fun ptynString(): String? = ptyn.trim().takeIf { it.isNotEmpty() }
        fun eonList(): List<EonServiceSnapshot> =
            eonServices.values.map { it.snapshot(it.pty?.let { code -> ptyLabels[code] }) }
        fun diFlags(): List<DiFlag> {
            if (di.none { it >= 0 }) return emptyList()
            val labels = listOf("Dynamic PTY", "Compressed", "Artificial head", "Stereo/Mono")
            val flags = mutableListOf<DiFlag>()
            di.forEachIndexed { idx, bit ->
                if (bit >= 0 && idx in labels.indices) {
                    val value = when (idx) {
                        0 -> if (bit == 1) "Dynamic" else "Static"
                        1, 2 -> if (bit == 1) "On" else "Off"
                        3 -> if (bit == 1) "Stereo" else "Mono"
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
        fun clearRtA() {
            rtA = " ".repeat(64)
        }
        fun clearRtB() {
            rtB = " ".repeat(64)
        }

        fun updatePs() {
            val candidate = ps
            if (candidate.trim().length < 4 || candidate.isBlank()) return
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
    val rtAB: Boolean = false,
    val rtA: String? = null,
    val rtB: String? = null,
    val pty: Int?,
    val ptyLabel: String?,
    val tp: Boolean?,
    val ta: Boolean?,
    val ms: Boolean?,
    val af: List<String>,
    val afMethodB: Map<String, List<String>> = emptyMap(),
    val longPs: String? = null,
    val rtPlus: List<String> = emptyList(),
    val rtPlusRawData: List<Int> = emptyList(),
    val ptyn: String? = null,
    val di: List<DiFlag> = emptyList(),
    val eon: List<EonServiceSnapshot> = emptyList(),
    val ecc: Int? = null,
    val eccCountry: String? = null,
    val lic: Int? = null,
    val licLanguage: String? = null,
    val tmc: Boolean = false,
    val pin: String? = null,
    val ct: String? = null,
    val ctErrorSeconds: Long? = null,
    val ctErrorText: String? = null
)

data class EonServiceSnapshot(
    val pi: String,
    val ps: String?,
    val tp: Boolean?,
    val ta: Boolean?,
    val pty: Int?,
    val ptyLabel: String?
)

data class DiFlag(val label: String, val value: String)

internal enum class AfMethod {
    A,
    B
}
