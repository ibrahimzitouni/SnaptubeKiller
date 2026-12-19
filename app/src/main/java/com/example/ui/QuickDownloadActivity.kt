package com.example.ui

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.example.R
import com.example.data.UrlExtractor
import com.example.engine.DownloadQueueManager
import com.example.engine.FormatExtractor
import com.example.ui.theme.SnapFetchTheme
import kotlinx.coroutines.launch

class QuickDownloadActivity : ComponentActivity() {

    private val incomingUrlState = mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        val extracted = extractUrlFromIntent(intent)
        if (extracted == null) {
            Toast.makeText(this, R.string.toast_invalid_url, Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        incomingUrlState.value = extracted

        setContent {
            SnapFetchTheme {
                val context = LocalContext.current
                val scope = rememberCoroutineScope()
                val url = incomingUrlState.value

                var fetchState by remember(url) {
                    mutableStateOf<FormatFetchState?>(
                        url?.let {
                            FormatFetchState.Loading(
                                url = it,
                                fallbackThumbnail = UrlExtractor.fallbackThumbnail(it)
                            )
                        }
                    )
                }

                fun loadFormats(targetUrl: String) {
                    fetchState = FormatFetchState.Loading(
                        url = targetUrl,
                        fallbackThumbnail = UrlExtractor.fallbackThumbnail(targetUrl)
                    )
                    scope.launch {
                        val result = FormatExtractor.fetchMetadata(context, targetUrl)
                        fetchState = result.fold(
                            onSuccess = { FormatFetchState.Loaded(it) },
                            onFailure = {
                                FormatFetchState.Error(
                                    url = targetUrl,
                                    message = it.localizedMessage ?: "Failed to load formats"
                                )
                            }
                        )
                    }
                }

                LaunchedEffect(url) {
                    if (url != null) {
                        loadFormats(url)
                    }
                }

                fetchState?.let { currentState ->
                    FormatPickerBottomSheet(
                        state = currentState,
                        onDismiss = { finish() },
                        onRetry = { loadFormats(it) },
                        onDownloadClick = { metadata, format ->
                            DownloadQueueManager.enqueue(context, metadata, format)
                            Toast.makeText(
                                context,
                                R.string.toast_downloading_background,
                                Toast.LENGTH_SHORT
                            ).show()
                            finish()
                        }
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val extracted = extractUrlFromIntent(intent)
        if (extracted != null) {
            incomingUrlState.value = extracted
        }
    }

    private fun extractUrlFromIntent(intent: Intent?): String? {
        if (intent == null) return null
        val extraText = intent.getStringExtra(Intent.EXTRA_TEXT)
        val fromExtra = UrlExtractor.extractFirstUrl(extraText)
        if (fromExtra != null) return fromExtra
        return UrlExtractor.extractFirstUrl(intent.dataString)
    }
}
