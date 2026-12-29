package com.example

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoFixHigh
import androidx.compose.material.icons.filled.Compare
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.outlined.AutoFixHigh
import androidx.compose.material.icons.outlined.Compare
import androidx.compose.material.icons.outlined.History
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.NavigationRailItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.ui.StudioViewModel
import com.example.ui.components.ExportFormatSheet
import com.example.ui.components.ExportStatusDialog
import com.example.ui.components.OpticalDisclaimerDialog
import com.example.ui.screens.CompareScreen
import com.example.ui.screens.HistoryScreen
import com.example.ui.screens.StudioScreen
import com.example.ui.theme.JernihStudioTheme

private enum class StudioTab(
    val labelRes: Int,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector,
    val testTag: String
) {
    STUDIO(
        R.string.nav_studio,
        Icons.Filled.AutoFixHigh,
        Icons.Outlined.AutoFixHigh,
        "nav_tab_studio"
    ),
    COMPARE(
        R.string.nav_compare,
        Icons.Filled.Compare,
        Icons.Outlined.Compare,
        "nav_tab_compare"
    ),
    HISTORY(
        R.string.nav_history,
        Icons.Filled.History,
        Icons.Outlined.History,
        "nav_tab_history"
    )
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // STEP 1: Configure App Check with launch intent before any UI or Firebase calls
        configureAppCheck(this, intent)

        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.Transparent.toArgb()),
            navigationBarStyle = SystemBarStyle.dark(Color.Transparent.toArgb())
        )

        setContent {
            JernihStudioTheme {
                JernihStudioApp()
            }
        }
    }
}

@Composable
private fun JernihStudioApp(
    viewModel: StudioViewModel = viewModel()
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val savedProjects by viewModel.savedProjects.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    val context = LocalContext.current

    var currentTab by remember { mutableStateOf(StudioTab.STUDIO) }
    var nextPickAppends by remember { mutableStateOf(true) }

    BackHandler(enabled = currentTab != StudioTab.STUDIO) {
        currentTab = StudioTab.STUDIO
    }

    // Zero-permission multi-video Android Photo Picker (up to 10 videos at once)
    val multiVideoPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickMultipleVisualMedia(maxItems = 10)
    ) { uris ->
        if (uris.isNotEmpty()) {
            viewModel.onVideosSelected(uris, append = nextPickAppends)
            currentTab = StudioTab.STUDIO
        }
    }

    val openMultiVideoPicker: (Boolean) -> Unit = { append ->
        nextPickAppends = append
        multiVideoPicker.launch(
            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly)
        )
    }

    LaunchedEffect(uiState.snackMessage) {
        val message = uiState.snackMessage ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(message)
        viewModel.clearSnackMessage()
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val useRail = maxWidth >= 600.dp

        Scaffold(
            modifier = Modifier.fillMaxSize(),
            containerColor = MaterialTheme.colorScheme.background,
            contentWindowInsets = WindowInsets.safeDrawing,
            snackbarHost = { SnackbarHost(snackbarHostState) },
            bottomBar = {
                if (!useRail) {
                    NavigationBar(
                        containerColor = MaterialTheme.colorScheme.surface,
                        tonalElevation = 0.dp
                    ) {
                        StudioTab.entries.forEach { tab ->
                            val selected = currentTab == tab
                            NavigationBarItem(
                                selected = selected,
                                onClick = { currentTab = tab },
                                icon = {
                                    Icon(
                                        imageVector = if (selected) tab.selectedIcon else tab.unselectedIcon,
                                        contentDescription = stringResource(tab.labelRes)
                                    )
                                },
                                label = {
                                    Text(
                                        text = stringResource(tab.labelRes),
                                        style = MaterialTheme.typography.labelMedium
                                    )
                                },
                                colors = NavigationBarItemDefaults.colors(
                                    selectedIconColor = MaterialTheme.colorScheme.onPrimaryContainer,
                                    selectedTextColor = MaterialTheme.colorScheme.primary,
                                    indicatorColor = MaterialTheme.colorScheme.primaryContainer,
                                    unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                    unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant
                                ),
                                modifier = Modifier.testTag(tab.testTag)
                            )
                        }
                    }
                }
            }
        ) { innerPadding ->
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
            ) {
                if (useRail) {
                    NavigationRail(
                        containerColor = MaterialTheme.colorScheme.surface
                    ) {
                        StudioTab.entries.forEach { tab ->
                            val selected = currentTab == tab
                            NavigationRailItem(
                                selected = selected,
                                onClick = { currentTab = tab },
                                icon = {
                                    Icon(
                                        imageVector = if (selected) tab.selectedIcon else tab.unselectedIcon,
                                        contentDescription = stringResource(tab.labelRes)
                                    )
                                },
                                label = {
                                    Text(
                                        text = stringResource(tab.labelRes),
                                        style = MaterialTheme.typography.labelMedium
                                    )
                                },
                                colors = NavigationRailItemDefaults.colors(
                                    selectedIconColor = MaterialTheme.colorScheme.onPrimaryContainer,
                                    selectedTextColor = MaterialTheme.colorScheme.primary,
                                    indicatorColor = MaterialTheme.colorScheme.primaryContainer,
                                    unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                    unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant
                                ),
                                modifier = Modifier.testTag(tab.testTag)
                            )
                        }
                    }
                }

                when (currentTab) {
                    StudioTab.STUDIO -> StudioScreen(
                        uiState = uiState,
                        savedProjectCount = savedProjects.size,
                        onPickVideos = openMultiVideoPicker,
                        onSelectQueueItem = viewModel::activateItem,
                        onRemoveQueueItem = viewModel::removeQueueItem,
                        onScrubPosition = viewModel::onScrubPosition,
                        onRunAiDetection = viewModel::runAiDetectionForActive,
                        onRunBatchAiDetection = viewModel::runBatchAiDetection,
                        onSaveProject = viewModel::saveActiveProject,
                        onSaveAllProjects = viewModel::saveAllProjects,
                        onOpenExportSheet = { viewModel.setShowExportSheet(true) },
                        onSelectPreset = viewModel::selectPreset,
                        onUpdateParams = viewModel::updateParams,
                        onToggleFullFrame = viewModel::toggleApplyFullFrame,
                        onAddManualRegion = viewModel::addManualRegion,
                        onSelectRegion = viewModel::selectRegion,
                        onToggleRegionEnabled = viewModel::toggleRegionEnabled,
                        onDeleteRegion = viewModel::deleteRegion,
                        onMoveSelectedRegion = viewModel::moveActiveRegion,
                        onViewportModeChange = viewModel::setViewportMode,
                        onSplitFractionChange = viewModel::setSplitFraction,
                        onOpenHistory = { currentTab = StudioTab.HISTORY },
                        onOpenCompare = { currentTab = StudioTab.COMPARE },
                        onOpenDisclaimer = { viewModel.setShowDisclaimer(true) },
                        modifier = Modifier.weight(1f)
                    )

                    StudioTab.COMPARE -> CompareScreen(
                        uiState = uiState,
                        onSelectQueueItem = viewModel::activateItem,
                        onRemoveQueueItem = viewModel::removeQueueItem,
                        onAddMoreVideos = { openMultiVideoPicker(true) },
                        onSplitChange = viewModel::setSplitFraction,
                        onViewportModeChange = viewModel::setViewportMode,
                        onSaveProject = viewModel::saveActiveProject,
                        onOpenExportSheet = { viewModel.setShowExportSheet(true) },
                        onGoToStudio = { currentTab = StudioTab.STUDIO },
                        modifier = Modifier.weight(1f)
                    )

                    StudioTab.HISTORY -> HistoryScreen(
                        projects = savedProjects,
                        searchQuery = uiState.historySearchQuery,
                        exportedOnly = uiState.historyExportedOnly,
                        pendingDeleteProject = uiState.pendingDeleteProject,
                        onSearchChange = viewModel::setHistorySearch,
                        onExportedOnlyChange = viewModel::setHistoryExportedOnly,
                        onOpenProject = { project ->
                            viewModel.reopenProject(project) {
                                currentTab = StudioTab.COMPARE
                            }
                        },
                        onRequestDelete = viewModel::requestDeleteProject,
                        onDismissDelete = viewModel::dismissDeleteDialog,
                        onConfirmDelete = viewModel::confirmDeleteProject,
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }
    }

    if (uiState.showDisclaimerDialog) {
        OpticalDisclaimerDialog(onDismiss = { viewModel.setShowDisclaimer(false) })
    }

    if (uiState.showExportSheet) {
        ExportFormatSheet(
            queueCount = uiState.batchQueue.size,
            onExportPng = viewModel::exportActivePng,
            onExportMp4 = viewModel::exportActiveVideoMp4,
            onExportAllPng = viewModel::exportAllAsPng,
            onDismiss = { viewModel.setShowExportSheet(false) }
        )
    }

    ExportStatusDialog(
        state = uiState.exportState,
        onShare = { uriString, isVideo ->
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = if (isVideo) "video/mp4" else "image/png"
                putExtra(Intent.EXTRA_STREAM, Uri.parse(uriString))
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(Intent.createChooser(shareIntent, "Bagikan hasil restorasi"))
            viewModel.dismissExportState()
        },
        onDismiss = viewModel::dismissExportState
    )
}
