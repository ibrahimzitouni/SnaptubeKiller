package com.example.ui

import android.content.ClipboardManager
import android.content.Context
import android.text.format.DateUtils
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.CleaningServices
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.FilterList
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Slideshow
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.example.R
import com.example.data.DownloadJob
import com.example.data.DownloadStatus
import com.example.data.FormatUtils
import com.example.data.HistoryItem
import com.example.data.MediaType
import com.example.data.UrlExtractor
import com.example.ui.theme.MonoDataStyle
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DownloadsScreen(
    activeJobs: List<DownloadJob>,
    historyItems: List<HistoryItem>,
    searchQuery: String,
    historyFilter: HistoryFilter,
    onSearchQueryChange: (String) -> Unit,
    onHistoryFilterChange: (HistoryFilter) -> Unit,
    onSubmitUrl: (String) -> Unit,
    onRefreshClick: () -> Unit,
    onClearCacheClick: () -> Unit,
    onPauseJob: (String) -> Unit,
    onResumeJob: (String) -> Unit,
    onCancelJob: (String) -> Unit,
    onPauseAll: () -> Unit,
    onResumeAll: () -> Unit,
    onPlayItem: (HistoryItem) -> Unit,
    onShareItem: (HistoryItem) -> Unit,
    onDeleteItem: (HistoryItem) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var urlInput by remember { mutableStateOf("") }
    var searchExpanded by remember { mutableStateOf(false) }
    var topMenuExpanded by remember { mutableStateOf(false) }
    var showActiveQueueSheet by remember { mutableStateOf(false) }

    val filteredHistory = remember(historyItems, searchQuery, historyFilter) {
        val q = searchQuery.trim().lowercase()
        historyItems.filter { item ->
            val matchesType = when (historyFilter) {
                HistoryFilter.ALL -> true
                HistoryFilter.VIDEO -> item.mediaType == MediaType.VIDEO
                HistoryFilter.AUDIO -> item.mediaType == MediaType.AUDIO
            }
            val matchesQuery = q.isEmpty() ||
                item.title.lowercase().contains(q) ||
                item.channel.lowercase().contains(q) ||
                item.formatLabel.lowercase().contains(q)
            matchesType && matchesQuery
        }
    }

    fun triggerPasteOrFetch() {
        val typed = urlInput.trim()
        if (typed.isNotEmpty()) {
            onSubmitUrl(typed)
            urlInput = ""
            return
        }
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = cm.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
        val extracted = UrlExtractor.extractFirstUrl(clip)
        if (extracted != null) {
            onSubmitUrl(extracted)
            urlInput = ""
        } else {
            onSubmitUrl(clip)
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .widthIn(max = 720.dp)
    ) {
        // Top App Bar: SnapFetch emblem + title on left, Refresh + Overflow on right
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 18.dp, end = 6.dp, top = 8.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = Icons.Rounded.Bolt,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onBackground,
                modifier = Modifier.size(22.dp)
            )
            Spacer(Modifier.width(6.dp))
            Text(
                text = stringResource(R.string.app_name),
                style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold),
                color = MaterialTheme.colorScheme.onBackground,
                modifier = Modifier.weight(1f)
            )

            IconButton(
                onClick = onRefreshClick,
                modifier = Modifier.testTag("refresh_downloads_button")
            ) {
                Icon(
                    imageVector = Icons.Rounded.Refresh,
                    contentDescription = "Refresh",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Box {
                IconButton(
                    onClick = { topMenuExpanded = true },
                    modifier = Modifier.testTag("top_overflow_button")
                ) {
                    Icon(
                        imageVector = Icons.Rounded.MoreVert,
                        contentDescription = "More options",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                DropdownMenu(
                    expanded = topMenuExpanded,
                    onDismissRequest = { topMenuExpanded = false }
                ) {
                    DropdownMenuItem(
                        text = { Text(if (searchExpanded) "Hide Search" else "Search Downloads") },
                        leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                        onClick = {
                            topMenuExpanded = false
                            searchExpanded = !searchExpanded
                            if (!searchExpanded) onSearchQueryChange("")
                        }
                    )
                    if (activeJobs.isNotEmpty()) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.action_pause_all)) },
                            leadingIcon = { Icon(Icons.Rounded.Pause, contentDescription = null) },
                            onClick = {
                                topMenuExpanded = false
                                onPauseAll()
                            }
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.action_resume_all)) },
                            leadingIcon = { Icon(Icons.Rounded.PlayArrow, contentDescription = null) },
                            onClick = {
                                topMenuExpanded = false
                                onResumeAll()
                            }
                        )
                    }
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.action_clear_cache)) },
                        leadingIcon = { Icon(Icons.Rounded.CleaningServices, contentDescription = null) },
                        onClick = {
                            topMenuExpanded = false
                            onClearCacheClick()
                        }
                    )
                }
            }
        }

        // Inline "Paste YouTube URL..." bar with pill "Paste" button
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 6.dp)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 54.dp)
                    .padding(start = 16.dp, end = 8.dp, top = 4.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(modifier = Modifier.weight(1f)) {
                    if (urlInput.isEmpty()) {
                        Text(
                            text = "Paste YouTube URL…",
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    BasicTextField(
                        value = urlInput,
                        onValueChange = { urlInput = it },
                        singleLine = true,
                        textStyle = MaterialTheme.typography.bodyLarge.copy(
                            color = MaterialTheme.colorScheme.onSurface
                        ),
                        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Uri,
                            imeAction = ImeAction.Go
                        ),
                        keyboardActions = KeyboardActions(onGo = { triggerPasteOrFetch() }),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("inline_url_input")
                    )
                }

                Spacer(Modifier.width(8.dp))

                Surface(
                    onClick = { triggerPasteOrFetch() },
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.primaryContainer,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("paste_link_button")
                ) {
                    Text(
                        text = if (urlInput.isBlank()) "Paste" else "Fetch",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 10.dp)
                    )
                }
            }
        }

        // Optional expandable search field
        AnimatedVisibility(
            visible = searchExpanded,
            enter = expandVertically() + fadeIn(),
            exit = shrinkVertically() + fadeOut()
        ) {
            OutlinedTextField(
                value = searchQuery,
                onValueChange = onSearchQueryChange,
                placeholder = { Text("Filter saved downloads…") },
                singleLine = true,
                leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null, modifier = Modifier.size(18.dp)) },
                trailingIcon = {
                    if (searchQuery.isNotEmpty()) {
                        IconButton(onClick = { onSearchQueryChange("") }) {
                            Icon(Icons.Rounded.Close, contentDescription = stringResource(R.string.action_close), modifier = Modifier.size(18.dp))
                        }
                    }
                },
                shape = RoundedCornerShape(14.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                    unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                    focusedBorderColor = MaterialTheme.colorScheme.primary,
                    unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp)
                    .testTag("search_downloads_input")
            )
        }

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            // Downloading (N) active section
            if (activeJobs.isNotEmpty()) {
                item(key = "active_header") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .clickable { showActiveQueueSheet = true }
                            .padding(horizontal = 2.dp, vertical = 6.dp)
                            .testTag("active_queue_header"),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "${stringResource(R.string.downloads_section_active)} (${activeJobs.size})",
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                            color = MaterialTheme.colorScheme.secondary,
                            modifier = Modifier.weight(1f)
                        )
                        if (activeJobs.size > 1) {
                            Text(
                                text = "Manage",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                }

                items(activeJobs, key = { "active_${it.id}" }) { job ->
                    ActiveDownloadCard(
                        job = job,
                        onPause = { onPauseJob(job.id) },
                        onResume = { onResumeJob(job.id) },
                        onCancel = { onCancelJob(job.id) }
                    )
                }

                item(key = "active_spacer") {
                    Spacer(Modifier.height(4.dp))
                }
            }

            // Downloaded (N) header with compact inline filter buttons
            if (historyItems.isNotEmpty()) {
                item(key = "completed_header") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 2.dp, top = 2.dp, bottom = 2.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "${stringResource(R.string.downloads_section_completed)} (${filteredHistory.size})",
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                            color = MaterialTheme.colorScheme.secondary,
                            modifier = Modifier.weight(1f)
                        )

                        InlineFilterTab(
                            icon = Icons.Rounded.FilterList,
                            label = "All",
                            selected = historyFilter == HistoryFilter.ALL,
                            onClick = { onHistoryFilterChange(HistoryFilter.ALL) },
                            testTag = "filter_all"
                        )
                        InlineFilterTab(
                            icon = Icons.Rounded.Slideshow,
                            label = "Video",
                            selected = historyFilter == HistoryFilter.VIDEO,
                            onClick = { onHistoryFilterChange(HistoryFilter.VIDEO) },
                            testTag = "filter_video"
                        )
                        InlineFilterTab(
                            icon = Icons.Rounded.MusicNote,
                            label = "Music",
                            selected = historyFilter == HistoryFilter.AUDIO,
                            onClick = { onHistoryFilterChange(HistoryFilter.AUDIO) },
                            testTag = "filter_audio"
                        )
                    }
                }

                if (filteredHistory.isEmpty()) {
                    item(key = "no_matches") {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 42.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = "No downloads match this filter.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                } else {
                    items(filteredHistory, key = { "history_${it.id}" }) { item ->
                        CompletedDownloadCard(
                            item = item,
                            onPlay = { onPlayItem(item) },
                            onShare = { onShareItem(item) },
                            onDelete = { onDeleteItem(item) }
                        )
                    }
                }
            } else if (activeJobs.isEmpty()) {
                item(key = "empty_state") {
                    EmptyDownloadsState(onPasteClick = { triggerPasteOrFetch() })
                }
            }
        }
    }

    // Active Queue Bottom Sheet
    if (showActiveQueueSheet && activeJobs.isNotEmpty()) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        val hasRunning = activeJobs.any {
            it.status == DownloadStatus.QUEUED ||
                it.status == DownloadStatus.FETCHING ||
                it.status == DownloadStatus.DOWNLOADING ||
                it.status == DownloadStatus.PROCESSING
        }

        ModalBottomSheet(
            onDismissRequest = { showActiveQueueSheet = false },
            sheetState = sheetState,
            containerColor = MaterialTheme.colorScheme.background,
            shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 18.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Active Queue (${activeJobs.size})",
                        style = MaterialTheme.typography.titleLarge,
                        modifier = Modifier.weight(1f)
                    )
                    if (hasRunning) {
                        OutlinedButton(
                            onClick = onPauseAll,
                            shape = CircleShape,
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("pause_all_button")
                        ) {
                            Icon(Icons.Rounded.Pause, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(stringResource(R.string.action_pause_all))
                        }
                    } else {
                        Button(
                            onClick = onResumeAll,
                            shape = CircleShape,
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("resume_all_button")
                        ) {
                            Icon(Icons.Rounded.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(stringResource(R.string.action_resume_all))
                        }
                    }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                activeJobs.forEach { job ->
                    ActiveDownloadCard(
                        job = job,
                        onPause = { onPauseJob(job.id) },
                        onResume = { onResumeJob(job.id) },
                        onCancel = { onCancelJob(job.id) }
                    )
                }
            }
        }
    }
}

@Composable
private fun InlineFilterTab(
    icon: ImageVector,
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    testTag: String
) {
    val contentColor = if (selected) {
        MaterialTheme.colorScheme.primary
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }

    Row(
        modifier = Modifier
            .minimumInteractiveComponentSize()
            .clip(RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 6.dp, vertical = 6.dp)
            .testTag(testTag),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(3.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = contentColor,
            modifier = Modifier.size(15.dp)
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium.copy(
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium
            ),
            color = contentColor
        )
    }
}

@Composable
private fun ActiveDownloadCard(
    job: DownloadJob,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onCancel: () -> Unit
) {
    val isPausedOrFailed = job.status == DownloadStatus.PAUSED || job.status == DownloadStatus.FAILED
    val barColor = if (job.status == DownloadStatus.FAILED) {
        MaterialTheme.colorScheme.error
    } else {
        MaterialTheme.colorScheme.primary
    }

    val animatedProgress by animateFloatAsState(
        targetValue = (job.progressPercent / 100f).coerceIn(0f, 1f),
        animationSpec = spring(),
        label = "active_download_progress"
    )

    val telemetryLine = remember(job) {
        buildList {
            if (job.status == DownloadStatus.PAUSED) {
                add("Paused")
                add("${job.progressPercent.toInt().coerceIn(0, 100)}%")
            } else if (job.status == DownloadStatus.FAILED) {
                add("Failed")
                job.errorMessage?.takeIf { it.isNotBlank() }?.let { add(it) }
            } else if (job.status == DownloadStatus.PROCESSING || job.status == DownloadStatus.FETCHING) {
                add(job.stageText)
            } else {
                add("${job.progressPercent.toInt().coerceIn(0, 100)}%")
                if (job.stageText.isNotBlank()) add(job.stageText)
                if (job.speedText.isNotBlank()) add(job.speedText)
                val eta = FormatUtils.formatEta(job.etaSeconds)
                if (eta.isNotBlank()) add("ETA $eta")
            }
            val total = FormatUtils.formatBytes(job.totalBytes, job.format.isEstimatedSize && job.downloadedBytes == 0L)
            val dl = FormatUtils.formatBytes(job.downloadedBytes)
            if (job.downloadedBytes > 0L && total != "—") {
                add("$dl / $total")
            } else if (total != "—") {
                add(total)
            }
        }.joinToString(" • ")
    }

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("active_job_card_${job.id}")
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                AsyncImage(
                    model = job.thumbnailUrl,
                    contentDescription = job.title,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .width(74.dp)
                        .height(62.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                )

                Spacer(Modifier.width(12.dp))

                Text(
                    text = job.title,
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )

                val isProcessing = job.status == DownloadStatus.PROCESSING
                IconButton(
                    onClick = if (isPausedOrFailed) onResume else onPause,
                    enabled = !isProcessing,
                    modifier = Modifier.testTag("toggle_job_${job.id}")
                ) {
                    Icon(
                        imageVector = when (job.status) {
                            DownloadStatus.FAILED -> Icons.Rounded.Refresh
                            DownloadStatus.PAUSED -> Icons.Rounded.PlayArrow
                            else -> Icons.Rounded.Pause
                        },
                        contentDescription = when (job.status) {
                            DownloadStatus.FAILED -> stringResource(R.string.action_retry)
                            DownloadStatus.PAUSED -> stringResource(R.string.action_resume)
                            else -> stringResource(R.string.action_pause)
                        },
                        tint = when {
                            isProcessing -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f)
                            job.status == DownloadStatus.FAILED -> MaterialTheme.colorScheme.error
                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                        }
                    )
                }

                IconButton(
                    onClick = onCancel,
                    modifier = Modifier.testTag("cancel_job_${job.id}")
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = stringResource(R.string.action_cancel),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            if (job.status == DownloadStatus.FETCHING || (job.status == DownloadStatus.DOWNLOADING && job.progressPercent <= 0f)) {
                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(6.dp)
                        .clip(RoundedCornerShape(3.dp)),
                    color = barColor,
                    trackColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                    strokeCap = StrokeCap.Round
                )
            } else {
                LinearProgressIndicator(
                    progress = { animatedProgress },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(6.dp)
                        .clip(RoundedCornerShape(3.dp)),
                    color = barColor,
                    trackColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                    strokeCap = StrokeCap.Round
                )
            }

            Text(
                text = telemetryLine,
                style = MonoDataStyle.copy(fontSize = MaterialTheme.typography.bodySmall.fontSize),
                color = if (job.status == DownloadStatus.FAILED) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun CompletedDownloadCard(
    item: HistoryItem,
    onPlay: () -> Unit,
    onShare: () -> Unit,
    onDelete: () -> Unit
) {
    var menuExpanded by remember { mutableStateOf(false) }

    val badgeText = buildString {
        append(item.formatLabel)
        val sizeStr = FormatUtils.formatBytes(item.fileSizeBytes)
        if (sizeStr != "—") append(" • $sizeStr")
    }

    val metaLine = remember(item.completedAtMillis, item.durationSeconds) {
        val dateLabel = formatRelativeDate(item.completedAtMillis)
        if (item.durationSeconds > 0L) "$dateLabel • ${FormatUtils.formatDuration(item.durationSeconds)}" else dateLabel
    }

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .clickable(onClick = onPlay)
            .testTag("history_item_${item.id}")
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 10.dp, end = 2.dp, top = 10.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .width(78.dp)
                    .height(62.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            ) {
                AsyncImage(
                    model = item.thumbnailUrl,
                    contentDescription = item.title,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.matchParentSize()
                )
                if (item.durationSeconds > 0L) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(4.dp)
                            .clip(RoundedCornerShape(5.dp))
                            .background(Color.Black.copy(alpha = 0.78f))
                            .padding(horizontal = 4.dp, vertical = 1.dp)
                    ) {
                        Text(
                            text = FormatUtils.formatDuration(item.durationSeconds),
                            style = MaterialTheme.typography.labelSmall,
                            color = Color.White
                        )
                    }
                }
            }

            Spacer(Modifier.width(12.dp))

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                Text(
                    text = item.title,
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )

                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = MaterialTheme.colorScheme.surfaceContainer
                ) {
                    Text(
                        text = badgeText,
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontSize = MaterialTheme.typography.bodySmall.fontSize
                        ),
                        color = MaterialTheme.colorScheme.secondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp)
                    )
                }

                Text(
                    text = metaLine,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(
                    onClick = onPlay,
                    modifier = Modifier.testTag("play_item_${item.id}")
                ) {
                    Icon(
                        imageVector = Icons.Rounded.PlayArrow,
                        contentDescription = stringResource(R.string.action_play),
                        tint = MaterialTheme.colorScheme.secondary
                    )
                }

                Box {
                    IconButton(
                        onClick = onShare,
                        modifier = Modifier.testTag("share_item_${item.id}")
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Share,
                            contentDescription = stringResource(R.string.action_share),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }

                Box {
                    IconButton(
                        onClick = { menuExpanded = true },
                        modifier = Modifier.testTag("history_menu_${item.id}")
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.MoreVert,
                            contentDescription = "More options",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(19.dp)
                        )
                    }
                    DropdownMenu(
                        expanded = menuExpanded,
                        onDismissRequest = { menuExpanded = false }
                    ) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.action_play)) },
                            leadingIcon = { Icon(Icons.Rounded.PlayArrow, contentDescription = null) },
                            onClick = {
                                menuExpanded = false
                                onPlay()
                            }
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.action_share)) },
                            leadingIcon = { Icon(Icons.Rounded.Share, contentDescription = null) },
                            onClick = {
                                menuExpanded = false
                                onShare()
                            }
                        )
                        DropdownMenuItem(
                            text = {
                                Text(
                                    text = stringResource(R.string.action_delete),
                                    color = MaterialTheme.colorScheme.error
                                )
                            },
                            leadingIcon = {
                                Icon(
                                    Icons.Rounded.DeleteOutline,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.error
                                )
                            },
                            onClick = {
                                menuExpanded = false
                                onDelete()
                            }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun EmptyDownloadsState(onPasteClick: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp, vertical = 68.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Box(
            modifier = Modifier
                .size(72.dp)
                .clip(RoundedCornerShape(20.dp))
                .background(MaterialTheme.colorScheme.primaryContainer),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Rounded.Download,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(34.dp)
            )
        }

        Text(
            text = stringResource(R.string.downloads_empty_title),
            style = MaterialTheme.typography.titleLarge,
            color = MaterialTheme.colorScheme.onBackground,
            textAlign = TextAlign.Center
        )

        Text(
            text = stringResource(R.string.downloads_empty_body),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center
        )

        Spacer(Modifier.height(4.dp))

        Button(
            onClick = onPasteClick,
            shape = CircleShape,
            modifier = Modifier
                .heightIn(min = 48.dp)
                .testTag("empty_paste_link_button")
        ) {
            Text("Paste from clipboard")
        }
    }
}

private fun formatRelativeDate(timeMillis: Long): String {
    return when {
        DateUtils.isToday(timeMillis) -> "Today"
        DateUtils.isToday(timeMillis + DateUtils.DAY_IN_MILLIS) -> "Yesterday"
        else -> SimpleDateFormat("MMM d", Locale.getDefault()).format(Date(timeMillis))
    }
}
