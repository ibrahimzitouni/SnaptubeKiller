package com.example

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.Crossfade
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.data.HistoryItem
import com.example.data.UrlExtractor
import com.example.engine.EngineUpdateResult
import com.example.ui.DownloadsScreen
import com.example.ui.DownloadsViewModel
import com.example.ui.FormatFetchState
import com.example.ui.FormatPickerBottomSheet
import com.example.ui.SettingsScreen
import com.example.ui.theme.SnapFetchTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            SnapFetchTheme {
                SnapFetchAppRoot()
            }
        }
    }
}

@Composable
private fun SnapFetchAppRoot(
    viewModel: DownloadsViewModel = viewModel()
) {
    val context = LocalContext.current
    val activeJobs by viewModel.activeJobs.collectAsStateWithLifecycle()
    val historyItems by viewModel.historyItems.collectAsStateWithLifecycle()
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val engineState by viewModel.engineState.collectAsStateWithLifecycle()
    val searchQuery by viewModel.searchQuery.collectAsStateWithLifecycle()
    val historyFilter by viewModel.historyFilter.collectAsStateWithLifecycle()
    val formatPickerState by viewModel.formatPickerState.collectAsStateWithLifecycle()
    val isUpdatingEngine by viewModel.isUpdatingEngine.collectAsStateWithLifecycle()
    val tempCacheSizeBytes by viewModel.tempCacheSizeBytes.collectAsStateWithLifecycle()

    var selectedTab by rememberSaveable { mutableIntStateOf(0) }
    var showPasteDialog by remember { mutableStateOf(false) }

    // Graceful POST_NOTIFICATIONS runtime request on Android 13+
    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { /* User choice handled gracefully; foreground service runs either way */ }

    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    LaunchedEffect(selectedTab) {
        if (selectedTab == 1) {
            viewModel.refreshTempCacheSize()
        }
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val useNavigationRail = maxWidth >= 600.dp

        Scaffold(
            contentWindowInsets = WindowInsets.safeDrawing,
            containerColor = MaterialTheme.colorScheme.background,
            bottomBar = {
                if (!useNavigationRail) {
                    NavigationBar(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerLow
                    ) {
                        NavigationBarItem(
                            selected = selectedTab == 0,
                            onClick = { selectedTab = 0 },
                            icon = {
                                BadgedBox(
                                    badge = {
                                        if (activeJobs.isNotEmpty()) {
                                            Badge(
                                                containerColor = MaterialTheme.colorScheme.primary,
                                                contentColor = MaterialTheme.colorScheme.onPrimary
                                            ) {
                                                Text("${activeJobs.size}")
                                            }
                                        }
                                    }
                                ) {
                                    Icon(
                                        imageVector = if (selectedTab == 0) Icons.Rounded.Download else Icons.Outlined.Download,
                                        contentDescription = stringResource(R.string.tab_downloads)
                                    )
                                }
                            },
                            label = { Text(stringResource(R.string.tab_downloads)) },
                            colors = NavigationBarItemDefaults.colors(
                                selectedIconColor = MaterialTheme.colorScheme.primary,
                                selectedTextColor = MaterialTheme.colorScheme.primary,
                                indicatorColor = MaterialTheme.colorScheme.primaryContainer
                            ),
                            modifier = Modifier.testTag("nav_tab_downloads")
                        )
                        NavigationBarItem(
                            selected = selectedTab == 1,
                            onClick = { selectedTab = 1 },
                            icon = {
                                Icon(
                                    imageVector = if (selectedTab == 1) Icons.Rounded.Settings else Icons.Outlined.Settings,
                                    contentDescription = stringResource(R.string.tab_settings)
                                )
                            },
                            label = { Text(stringResource(R.string.tab_settings)) },
                            colors = NavigationBarItemDefaults.colors(
                                selectedIconColor = MaterialTheme.colorScheme.primary,
                                selectedTextColor = MaterialTheme.colorScheme.primary,
                                indicatorColor = MaterialTheme.colorScheme.primaryContainer
                            ),
                            modifier = Modifier.testTag("nav_tab_settings")
                        )
                    }
                }
            }
        ) { innerPadding ->
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
            ) {
                if (useNavigationRail) {
                    NavigationRail(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier.fillMaxHeight()
                    ) {
                        Spacer(Modifier.height(16.dp))
                        NavigationRailItem(
                            selected = selectedTab == 0,
                            onClick = { selectedTab = 0 },
                            icon = {
                                BadgedBox(
                                    badge = {
                                        if (activeJobs.isNotEmpty()) {
                                            Badge { Text("${activeJobs.size}") }
                                        }
                                    }
                                ) {
                                    Icon(
                                        imageVector = if (selectedTab == 0) Icons.Rounded.Download else Icons.Outlined.Download,
                                        contentDescription = stringResource(R.string.tab_downloads)
                                    )
                                }
                            },
                            label = { Text(stringResource(R.string.tab_downloads)) }
                        )
                        Spacer(Modifier.height(8.dp))
                        NavigationRailItem(
                            selected = selectedTab == 1,
                            onClick = { selectedTab = 1 },
                            icon = {
                                Icon(
                                    imageVector = if (selectedTab == 1) Icons.Rounded.Settings else Icons.Outlined.Settings,
                                    contentDescription = stringResource(R.string.tab_settings)
                                )
                            },
                            label = { Text(stringResource(R.string.tab_settings)) }
                        )
                    }
                }

                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight(),
                    contentAlignment = Alignment.TopCenter
                ) {
                    Crossfade(targetState = selectedTab, label = "main_tab_fade") { tab ->
                        when (tab) {
                            0 -> DownloadsScreen(
                                activeJobs = activeJobs,
                                historyItems = historyItems,
                                searchQuery = searchQuery,
                                historyFilter = historyFilter,
                                onSearchQueryChange = viewModel::setSearchQuery,
                                onHistoryFilterChange = viewModel::setHistoryFilter,
                                onPasteLinkClick = { showPasteDialog = true },
                                onPauseJob = viewModel::pauseJob,
                                onResumeJob = viewModel::resumeJob,
                                onCancelJob = viewModel::cancelJob,
                                onPauseAll = viewModel::pauseAll,
                                onResumeAll = viewModel::resumeAll,
                                onPlayItem = { openMediaExternally(context, it) },
                                onShareItem = { shareMediaExternally(context, it) },
                                onDeleteItem = { item ->
                                    viewModel.deleteHistoryItem(item) {
                                        Toast.makeText(
                                            context,
                                            R.string.toast_deleted_item,
                                            Toast.LENGTH_SHORT
                                        ).show()
                                    }
                                }
                            )

                            else -> SettingsScreen(
                                settings = settings,
                                engineState = engineState,
                                isUpdatingEngine = isUpdatingEngine,
                                tempCacheSizeBytes = tempCacheSizeBytes,
                                onCopyPackageName = { pkg ->
                                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                    cm.setPrimaryClip(ClipData.newPlainText("SnapFetch Package", pkg))
                                    Toast.makeText(
                                        context,
                                        R.string.toast_package_copied,
                                        Toast.LENGTH_SHORT
                                    ).show()
                                },
                                onUpdateYtDlp = {
                                    viewModel.updateYtDlp { result, msg ->
                                        val toastText = when (result) {
                                            EngineUpdateResult.UPDATED -> context.getString(R.string.toast_engine_updated) + " ($msg)"
                                            EngineUpdateResult.ALREADY_LATEST -> context.getString(R.string.toast_engine_already_latest)
                                            EngineUpdateResult.FAILED -> "Update failed: $msg"
                                        }
                                        Toast.makeText(context, toastText, Toast.LENGTH_LONG).show()
                                    }
                                },
                                onToggleAria2c = viewModel::setUseAria2c,
                                onSelectConcurrency = viewModel::setMaxConcurrency,
                                onClearCache = {
                                    viewModel.clearTempCache {
                                        Toast.makeText(
                                            context,
                                            R.string.toast_cache_cleared,
                                            Toast.LENGTH_SHORT
                                        ).show()
                                    }
                                }
                            )
                        }
                    }
                }
            }
        }
    }

    if (showPasteDialog) {
        PasteUrlDialog(
            onDismiss = { showPasteDialog = false },
            onFetch = { rawUrl ->
                val ok = viewModel.openFormatPickerForUrl(rawUrl)
                if (ok) {
                    showPasteDialog = false
                } else {
                    Toast.makeText(context, R.string.toast_invalid_url, Toast.LENGTH_SHORT).show()
                }
            }
        )
    }

    formatPickerState?.let { state ->
        FormatPickerBottomSheet(
            state = state,
            onDismiss = viewModel::dismissFormatPicker,
            onRetry = { retryUrl -> viewModel.openFormatPickerForUrl(retryUrl) },
            onDownloadClick = { metadata, format ->
                viewModel.enqueueDownload(metadata, format)
                Toast.makeText(
                    context,
                    R.string.toast_downloading_background,
                    Toast.LENGTH_SHORT
                ).show()
            }
        )
    }
}

@Composable
private fun PasteUrlDialog(
    onDismiss: () -> Unit,
    onFetch: (String) -> Unit
) {
    val context = LocalContext.current
    var text by remember { mutableStateOf("") }

    LaunchedEffect(Unit) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clipText = cm.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()
        val extracted = UrlExtractor.extractFirstUrl(clipText)
        if (extracted != null) {
            text = extracted
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(24.dp),
        title = { Text("Paste Video Link") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "Paste a YouTube or supported video URL to pick quality & download.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    placeholder = { Text("https://youtu.be/...") },
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp),
                    trailingIcon = {
                        IconButton(
                            onClick = {
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                val clip = cm.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
                                text = UrlExtractor.extractFirstUrl(clip) ?: clip.trim()
                            }
                        ) {
                            Icon(Icons.Rounded.ContentPaste, contentDescription = "Paste from clipboard")
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("paste_url_input")
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onFetch(text) },
                enabled = text.isNotBlank(),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.testTag("paste_url_fetch_button")
            ) {
                Text("Fetch Formats")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.action_cancel))
            }
        }
    )
}

private fun openMediaExternally(context: Context, item: HistoryItem) {
    val uri = Uri.parse(item.mediaStoreUri)
    val intent = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(uri, item.mimeType)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    runCatching {
        context.startActivity(Intent.createChooser(intent, item.title))
    }.onFailure {
        Toast.makeText(context, "No compatible player found", Toast.LENGTH_SHORT).show()
    }
}

private fun shareMediaExternally(context: Context, item: HistoryItem) {
    val uri = Uri.parse(item.mediaStoreUri)
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = item.mimeType
        putExtra(Intent.EXTRA_STREAM, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    runCatching {
        context.startActivity(Intent.createChooser(intent, item.title))
    }.onFailure {
        Toast.makeText(context, "Unable to share file", Toast.LENGTH_SHORT).show()
    }
}
