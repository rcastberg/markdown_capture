package org.castberg.markdowncapture

import android.os.Bundle
import android.os.PowerManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import org.castberg.markdowncapture.ui.*
import org.castberg.markdowncapture.ui.theme.MarkdownCaptureTheme

class MainActivity : ComponentActivity() {

    private val viewModel: MainViewModel by viewModels()

    override fun onStart() {
        super.onStart()
        viewModel.startInactivityTimer()
        // Captures that failed while the screen was off get another go now.
        viewModel.recoverFailedCaptures()
    }

    override fun onStop() {
        super.onStop()
        viewModel.cancelInactivityTimer()
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        // Auto-close on screen-off only when nothing would be lost (see canAutoClose).
        if (!pm.isInteractive && viewModel.canAutoClose) finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            MarkdownCaptureTheme {
                val settings by viewModel.settings.collectAsState()
                val history  by viewModel.history.collectAsState()
                val context  = LocalContext.current

                LaunchedEffect(Unit) {
                    viewModel.finishEvent.collect { finish() }
                }

                LaunchedEffect(viewModel.saveMessage) {
                    viewModel.saveMessage?.let { msg ->
                        Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                        viewModel.clearSaveMessage()
                    }
                }

                when (val screen = viewModel.screen) {
                    is MainViewModel.Screen.Camera -> CameraScreen(
                        outputFolderUri      = settings.outputFolderUri,
                        imageQuality         = settings.imageQuality,
                        history              = history,
                        tabNames             = settings.tabs.map { it.name },
                        activeTabIndex       = viewModel.activeTabIndex,
                        isMultiMode          = viewModel.isMultiMode,
                        pendingImageCount    = viewModel.pendingImageCount,
                        backgroundJobCount   = viewModel.backgroundJobCount,
                        onImageCaptured      = viewModel::onImageCaptured,
                        onNavigateToSettings = viewModel::navigateToSettings,
                        onViewCapture        = viewModel::viewCapture,
                        onSetActiveTab       = viewModel::onTabSelected,
                        onToggleMultiMode    = viewModel::toggleMultiMode,
                        onSendMultiImages    = viewModel::onSendMultiImages,
                        isContextMode        = viewModel.isContextMode,
                        onToggleContextMode  = viewModel::toggleContextMode,
                        contextDialogImageCount = when (val p = viewModel.pendingContext) {
                            is MainViewModel.PendingContext.Single -> 1
                            is MainViewModel.PendingContext.Multi  -> p.count
                            null -> null
                        },
                        onSubmitContext         = viewModel::submitContext,
                        onDiscardPendingContext = viewModel::discardPendingContext
                    )
                    is MainViewModel.Screen.Settings -> SettingsScreen(
                        settings       = settings,
                        onSave         = viewModel::saveSettings,
                        onNavigateBack = viewModel::navigateToCamera
                    )
                    is MainViewModel.Screen.Processing -> ProcessingScreen(step = screen.step)
                    is MainViewModel.Screen.ViewCapture -> CaptureDetailScreen(
                        record     = screen.record,
                        tabNames   = settings.tabs.map { it.name },
                        onResubmit = { tabIndex, replace -> viewModel.resubmit(screen.record, tabIndex, replace) },
                        onClose    = viewModel::navigateToCamera
                    )
                    is MainViewModel.Screen.Error -> ErrorScreen(
                        message  = screen.message,
                        canRetry = screen.imageBytes != null,
                        onRetry  = viewModel::retry,
                        onRetake = viewModel::retake
                    )
                }
            }
        }
    }
}
