package io.codima.installer

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import io.codima.installer.ui.CodimaInstallerScreen
import io.codima.installer.ui.InstallerViewModel

class MainActivity : ComponentActivity() {
    private val viewModel: InstallerViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        viewModel.handleUsbIntent(intent)

        setContent {
            val state by viewModel.uiState.collectAsState()
            val pickerLauncher = rememberLauncherForActivityResult(
                contract = ActivityResultContracts.OpenDocument()
            ) { uri ->
                if (uri != null) {
                    viewModel.loadBundleUri(uri)
                }
            }

            MaterialTheme(colorScheme = darkColorScheme()) {
                CodimaInstallerScreen(
                    state = state,
                    onPickBundle = {
                        pickerLauncher.launch(arrayOf("*/*"))
                    },
                    onDownloadLatest = { viewModel.downloadLatest() },
                    onRefreshUsb = { viewModel.refreshUsbStatus() },
                    onRequestUsbPermission = { viewModel.requestUsbPermission() },
                    onRequestShizukuPermission = { viewModel.requestShizukuPermission() },
                    onRunDoctor = { viewModel.runDoctor() },
                    onRunPwnOnly = { viewModel.runPwnOnly() },
                    onStartInstall = { viewModel.startInstall() },
                    onCancelInstall = { viewModel.cancelInstall() },
                    onToggleDisplayBootloader = { viewModel.setDisplayBootloader(it) },
                    onToggleSkipVerify = { viewModel.setSkipVerify(it) },
                    onToggleExternalInitrd = { viewModel.setExternalInitrd(it) },
                    onToggleAutoInstall = { viewModel.setAutoInstallLatest(it) },
                    onClearLogs = { viewModel.clearLogs() },
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        viewModel.onAppResumed()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        viewModel.handleUsbIntent(intent)
        viewModel.refreshUsbStatus()
    }
}
