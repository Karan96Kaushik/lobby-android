package com.bayonetbarontech.lobby.ui

import android.Manifest
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Build
import android.webkit.WebView
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.SettingsRemote
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.WifiOff
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.PlayerView
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import com.bayonetbarontech.lobby.BrowserController
import com.bayonetbarontech.lobby.LobbyApp
import com.bayonetbarontech.lobby.legal.LegalKind
import com.bayonetbarontech.lobby.download.HlsDownloadManager
import com.bayonetbarontech.lobby.model.MediaSource
import com.bayonetbarontech.lobby.remote.RemoteHub
import com.bayonetbarontech.lobby.remote.RemoteLink
import com.bayonetbarontech.lobby.device.isFireTv
import com.bayonetbarontech.lobby.web.applyBrowserCommand
import com.bayonetbarontech.lobby.remote.RemoteCommand
import com.bayonetbarontech.lobby.web.applyRemoteCommand
import com.bayonetbarontech.lobby.web.createLobbyWebView
import com.bayonetbarontech.lobby.web.lobbyWebView

private enum class LobbySheet { SOURCES, PROTECTION, DOWNLOADS }

@OptIn(ExperimentalMaterial3Api::class, UnstableApi::class)
@Composable
fun BrowserScreen(controller: BrowserController, downloads: HlsDownloadManager, remote: RemoteHub) {
    val context = LocalContext.current
    var chromeVisible by remember { mutableStateOf(true) }
    var showRemote by remember { mutableStateOf(false) }
    var sheet by remember { mutableStateOf<LobbySheet?>(null) }
    var legal by remember { mutableStateOf<LegalKind?>(null) }
    val fireTv = remember(context) { context.isFireTv() }
    var browsing by remember { mutableStateOf(!fireTv) }
    var playingId by remember { mutableStateOf<String?>(null) }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val notificationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    val webHost = remember { mutableStateOf<SwipeRefreshLayout?>(null) }

    LaunchedEffect(downloads) {
        downloads.banners.collect { controller.showNotice(it) }
    }
    val nowPlaying = remember { LobbyApp.instance.nowPlaying }
    DisposableEffect(nowPlaying, controller) {
        // The media session's play/pause/seek reach the page through the main frame.
        nowPlaying.webPlayer.commandSink = { script -> webHost.value?.lobbyWebView()?.evaluateJavascript(script, null) }
        nowPlaying.webPlayer.fallbackMetadata = { controller.pageTitle to controller.selectedSource.name }
        onDispose {
            nowPlaying.webPlayer.commandSink = null
            nowPlaying.webPlayer.reset()
        }
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                // Before the window is hidden, so the page never sees itself go hidden mid-playback.
                Lifecycle.Event.ON_PAUSE -> nowPlaying.onAppBackground(true)
                Lifecycle.Event.ON_RESUME -> nowPlaying.onAppBackground(false)
                Lifecycle.Event.ON_STOP -> controller.persistSession()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(controller) {
        controller.commands.collect { command ->
            val host = webHost.value ?: return@collect
            applyBrowserCommand(host, command, controller)
        }
    }
    LaunchedEffect(remote) {
        remote.incoming.collect { command ->
            if (command is RemoteCommand.Key && (command.name == "hidebar" || command.name == "showbar")) {
                chromeVisible = command.name == "showbar"
                return@collect
            }
            val host = webHost.value ?: return@collect
            applyRemoteCommand(host, command, controller)
        }
    }
    LaunchedEffect(fireTv) {
        if (fireTv) remote.startHosting()
    }
    var announcedPeer by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(remote.hostPeer) {
        val peer = remote.hostPeer
        if (peer != null && peer != announcedPeer && browsing) {
            controller.showNotice("$peer connected")
            if (fireTv) showRemote = false
        }
        announcedPeer = peer
    }

    val playing = playingId?.let { id -> downloads.items.firstOrNull { it.id == id } }
    controller.duplicateWarning?.let { warning ->
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { controller.duplicateWarning = null },
            title = { Text("Already downloaded") },
            text = { Text("“${warning.title}” is ${warning.stateDescription}. Download another copy?") },
            confirmButton = {
                androidx.compose.material3.TextButton(onClick = { controller.confirmDuplicateDownload(downloads) }) {
                    Text("Download Again")
                }
            },
            dismissButton = {
                androidx.compose.material3.TextButton(onClick = { controller.duplicateWarning = null }) { Text("Cancel") }
            }
        )
    }
    BackHandler(enabled = legal == null && (playing != null || sheet != null || showRemote || controller.canGoBack || (fireTv && browsing))) {
        when {
            playing != null -> playingId = null
            sheet != null -> sheet = null
            showRemote -> showRemote = false
            controller.canGoBack -> controller.goBack()
            fireTv && browsing -> {
                controller.persistSession()
                browsing = false
            }
        }
    }

    if (fireTv && !browsing) {
        FireTvHome(
            controller = controller,
            remote = remote,
            onWatch = {
                controller.armFireTvEntry()
                browsing = true
            }
        )
        return
    }

    Box(Modifier.fillMaxSize().background(LobbyBackground)) {
        Column(Modifier.fillMaxSize()) {
            AnimatedVisibility(
                visible = chromeVisible,
                enter = slideInVertically() + fadeIn(),
                exit = slideOutVertically() + fadeOut()
            ) {
                Toolbar(
                    controller = controller,
                    downloadsActive = downloads.activeDownloadCount > 0,
                    onSources = { sheet = LobbySheet.SOURCES },
                    onProtection = { sheet = LobbySheet.PROTECTION },
                    onDownloads = { sheet = LobbySheet.DOWNLOADS },
                    onRemote = { showRemote = true },
                    remoteActive = remote.hosting || remote.link is RemoteLink.Connected || remote.link is RemoteLink.Paired,
                    onSave = {
                        if (Build.VERSION.SDK_INT >= 33 &&
                            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                        ) {
                            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                        }
                        controller.downloadCurrent(downloads)
                    },
                    onHide = { chromeVisible = false }
                )
            }
            if (remote.hosting && (!fireTv || (chromeVisible && remote.hostPeer == null))) {
                TextButton(onClick = { showRemote = true }, modifier = Modifier.fillMaxWidth()) {
                    Text(
                        if (remote.hostPeer != null) "Controlled by ${remote.hostPeer}" else "Remote PIN ${remote.pin}",
                        color = LobbyAccent,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
            Box(Modifier.weight(1f).fillMaxWidth()) {
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { viewContext ->
                        val swipe = createLobbyWebView(viewContext, controller)
                        swipe.lobbyWebView()?.loadUrl(controller.initialPageUrl())
                        webHost.value = swipe
                        swipe
                    },
                    onRelease = { swipe ->
                        val webView = swipe.lobbyWebView()
                        webView?.removeJavascriptInterface("LobbyBridge")
                        webView?.destroy()
                        webHost.value = null
                        nowPlaying.webPlayer.reset()
                    }
                )
                controller.errorMessage?.let { message ->
                    ErrorOverlay(message, onHome = controller::goHome, onRetry = controller::reload)
                }
                if (!chromeVisible) {
                    TextButton(
                        onClick = { chromeVisible = true },
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .statusBarsPadding()
                            .padding(12.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            SourceLogo(controller.selectedSource, 22.dp)
                            Spacer(Modifier.width(8.dp))
                            Text(controller.selectedSource.name, color = Color.White, maxLines = 1)
                            Icon(Icons.Filled.KeyboardArrowDown, contentDescription = "Show controls", tint = Color.White)
                        }
                    }
                }
                controller.notice?.let { text ->
                    Text(
                        text,
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .padding(top = 12.dp)
                            .clip(RoundedCornerShape(20.dp))
                            .background(LobbySurface)
                            .padding(horizontal = 14.dp, vertical = 8.dp),
                        color = Color.White,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        }
        if (playing != null) {
            OfflinePlayer(itemId = playing.id, downloads = downloads, onClose = { playingId = null })
        }
        if (showRemote) {
            RemoteScreen(controller = controller, hub = remote, onClose = { showRemote = false })
        }
        legal?.let { kind ->
            LegalScreen(kind = kind, onClose = { legal = null })
        }
    }

    if (sheet != null) {
        ModalBottomSheet(
            onDismissRequest = { sheet = null },
            sheetState = sheetState,
            containerColor = LobbyBackground
        ) {
            when (sheet) {
                LobbySheet.SOURCES -> SourcesSheet(
                    controller = controller,
                    onOpen = { sheet = null }
                )
                LobbySheet.PROTECTION -> ProtectionSheet(
                    controller = controller,
                    onOpenLegal = {
                        legal = it
                        sheet = null
                    }
                )
                LobbySheet.DOWNLOADS -> DownloadsSheet(
                    controller = controller,
                    downloads = downloads,
                    onPlay = { playingId = it },
                    onRetryFromPage = { sheet = null }
                )
                null -> Unit
            }
        }
    }
}

@Composable
private fun Toolbar(
    controller: BrowserController,
    downloadsActive: Boolean,
    onSources: () -> Unit,
    onProtection: () -> Unit,
    onDownloads: () -> Unit,
    onRemote: () -> Unit,
    remoteActive: Boolean,
    onSave: () -> Unit,
    onHide: () -> Unit
) {
    val television = LocalConfiguration.current.uiMode and Configuration.UI_MODE_TYPE_MASK ==
        Configuration.UI_MODE_TYPE_TELEVISION
    Column(
        Modifier
            .fillMaxWidth()
            .background(LobbySurface.copy(alpha = 0.94f))
            .windowInsetsPadding(WindowInsets.statusBars)
            .padding(horizontal = if (television) 48.dp else 0.dp, vertical = if (television) 8.dp else 0.dp)
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .then(if (television) Modifier.horizontalScroll(rememberScrollState()) else Modifier)
                .padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            TextButton(
                onClick = onSources,
                modifier = if (television) Modifier else Modifier.weight(1f, fill = false)
            ) {
                SourceLabel(controller.selectedSource)
            }
            if (!television) {
                Spacer(Modifier.weight(1f))
            }
            ToolIcon(Icons.AutoMirrored.Filled.ArrowBack, "Back", controller.canGoBack, controller::goBack)
            ToolIcon(Icons.AutoMirrored.Filled.ArrowForward, "Forward", controller.canGoForward, controller::goForward)
            if (controller.isLoading) {
                ToolIcon(Icons.Filled.Close, "Stop", true, controller::stop)
            } else {
                ToolIcon(Icons.Filled.Refresh, "Reload", true, controller::reload)
            }
            ToolIcon(Icons.Filled.Home, "Home", true, controller::goHome)
            if (controller.selectedSource.allowsDownload) {
                if (controller.hlsCandidate != null) {
                    TextButton(onClick = onSave) {
                        Text("Save", color = LobbyBackground, fontWeight = FontWeight.Bold, modifier = Modifier
                            .clip(RoundedCornerShape(16.dp))
                            .background(LobbyAccent)
                            .padding(horizontal = 10.dp, vertical = 4.dp))
                    }
                }
                Box {
                    ToolIcon(Icons.Filled.Download, "Downloads", true, onDownloads)
                    if (downloadsActive) {
                        Box(
                            Modifier
                                .align(Alignment.TopEnd)
                                .padding(top = 8.dp, end = 8.dp)
                                .size(7.dp)
                                .clip(CircleShape)
                                .background(LobbyAccent)
                        )
                    }
                }
            }
            ToolIcon(
                Icons.Filled.SettingsRemote,
                "Remote",
                true,
                onRemote,
                if (remoteActive) LobbyAccent else Color.White
            )
            ToolIcon(Icons.Filled.Shield, "Protection", true, onProtection, LobbyAccent)
            ToolIcon(Icons.Filled.KeyboardArrowUp, "Hide controls", true, onHide)
        }
        if (controller.isLoading) {
            LinearProgressIndicator(
                progress = { controller.progress.toFloat().coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth().height(3.dp),
                color = LobbyAccent,
                trackColor = Color.Transparent
            )
        }
    }
}

@Composable
private fun RowScope.SourceLabel(source: MediaSource) {
    SourceLogo(source, 28.dp)
    Spacer(Modifier.width(8.dp))
    Text(
        source.name,
        color = Color.White,
        fontWeight = FontWeight.SemiBold,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis
    )
}

@Composable
private fun ToolIcon(
    icon: ImageVector,
    label: String,
    enabled: Boolean,
    onClick: () -> Unit,
    tint: Color = Color.White
) {
    IconButton(onClick = onClick, enabled = enabled) {
        Icon(icon, contentDescription = label, tint = if (enabled) tint else Color.White.copy(alpha = 0.28f))
    }
}

@Composable
private fun ErrorOverlay(message: String, onHome: () -> Unit, onRetry: () -> Unit) {
    Column(
        Modifier.fillMaxSize().background(LobbyBackground.copy(alpha = 0.94f)).padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Icon(Icons.Filled.WifiOff, contentDescription = null, tint = LobbyAccent, modifier = Modifier.size(36.dp))
        Spacer(Modifier.height(16.dp))
        Text(message, color = Color.White, textAlign = TextAlign.Center)
        Spacer(Modifier.height(16.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            TextButton(onClick = onHome) { Text("Home") }
            TextButton(onClick = onRetry) { Text("Try Again", color = LobbyAccent) }
        }
    }
}

@Composable
fun SourceLogo(source: MediaSource, size: androidx.compose.ui.unit.Dp) {
    val context = LocalContext.current
    var logo by remember(source.home) { mutableStateOf(SourceLogos.peek(source.home)) }
    LaunchedEffect(source.home) {
        if (logo != null) return@LaunchedEffect
        logo = SourceLogos.load(context, source.home)
    }
    val bitmap = logo
    if (bitmap != null) {
        Image(
            bitmap = bitmap.asImageBitmap(),
            contentDescription = source.name,
            modifier = Modifier
                .size(size)
                .clip(RoundedCornerShape(size / 5)),
            contentScale = ContentScale.Fit
        )
    } else {
        Monogram(source.name, size)
    }
}

@Composable
fun Monogram(name: String, size: androidx.compose.ui.unit.Dp) {
    val letter = name.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "?"
    Box(
        Modifier.size(size).clip(CircleShape).background(LobbyAccent),
        contentAlignment = Alignment.Center
    ) {
        Text(letter, color = LobbyBackground, fontWeight = FontWeight.Bold, fontSize = (size.value * 0.42f).sp)
    }
}

@OptIn(UnstableApi::class)
@Composable
private fun OfflinePlayer(itemId: String, downloads: HlsDownloadManager, onClose: () -> Unit) {
    val context = LocalContext.current
    val item = downloads.items.firstOrNull { it.id == itemId }
    val player = remember(itemId) {
        val current = downloads.items.firstOrNull { it.id == itemId } ?: return@remember null
        runCatching { downloads.createPlayer(context, current) }.getOrNull()
    }
    DisposableEffect(player) {
        val nowPlaying = LobbyApp.instance.nowPlaying
        player?.let { nowPlaying.useOffline(it) }
        onDispose {
            player?.let { nowPlaying.releaseOffline(it) }
            player?.release()
        }
    }
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        if (player != null) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { viewContext ->
                    PlayerView(viewContext).apply { this.player = player }
                }
            )
        } else {
            Text(
                item?.errorMessage ?: "This offline video needs to be downloaded again.",
                color = Color.White,
                modifier = Modifier.align(Alignment.Center).padding(24.dp),
                textAlign = TextAlign.Center
            )
        }
        IconButton(onClick = onClose, modifier = Modifier.statusBarsPadding()) {
            Icon(Icons.Filled.Close, contentDescription = "Close player", tint = Color.White)
        }
    }
}
