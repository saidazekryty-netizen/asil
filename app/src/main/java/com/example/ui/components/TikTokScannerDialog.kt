package com.example.ui.components

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.net.Uri
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ManageSearch
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.PersonSearch
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.TravelExplore
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.R
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.ui.theme.TrendAmber
import com.example.ui.theme.TrendEmerald
import com.example.ui.viewmodel.BreakoutAlarmEntry
import kotlinx.coroutines.delay
import org.json.JSONArray

private enum class ScannerSourceTab {
    TIKTOK_SEARCH,
    CREATOR_PROFILE,
    GOOGLE_SITE_SEARCH
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun TikTokScannerDialog(
    entry: BreakoutAlarmEntry,
    searchQuery: String,
    onQuickRecheck: () -> Unit,
    onDiscoveredUrls: (List<String>, Int) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val linkedHandle = remember(entry.tiktokMatchUrl) {
        val url = entry.tiktokMatchUrl.orEmpty()
        Regex("""tiktok\.com/@([A-Za-z0-9_.]+)""", RegexOption.IGNORE_CASE)
            .find(url)
            ?.groupValues
            ?.getOrNull(1)
    }

    var activeTab by remember { mutableStateOf(ScannerSourceTab.TIKTOK_SEARCH) }
    var webProgress by remember { mutableIntStateOf(0) }
    var scannedUrlsCount by remember { mutableIntStateOf(0) }
    val discoveredSet = remember(entry.video.videoId) { LinkedHashSet<String>() }
    val currentOnDiscovered by rememberUpdatedState(onDiscoveredUrls)

    val targetUrl = remember(activeTab, searchQuery, linkedHandle) {
        val encodedQuery = Uri.encode(searchQuery)
        when (activeTab) {
            ScannerSourceTab.TIKTOK_SEARCH ->
                "https://www.tiktok.com/search/video?q=$encodedQuery"
            ScannerSourceTab.CREATOR_PROFILE ->
                if (!linkedHandle.isNullOrBlank()) {
                    "https://www.tiktok.com/@$linkedHandle"
                } else {
                    "https://www.tiktok.com/search/user?q=${Uri.encode(entry.video.channelName)}"
                }
            ScannerSourceTab.GOOGLE_SITE_SEARCH ->
                "https://www.google.com/search?q=${Uri.encode("site:tiktok.com $searchQuery")}"
        }
    }

    val webView = remember {
        WebView(context).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            CookieManager.getInstance().setAcceptCookie(true)
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.loadsImagesAutomatically = true
            settings.useWideViewPort = true
            settings.loadWithOverviewMode = true
            settings.mediaPlaybackRequiresUserGesture = true
            // Strip "; wv" so search engines & TikTok treat this as a standard mobile browser
            settings.userAgentString = WebSettings.getDefaultUserAgent(context)
                .replace("; wv", "")
                .replace("Version/4.0 ", "")
        }
    }

    fun triggerJsDomScan() {
        webView.evaluateJavascript(JS_EXTRACT_TIKTOK_URLS) { raw ->
            if (raw.isNullOrBlank() || raw == "null") return@evaluateJavascript
            val parsed = parseJsUrlArray(raw)
            if (parsed.isEmpty()) return@evaluateJavascript
            val newlyFound = parsed.filter { it !in discoveredSet }
            if (newlyFound.isNotEmpty()) {
                discoveredSet.addAll(newlyFound)
                scannedUrlsCount = discoveredSet.size
                currentOnDiscovered(newlyFound, discoveredSet.size)
            }
        }
    }

    DisposableEffect(webView) {
        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                webProgress = newProgress
            }
        }
        webView.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                webProgress = 10
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                webProgress = 100
                triggerJsDomScan()
            }
        }
        onDispose {
            webView.stopLoading()
            webView.destroy()
        }
    }

    LaunchedEffect(targetUrl) {
        webView.loadUrl(targetUrl)
    }

    // Periodically scan TikTok's async-hydrated DOM while user views/scrolls the results
    LaunchedEffect(entry.video.videoId, activeTab) {
        while (true) {
            delay(1_800L)
            triggerJsDomScan()
        }
    }

    val prob = entry.tiktokProbability
    val accentColor = when {
        prob != null && prob >= 70 -> TrendEmerald
        prob != null && prob >= 35 -> TrendAmber
        else -> MaterialTheme.colorScheme.primary
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            shape = MaterialTheme.shapes.extraLarge,
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 6.dp,
            modifier = Modifier
                .fillMaxWidth(0.95f)
                .fillMaxHeight(0.92f)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                // Header
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.MusicNote,
                        contentDescription = null,
                        tint = accentColor
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.tiktok_dialog_title),
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = entry.video.title,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier.testTag("tiktok_scanner_close_button")
                    ) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = stringResource(R.string.tiktok_dialog_close)
                        )
                    }
                }

                // Live forensic result panel
                Surface(
                    color = accentColor.copy(alpha = 0.11f),
                    shape = MaterialTheme.shapes.medium,
                    border = BorderStroke(1.dp, accentColor.copy(alpha = 0.35f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = stringResource(R.string.tiktok_dialog_prob_label),
                                style = MaterialTheme.typography.labelLarge
                            )
                            Text(
                                text = prob?.let { "$it%" } ?: "—",
                                style = MaterialTheme.typography.titleLarge.copy(
                                    fontFamily = JetBrainsMonoFontFamily,
                                    fontWeight = FontWeight.ExtraBold
                                ),
                                color = accentColor
                            )
                        }

                        if (entry.isCheckingTikTok) {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        } else if (prob != null) {
                            LinearProgressIndicator(
                                progress = { (prob / 100f).coerceIn(0f, 1f) },
                                color = accentColor,
                                trackColor = accentColor.copy(alpha = 0.18f),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(5.dp)
                                    .clip(RoundedCornerShape(4.dp))
                            )
                        }

                        Text(
                            text = entry.tiktokReason?.takeIf { it.isNotBlank() }
                                ?: stringResource(R.string.tiktok_dialog_unchecked),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 4,
                            overflow = TextOverflow.Ellipsis
                        )

                        if (scannedUrlsCount > 0) {
                            Text(
                                text = stringResource(R.string.tiktok_scanner_found_links, scannedUrlsCount),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }

                        if (!entry.tiktokMatchTitle.isNullOrBlank()) {
                            Text(
                                text = "${stringResource(R.string.tiktok_dialog_match_title)} ${entry.tiktokMatchTitle}",
                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            if (!entry.tiktokMatchUrl.isNullOrBlank()) {
                                Button(
                                    onClick = { onOpenExternalUrl(entry.tiktokMatchUrl) },
                                    colors = ButtonDefaults.buttonColors(containerColor = TrendEmerald),
                                    modifier = Modifier
                                        .weight(1f)
                                        .heightIn(min = 48.dp)
                                        .testTag("tiktok_open_match_button")
                                ) {
                                    Icon(
                                        imageVector = Icons.AutoMirrored.Filled.OpenInNew,
                                        contentDescription = null,
                                        tint = Color.White,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text(
                                        text = stringResource(R.string.tiktok_dialog_open_match),
                                        color = Color.White,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                            OutlinedButton(
                                onClick = {
                                    triggerJsDomScan()
                                    onQuickRecheck()
                                },
                                enabled = !entry.isCheckingTikTok,
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 48.dp)
                                    .testTag("tiktok_recheck_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Refresh,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = stringResource(R.string.tiktok_scanner_scan_now),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }

                // Live browser source tabs
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    FilterChip(
                        selected = activeTab == ScannerSourceTab.TIKTOK_SEARCH,
                        onClick = { activeTab = ScannerSourceTab.TIKTOK_SEARCH },
                        leadingIcon = {
                            Icon(Icons.Default.ManageSearch, contentDescription = null, modifier = Modifier.size(16.dp))
                        },
                        label = { Text(stringResource(R.string.tiktok_tab_search), maxLines = 1) },
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .testTag("tiktok_tab_search")
                    )
                    FilterChip(
                        selected = activeTab == ScannerSourceTab.CREATOR_PROFILE,
                        onClick = { activeTab = ScannerSourceTab.CREATOR_PROFILE },
                        leadingIcon = {
                            Icon(Icons.Default.PersonSearch, contentDescription = null, modifier = Modifier.size(16.dp))
                        },
                        label = { Text(stringResource(R.string.tiktok_tab_profile), maxLines = 1) },
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .testTag("tiktok_tab_profile")
                    )
                    FilterChip(
                        selected = activeTab == ScannerSourceTab.GOOGLE_SITE_SEARCH,
                        onClick = { activeTab = ScannerSourceTab.GOOGLE_SITE_SEARCH },
                        leadingIcon = {
                            Icon(Icons.Default.TravelExplore, contentDescription = null, modifier = Modifier.size(16.dp))
                        },
                        label = { Text(stringResource(R.string.tiktok_tab_google), maxLines = 1) },
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .testTag("tiktok_tab_google")
                    )
                }

                // Live WebView container
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                ) {
                    Box(modifier = Modifier.fillMaxSize()) {
                        AndroidView(
                            factory = { webView },
                            modifier = Modifier.fillMaxSize()
                        )
                        if (webProgress in 1..99) {
                            LinearProgressIndicator(
                                progress = { webProgress / 100f },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .align(Alignment.TopCenter)
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun parseJsUrlArray(rawJsonString: String): List<String> {
    return try {
        // WebView evaluateJavascript wraps returned strings in quotes or returns JSON directly
        val cleaned = if (rawJsonString.startsWith("\"") && rawJsonString.endsWith("\"")) {
            org.json.JSONTokener(rawJsonString).nextValue() as? String ?: return emptyList()
        } else {
            rawJsonString
        }
        val arr = JSONArray(cleaned)
        val out = ArrayList<String>(arr.length())
        for (i in 0 until arr.length()) {
            val u = arr.optString(i, "").trim()
            if (u.isNotBlank()) out.add(u)
        }
        out
    } catch (_: Exception) {
        emptyList()
    }
}

private const val JS_EXTRACT_TIKTOK_URLS = """
(function() {
  try {
    var urls = [];
    var seen = {};
    function add(u) {
      if (!u) return;
      if (u.indexOf('/url?q=') !== -1) {
        try {
          var m = u.match(/[?&]q=([^&]+)/);
          if (m && m[1]) u = decodeURIComponent(m[1]);
        } catch(e) {}
      }
      var match = u.match(/https?:\/\/(?:www\.|m\.)?tiktok\.com\/@([A-Za-z0-9_.]+)\/video\/(\d+)/i);
      if (match) {
        var clean = 'https://www.tiktok.com/@' + match[1] + '/video/' + match[2];
        if (!seen[clean]) {
          seen[clean] = true;
          urls.push(clean);
        }
      }
    }
    var links = document.querySelectorAll('a[href]');
    for (var i = 0; i < links.length; i++) {
      add(links[i].href || links[i].getAttribute('href'));
    }
    var scripts = document.querySelectorAll('script#__UNIVERSAL_DATA_FOR_REHYDRATION__');
    for (var j = 0; j < scripts.length; j++) {
      var txt = (scripts[j].textContent || '').replace(/\\\//g, '/');
      var re = /https?:\/\/(?:www\.|m\.)?tiktok\.com\/@[A-Za-z0-9_.]+\/video\/\d+/ig;
      var m2;
      while ((m2 = re.exec(txt)) !== null) {
        add(m2[0]);
      }
    }
    return JSON.stringify(urls.slice(0, 12));
  } catch (e) {
    return '[]';
  }
})();
"""
