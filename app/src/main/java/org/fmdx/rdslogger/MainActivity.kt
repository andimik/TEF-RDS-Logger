package org.fmdx.rdslogger

import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.DocumentsContract
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.fmdx.rdslogger.ui.theme.TefRdsLoggerTheme
import androidx.core.content.edit

class MainActivity : ComponentActivity() {
    private val viewModel: MainViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = getSharedPreferences("rdslogger_prefs", MODE_PRIVATE)
        val lastIp = prefs.getString("last_ip", "").orEmpty()
        if (lastIp.isNotBlank()) {
            viewModel.updateIp(lastIp)
        }
        val saveMetadata = SaveMetadata(
            userName = prefs.getString("save_user_name", "").orEmpty(),
            location = prefs.getString("save_location", "").orEmpty(),
            notes = prefs.getString("save_notes", "").orEmpty(),
            frequency = prefs.getString("save_frequency", "").orEmpty()
        )
        viewModel.updateSaveMetadata(saveMetadata)
        viewModel.startIpDiscovery(applicationContext)
        if (savedInstanceState == null) {
            loadSpyIntent(intent)
        }

        setContent {
            TefRdsLoggerTheme {
                val uiState by viewModel.uiState.collectAsStateWithLifecycle()
                val snackbarHostState = remember { SnackbarHostState() }

                LaunchedEffect(uiState.ipAddress) {
                    prefs.edit { putString("last_ip", uiState.ipAddress.trim()) }
                }

                LaunchedEffect(Unit) {
                    viewModel.events.collect { event ->
                        when (event) {
                            is UiEvent.Message -> snackbarHostState.showSnackbar(event.text)
                        }
                    }
                }

                MainScreen(
                    state = uiState,
                    snackbarHostState = snackbarHostState,
                    onIpChange = viewModel::updateIp,
                    onToggleConnection = {
                        if (uiState.isRunning) viewModel.stop() else viewModel.start(uiState.ipAddress)
                    },
                    onDiscoveredIpSelected = viewModel::selectDiscoveredIp,
                    onDismissDiscoveredIpSelection = viewModel::dismissDiscoveredIpSelection,
                    onSave = { metadata ->
                        val normalizedMetadata = metadata.withNormalizedFrequency()
                        prefs.edit {
                            putString("save_user_name", normalizedMetadata.userName)
                            putString("save_location", normalizedMetadata.location)
                            putString("save_notes", normalizedMetadata.notes)
                            putString("save_frequency", normalizedMetadata.frequency)
                        }
                        viewModel.updateSaveMetadata(normalizedMetadata)
                        viewModel.saveToFile(applicationContext, normalizedMetadata)
                    },
                    onOpenLogs = ::openLogsFolder,
                    onLoadSavedLogs = { viewModel.loadSavedLogs(applicationContext) },
                    onLoadSavedLog = { viewModel.loadSavedSpyLog(applicationContext, it) },
                    onPlaybackRateChange = viewModel::setPlaybackRate,
                    onTogglePlayback = viewModel::togglePlayback,
                    onClear = viewModel::clearLines,
                    onQuit = { finish() }
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        loadSpyIntent(intent)
    }

    private fun loadSpyIntent(intent: Intent) {
        if (intent.action == Intent.ACTION_VIEW) {
            intent.data?.let { viewModel.loadSpyLog(applicationContext, it) }
        }
    }

    private fun openLogsFolder(): Boolean {
        val documentId = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            viewModel.sharedLogDocumentId()
        } else {
            "primary:Android/data/$packageName/files/${Environment.DIRECTORY_DOWNLOADS}"
        }
        val uri = DocumentsContract.buildDocumentUri(
            "com.android.externalstorage.documents",
            documentId
        )
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, DocumentsContract.Document.MIME_TYPE_DIR)
        }

        return try {
            startActivity(intent)
            true
        } catch (_: ActivityNotFoundException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }
}
