package com.bayonetbarontech.lobby.download

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.StatFs
import android.os.SystemClock
import android.webkit.CookieManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheKeyFactory
import androidx.media3.datasource.cache.NoOpCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.dash.manifest.DashManifestParser
import androidx.media3.exoplayer.dash.offline.DashDownloader
import androidx.media3.exoplayer.hls.offline.HlsDownloader
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistParser
import androidx.media3.exoplayer.offline.Downloader
import androidx.media3.exoplayer.offline.ProgressiveDownloader
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.bayonetbarontech.lobby.MainActivity
import com.bayonetbarontech.lobby.data.DownloadStore
import com.bayonetbarontech.lobby.model.DownloadFailureKind
import com.bayonetbarontech.lobby.model.DownloadItem
import com.bayonetbarontech.lobby.model.DownloadQuality
import com.bayonetbarontech.lobby.model.DownloadState
import com.bayonetbarontech.lobby.model.HlsCandidate
import com.bayonetbarontech.lobby.model.StreamFormat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedDeque
import kotlin.coroutines.coroutineContext

/**
 * Offline downloads of HLS, DASH and direct video files into a per-item Media3 cache.
 *
 * Flow: [startDownload] queues an item → [launch] runs it when a slot (max [MAX_CONCURRENT]) and an allowed
 * network are free → [prepare] identifies the format from the response bytes and picks the renditions →
 * a Media3 [Downloader] fills the cache → the item plays offline from the same cache ([createPlayer]).
 */
@OptIn(UnstableApi::class)
class HlsDownloadManager(private val context: Context) {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("lobby", Context.MODE_PRIVATE)
    private val store = DownloadStore(app)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val jobs = ConcurrentHashMap<String, Job>()
    private val downloaders = ConcurrentHashMap<String, Downloader>()
    private val paused = ConcurrentHashMap.newKeySet<String>()
    private val removed = ConcurrentHashMap.newKeySet<String>()
    /** Bumped on every launch, pause and delete, so late events from an older attempt are ignored. */
    private val generations = ConcurrentHashMap<String, Int>()
    /** Transfers stopped because the network no longer satisfies Wi-Fi only; they wait and carry on. */
    private val networkHeld = ConcurrentHashMap.newKeySet<String>()
    private val lastSavedAt = ConcurrentHashMap<String, Long>()
    /** Ids waiting for a free slot (at most [MAX_CONCURRENT] downloads transfer at once). */
    private val waiting = ConcurrentLinkedDeque<String>()
    /** Ticks on every network change and Wi-Fi-only toggle; waiters re-check [networkAllowed]. */
    private val networkTick = MutableStateFlow(0L)
    private val _banners = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val banners = _banners.asSharedFlow()
    private var cache: SimpleCache? = null
    private var service: DownloadService? = null

    var items by mutableStateOf(store.load())
        private set
    var preferredQuality by mutableStateOf(
        DownloadQuality.fromStorage(prefs.getString(QUALITY_KEY, null))
    )
        private set
    var wifiOnly by mutableStateOf(prefs.getBoolean(WIFI_ONLY_KEY, true))
        private set

    /** Bytes held for every item, including partly downloaded ones (their segments stay cached). */
    val totalStorageBytes: Long
        get() = items.sumOf { it.bytes.coerceAtLeast(0) }

    val activeDownloadCount: Int
        get() = items.count { it.state == DownloadState.DOWNLOADING || it.state == DownloadState.QUEUED }

    init {
        createChannel()
        watchNetwork()
        scope.launch { verifyFilesOnDisk() }
    }

    fun setQuality(quality: DownloadQuality) {
        preferredQuality = quality
        prefs.edit().putString(QUALITY_KEY, quality.storageKey).apply()
    }

    /** Wi-Fi only (unmetered networks). Applies at once to running and waiting downloads. */
    fun updateWifiOnly(enabled: Boolean) {
        wifiOnly = enabled
        prefs.edit().putBoolean(WIFI_ONLY_KEY, enabled).apply()
        onNetworkChanged()
    }

    /** An existing download of the same stream (anything except failed / purged), used to warn before saving a copy. */
    fun existingDownload(streamUrl: String): DownloadItem? = items.firstOrNull {
        it.originalUrl == streamUrl && it.state != DownloadState.FAILED && it.state != DownloadState.NEEDS_REDOWNLOAD
    }

    fun rename(item: DownloadItem, newTitle: String) {
        val trimmed = newTitle.trim()
        if (trimmed.isEmpty()) return
        update(item.id) { it.copy(title = trimmed) }
    }

    /** Adds " (2)", " (3)"… so duplicate saves are distinguishable in the list. */
    private fun uniqueTitle(title: String): String {
        val taken = items.map { it.title }.toSet()
        if (title !in taken) return title
        var n = 2
        while ("$title ($n)" in taken) n++
        return "$title ($n)"
    }

    fun attach(service: DownloadService) {
        this.service = service
        service.showForeground(foregroundNotification())
    }

    fun detach(service: DownloadService) {
        if (this.service === service) this.service = null
    }

    /** Android 15+ ends dataSync foreground services after their daily limit: pause instead of crashing. */
    fun onForegroundTimeout() {
        items.filter { it.state == DownloadState.DOWNLOADING || it.state == DownloadState.QUEUED }.forEach { item ->
            pause(item)
            update(item.id) {
                it.copy(errorMessage = "Android paused this download after its background time limit. Tap resume to continue.")
            }
        }
    }

    fun startDownload(
        candidate: HlsCandidate?,
        fallbackSourceId: String,
        fallbackPageUrl: String?,
        fallbackTitle: String,
        userAgent: String,
        allowsDownload: Boolean,
        allowDuplicate: Boolean = false
    ) {
        if (!allowsDownload) return
        if (candidate == null) {
            insertFailed(
                title = fallbackTitle.ifBlank { "Unavailable Stream" },
                sourceId = fallbackSourceId,
                pageUrl = fallbackPageUrl,
                message = "No downloadable video was found on this page. Start playback first and try again.",
                kind = DownloadFailureKind.NO_CANDIDATE
            )
            postBanner("No video found on this page")
            return
        }
        val existing = items.firstOrNull {
            it.originalUrl == candidate.streamUrl &&
                (it.state == DownloadState.DOWNLOADING || it.state == DownloadState.QUEUED || it.state == DownloadState.PAUSED)
        }
        if (existing != null && !allowDuplicate) {
            postBanner("Already downloading “${existing.title}”")
            return
        }
        var title = candidate.pageTitle.trim().ifBlank { fallbackTitle.ifBlank { "Saved Video" } }
        if (allowDuplicate) title = uniqueTitle(title)
        val item = DownloadItem(
            id = UUID.randomUUID().toString(),
            title = title,
            sourceId = candidate.sourceId,
            originalUrl = candidate.streamUrl,
            pageUrl = candidate.pageUrl ?: fallbackPageUrl,
            mediaUrl = null,
            pageOrigin = candidate.pageOrigin,
            userAgent = userAgent,
            state = DownloadState.QUEUED,
            progress = 0.0,
            bytes = 0,
            createdAt = System.currentTimeMillis(),
            errorMessage = null,
            failureKind = null,
            format = candidate.format
        )
        items = listOf(item) + items
        persist()
        postBanner("Preparing download…")
        launch(item)
    }

    fun retry(item: DownloadItem) {
        if (item.originalUrl.isBlank()) {
            update(item.id) {
                it.copy(
                    state = DownloadState.FAILED,
                    failureKind = DownloadFailureKind.NO_CANDIDATE,
                    errorMessage = "No stream URL is stored for this item. Open the page to capture it again."
                )
            }
            return
        }
        paused.remove(item.id)
        removed.remove(item.id)
        waiting.remove(item.id)
        bumpGeneration(item.id)
        downloaders.remove(item.id)?.cancel()
        jobs.remove(item.id)?.cancel()
        update(item.id) {
            it.copy(state = DownloadState.QUEUED, progress = 0.0, bytes = 0, errorMessage = null, failureKind = null)
        }
        items.firstOrNull { it.id == item.id }?.let { launch(it) }
    }

    /** Works for a running, a network-waiting and a slot-waiting (queued) download alike. */
    fun pause(item: DownloadItem) {
        paused.add(item.id)
        waiting.remove(item.id)
        bumpGeneration(item.id)
        downloaders[item.id]?.cancel()
        jobs[item.id]?.cancel()
        update(item.id) { it.copy(state = DownloadState.PAUSED) }
        refreshService()
        drainQueue()
    }

    fun resume(item: DownloadItem) {
        paused.remove(item.id)
        val current = items.firstOrNull { it.id == item.id } ?: return
        launch(current)
    }

    fun cancelAndDelete(item: DownloadItem) {
        removed.add(item.id)
        waiting.remove(item.id)
        paused.remove(item.id)
        generations.remove(item.id)
        lastSavedAt.remove(item.id)
        downloaders.remove(item.id)?.cancel()
        val job = jobs.remove(item.id)
        job?.cancel()
        items = items.filter { it.id != item.id }
        persist()
        // Wait for the transfer thread to stop first, or it may write one more segment after the cleanup.
        scope.launch {
            job?.join()
            withContext(Dispatchers.IO) { removeCached(item.id) }
        }
        cancelResultNotification(item.id)
        refreshService()
        drainQueue()
    }

    fun hasMedia(id: String): Boolean = runCatching {
        cache().keys.any { it.startsWith("$id|") }
    }.getOrDefault(false)

    suspend fun verifyFilesOnDisk() {
        val snapshot = items
        val reconciled = withContext(Dispatchers.IO) {
            snapshot.map { item ->
                if (jobs[item.id]?.isActive == true || waiting.contains(item.id)) return@map item
                when (item.state) {
                    DownloadState.DOWNLOADING, DownloadState.QUEUED -> item.copy(
                        state = DownloadState.FAILED,
                        failureKind = DownloadFailureKind.NETWORK_LOST,
                        errorMessage = "Download was interrupted while the app was closed."
                    )
                    DownloadState.COMPLETED -> if (hasMedia(item.id)) item else item.copy(
                        state = DownloadState.NEEDS_REDOWNLOAD,
                        errorMessage = "Offline file is missing. Re-download to play offline."
                    )
                    DownloadState.NEEDS_REDOWNLOAD -> if (hasMedia(item.id)) {
                        item.copy(state = DownloadState.COMPLETED, errorMessage = null)
                    } else {
                        item
                    }
                    else -> item
                }
            }
        }
        val updates = reconciled.associateBy { it.id }
        val merged = items.map { current ->
            val prior = snapshot.firstOrNull { it.id == current.id }
            val updated = updates[current.id]
            // Skip anything that changed (or started) while the check ran.
            if (prior != null && updated != null && current == prior && jobs[current.id]?.isActive != true) updated else current
        }
        if (merged != items) {
            items = merged
            persist()
        }
    }

    fun createPlayer(context: Context, item: DownloadItem): ExoPlayer {
        val attributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .build()
        val player = ExoPlayer.Builder(context)
            .setMediaSourceFactory(DefaultMediaSourceFactory(dataSourceFactory(item)))
            .setAudioAttributes(attributes, true) // take audio focus, pause when another app plays
            .setHandleAudioBecomingNoisy(true) // pause when headphones are unplugged
            .build()
        // Title for the media notification and lock screen.
        val metadata = MediaMetadata.Builder().setTitle(item.title).setArtist("Lobby · Offline").build()
        player.setMediaItem(mediaItemFor(item).buildUpon().setMediaMetadata(metadata).build())
        player.prepare()
        player.playWhenReady = true
        return player
    }

    fun foregroundNotification(): Notification {
        val active = items.firstOrNull { it.state == DownloadState.DOWNLOADING } ?: items.firstOrNull { it.state == DownloadState.QUEUED }
        val title = active?.title ?: "Lobby"
        val percent = ((active?.progress ?: 0.0) * 100).toInt().coerceIn(0, 100)
        val others = (activeDownloadCount - 1).coerceAtLeast(0)
        val text = when {
            active == null -> "Saving video"
            active.state == DownloadState.QUEUED -> active.errorMessage ?: "Queued"
            others > 0 -> "Downloading $percent% · $others more"
            else -> "Downloading $percent%"
        }
        return NotificationCompat.Builder(app, CHANNEL_ID)
            .setSmallIcon(com.bayonetbarontech.lobby.R.drawable.ic_stat_download)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(openAppIntent())
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setProgress(100, percent, active != null && active.progress <= 0.0)
            .build()
    }

    // region Queue and transfer

    private fun launch(item: DownloadItem) {
        if (jobs[item.id]?.isActive == true) return
        update(item.id) { it.copy(state = DownloadState.QUEUED, errorMessage = null, failureKind = null) }
        if (activeJobCount() >= MAX_CONCURRENT) {
            if (!waiting.contains(item.id)) waiting.add(item.id)
            refreshService()
            return
        }
        waiting.remove(item.id)
        val generation = bumpGeneration(item.id)
        val job = scope.launch(start = CoroutineStart.LAZY) { transfer(item.id, generation) }
        jobs[item.id] = job
        job.start()
    }

    private fun bumpGeneration(id: String): Int = generations.merge(id, 1) { old, _ -> old + 1 } ?: 1

    private suspend fun transfer(id: String, generation: Int) {
        fun stale() = generations[id] != generation || removed.contains(id) || paused.contains(id)
        var activeDownloader: Downloader? = null
        try {
            refreshService()
            awaitAllowedNetwork(id)
            if (stale()) return
            val queued = items.firstOrNull { it.id == id } ?: return
            val ready = withContext(Dispatchers.IO) { prepare(queued) }
            // The item may have been paused or deleted during the check: only start if it is still queued.
            if (stale() || items.firstOrNull { it.id == id }?.state != DownloadState.QUEUED) return
            when (ready) {
                is Prepare.Failed -> {
                    fail(id, ready.kind, ready.message)
                    return
                }
                is Prepare.Ready -> Unit
            }
            val changed = queued.mediaUrl != null &&
                (queued.mediaUrl != ready.mediaUrl || queued.streamKeys != ready.streamKeys || queued.format != ready.format)
            // Different renditions or a re-signed URL: the old segments can never be reused.
            if (changed) withContext(Dispatchers.IO) { removeCached(id) }
            update(id) {
                it.copy(
                    state = DownloadState.DOWNLOADING,
                    mediaUrl = ready.mediaUrl,
                    format = ready.format,
                    streamKeys = ready.streamKeys,
                    errorMessage = null,
                    failureKind = null
                )
            }
            val current = items.firstOrNull { it.id == id } ?: return
            postBanner("Downloading “${current.title}”")
            refreshService()
            var attempts = 0
            var bytesAtLastDrop = -1L
            while (true) {
                val downloader = downloaderFor(current)
                activeDownloader = downloader
                downloaders[id] = downloader
                try {
                    withContext(Dispatchers.IO) {
                        downloader.download { _, bytesDownloaded, percentDownloaded ->
                            val fraction = if (percentDownloaded >= 0f) (percentDownloaded / 100.0).coerceIn(0.0, 1.0) else 0.0
                            scope.launch { onProgress(id, generation, bytesDownloaded, fraction) }
                        }
                    }
                    break
                } catch (error: Exception) {
                    coroutineContext.ensureActive()
                    if (stale()) return
                    downloaders.remove(id, downloader)
                    if (networkHeld.remove(id)) {
                        // Stopped by us because the network stopped meeting Wi-Fi only.
                        awaitAllowedNetwork(id, force = true)
                        if (stale()) return
                        continue
                    }
                    if (error !is IOException || !isNetworkError(error)) throw error
                    val bytesNow = items.firstOrNull { it.id == id }?.bytes ?: 0L
                    if (bytesNow > bytesAtLastDrop) attempts = 0 // progress since the last drop: a fresh budget
                    bytesAtLastDrop = bytesNow
                    if (attempts >= MAX_NETWORK_RETRIES) throw error
                    attempts++
                    update(id) { it.copy(state = DownloadState.QUEUED, errorMessage = "Connection dropped. Retrying…") }
                    delay(backoffMillis(attempts))
                    if (stale()) return
                    awaitAllowedNetwork(id)
                    if (stale()) return
                    update(id) { it.copy(state = DownloadState.DOWNLOADING, errorMessage = null) }
                }
            }
            if (stale()) return
            if (current.format == StreamFormat.FILE) {
                val head = withContext(Dispatchers.IO) { runCatching { cachedHead(current) }.getOrNull() }
                if (head == null || !StreamSniffer.detect(head).isFile) {
                    fail(id, DownloadFailureKind.UNSUPPORTED_FORMAT, "The server sent something other than a video file. Open the page and try again.")
                    withContext(Dispatchers.IO) { removeCached(id) }
                    return
                }
            }
            val size = withContext(Dispatchers.IO) { cachedBytes(id) }
            update(id) {
                it.copy(
                    state = DownloadState.COMPLETED,
                    progress = 1.0,
                    bytes = maxOf(size, it.bytes, 0),
                    errorMessage = null,
                    failureKind = null
                )
            }
            items.firstOrNull { it.id == id }?.let { notifyResult(it) }
            postBanner("Saved “${current.title}”")
        } catch (_: CancellationException) {
            // Paused, deleted or retried: the newer action owns the item now.
        } catch (error: Exception) {
            if (stale()) return
            val mapped = classify(error)
            fail(id, mapped.first, mapped.second)
        } finally {
            activeDownloader?.let { downloaders.remove(id, it) }
            networkHeld.remove(id)
            val me = coroutineContext[Job]
            if (me != null && jobs[id] === me) jobs.remove(id)
            refreshService()
            drainQueue()
        }
    }

    private fun backoffMillis(attempt: Int): Long = (2_000L shl (attempt - 1).coerceIn(0, 4)).coerceAtMost(30_000L)

    private fun activeJobCount(): Int = jobs.values.count { it.isActive }

    /** Starts waiting downloads while slots are free. */
    private fun drainQueue() {
        while (activeJobCount() < MAX_CONCURRENT) {
            val id = waiting.pollFirst() ?: return
            val next = items.firstOrNull { it.id == id && it.state == DownloadState.QUEUED } ?: continue
            launch(next)
        }
    }

    private fun onProgress(id: String, generation: Int, bytes: Long, fraction: Double) {
        if (generations[id] != generation) return
        val index = items.indexOfFirst { it.id == id }
        if (index < 0) return
        val current = items[index]
        if (current.state != DownloadState.DOWNLOADING) return
        val now = SystemClock.elapsedRealtime()
        val last = lastSavedAt[id] ?: 0L
        val step = kotlin.math.abs(fraction - current.progress)
        // Keep the UI to ~1 update a second or 1%, and disk and the notification to one every 2 s or 2%.
        if (step < 0.01 && now - last < 1_000) return
        items = items.toMutableList().also {
            it[index] = current.copy(progress = fraction, bytes = maxOf(current.bytes, bytes))
        }
        if (step >= 0.02 || now - last >= 2_000) {
            lastSavedAt[id] = now
            persist()
            refreshService()
        }
    }

    // endregion

    // region Network

    private fun connectivity(): ConnectivityManager? = app.getSystemService(ConnectivityManager::class.java)

    private fun watchNetwork() {
        val cm = connectivity() ?: return
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = onNetworkChanged()
            override fun onLost(network: Network) = onNetworkChanged()
            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) = onNetworkChanged()
        }
        runCatching { cm.registerDefaultNetworkCallback(callback) }
    }

    private fun onNetworkChanged() {
        scope.launch {
            networkTick.value = networkTick.value + 1
            holdForWifiOnly()
        }
    }

    /** With Wi-Fi only on, stops running transfers as soon as the device leaves an unmetered network. */
    private fun holdForWifiOnly() {
        if (!wifiOnly || networkAllowed()) return
        downloaders.forEach { (id, downloader) ->
            if (networkHeld.add(id)) downloader.cancel()
        }
    }

    private fun waitingMessage(): String =
        if (wifiOnly) "Waiting for Wi-Fi…" else "Waiting for a network connection…"

    /** True when a validated network exists that satisfies the Wi-Fi-only setting. */
    private fun networkAllowed(): Boolean {
        val cm = connectivity() ?: return true
        val caps = cm.getNetworkCapabilities(cm.activeNetwork ?: return false) ?: return false
        if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return false
        if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) return false
        return !wifiOnly || caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }

    /**
     * Suspends until the network satisfies the current setting, showing the item as waiting meanwhile.
     * Re-checks on every network change or Wi-Fi-only toggle, and every 30 s as a fallback.
     */
    private suspend fun awaitAllowedNetwork(id: String, force: Boolean = false) {
        if (!force && networkAllowed()) return
        val wasDownloading = items.firstOrNull { it.id == id }?.state == DownloadState.DOWNLOADING
        update(id) { it.copy(state = DownloadState.QUEUED, errorMessage = waitingMessage()) }
        refreshService()
        while (!networkAllowed()) {
            withTimeoutOrNull(30_000) { networkTick.drop(1).first() }
            update(id) { if (it.state == DownloadState.QUEUED) it.copy(errorMessage = waitingMessage()) else it }
        }
        update(id) {
            if (it.state != DownloadState.QUEUED) it
            else it.copy(state = if (wasDownloading || force) DownloadState.DOWNLOADING else DownloadState.QUEUED, errorMessage = null)
        }
    }

    private fun isNetworkError(error: Throwable): Boolean {
        var cause: Throwable? = error
        var depth = 0
        while (cause != null && depth < 6) {
            if (cause is HttpDataSource.InvalidResponseCodeException) return false
            if (cause is java.net.UnknownHostException ||
                cause is java.net.SocketException ||
                cause is java.net.SocketTimeoutException ||
                cause is java.net.ConnectException ||
                cause is HttpDataSource.HttpDataSourceException
            ) return true
            cause = cause.cause
            depth++
        }
        return classify(error as? Exception ?: return false).first == DownloadFailureKind.NETWORK_LOST
    }

    // endregion

    // region Pre-download check

    private fun prepare(item: DownloadItem): Prepare {
        val free = availableBytes()
        if (free != null && free < MIN_FREE_BYTES) {
            return Prepare.Failed(DownloadFailureKind.NO_DISK_SPACE, "Not enough free storage on this device to save this video.")
        }
        val headers = headersFor(item, item.originalUrl)
        val probe = try {
            probe(item.originalUrl, headers)
        } catch (error: Exception) {
            val mapped = classify(error)
            return Prepare.Failed(mapped.first, mapped.second)
        }
        httpFailure(probe.code, "Stream")?.let { return it }
        return when (probe.kind) {
            SniffedKind.HLS -> prepareHls(item, probe)
            SniffedKind.DASH -> prepareDash(probe)
            SniffedKind.HTML -> Prepare.Failed(
                DownloadFailureKind.EXPIRED_URL,
                "The link returned a web page instead of a video. The link may have expired: open the page and retry."
            )
            SniffedKind.UNKNOWN -> Prepare.Failed(
                DownloadFailureKind.UNSUPPORTED_FORMAT,
                "This isn't a video format Lobby can save."
            )
            else -> prepareFile(probe, free)
        }
    }

    private fun prepareHls(item: DownloadItem, probe: Probe): Prepare {
        val body = probe.text()
        checkEncryption(item, body, probe.url)?.let { return it }
        if (!PlaylistInspector.isMultivariant(body)) {
            if (!PlaylistInspector.hasEndList(body)) return liveFailure()
            return Prepare.Ready(StreamFormat.HLS, probe.url, emptyList())
        }
        val master = runCatching {
            HlsPlaylistParser().parse(Uri.parse(probe.url), ByteArrayInputStream(probe.body)) as? HlsMultivariantPlaylist
        }.getOrNull() ?: return Prepare.Failed(DownloadFailureKind.OTHER, "The stream's master playlist couldn't be read.")
        val selection = StreamSelector.hls(master, preferredQuality)
            ?: return Prepare.Failed(DownloadFailureKind.OTHER, "The master playlist doesn't list any playable streams.")
        // Only the chosen video and audio playlists are saved (and played offline), so check those.
        for (url in selection.mediaPlaylistUrls) {
            val child = try {
                probe(url, headersFor(item, url))
            } catch (error: Exception) {
                val mapped = classify(error)
                return Prepare.Failed(mapped.first, mapped.second)
            }
            httpFailure(child.code, "Stream playlist")?.let { return it }
            if (child.kind != SniffedKind.HLS) {
                return Prepare.Failed(DownloadFailureKind.OTHER, "One of the stream's quality levels isn't a valid playlist.")
            }
            val text = child.text()
            if (PlaylistInspector.isMultivariant(text)) {
                return Prepare.Failed(DownloadFailureKind.UNSUPPORTED_FORMAT, "Nested master playlists aren't supported.")
            }
            if (!PlaylistInspector.hasEndList(text)) return liveFailure()
            checkEncryption(item, text, child.url)?.let { return it }
        }
        return Prepare.Ready(StreamFormat.HLS, probe.url, StreamSelector.encode(selection.streamKeys))
    }

    private fun prepareDash(probe: Probe): Prepare {
        val manifest = runCatching {
            DashManifestParser().parse(Uri.parse(probe.url), ByteArrayInputStream(probe.body))
        }.getOrNull() ?: return Prepare.Failed(DownloadFailureKind.OTHER, "The DASH manifest couldn't be read.")
        if (manifest.dynamic) return liveFailure()
        return when (val selection = StreamSelector.dash(manifest, preferredQuality)) {
            is StreamSelector.DashSelection.Ok ->
                Prepare.Ready(StreamFormat.DASH, probe.url, StreamSelector.encode(selection.streamKeys))
            StreamSelector.DashSelection.Drm -> Prepare.Failed(
                DownloadFailureKind.DRM_PROTECTED,
                "This DASH stream is DRM-protected (Widevine, PlayReady or ClearKey) and cannot be downloaded."
            )
            StreamSelector.DashSelection.Empty -> Prepare.Failed(
                DownloadFailureKind.OTHER,
                "The DASH manifest doesn't list any playable video or audio."
            )
        }
    }

    private fun prepareFile(probe: Probe, free: Long?): Prepare {
        if (probe.contentLength > 0 && free != null && free < probe.contentLength + MIN_FREE_BYTES) {
            return Prepare.Failed(DownloadFailureKind.NO_DISK_SPACE, "Not enough free storage for this video (${probe.contentLength / (1024 * 1024)} MB).")
        }
        return Prepare.Ready(StreamFormat.FILE, probe.url, emptyList())
    }

    private fun liveFailure() = Prepare.Failed(
        DownloadFailureKind.LIVE_STREAM,
        "This is a live stream and can’t be downloaded. Only complete (on-demand) videos can be saved."
    )

    private fun httpFailure(code: Int, what: String): Prepare.Failed? = when (code) {
        in 200..299 -> null
        403 -> Prepare.Failed(DownloadFailureKind.FORBIDDEN_403, "Access denied (HTTP 403). The server rejected the session. Open the page and retry.")
        401, 410 -> Prepare.Failed(DownloadFailureKind.EXPIRED_URL, "This video link has expired (HTTP $code). Open the page and retry.")
        404 -> Prepare.Failed(DownloadFailureKind.EXPIRED_URL, "$what not found (HTTP 404). Reload the page and retry.")
        else -> Prepare.Failed(DownloadFailureKind.OTHER, "$what server returned HTTP $code.")
    }

    private fun checkEncryption(item: DownloadItem, body: String, playlistUrl: String): Prepare.Failed? =
        when (val encryption = PlaylistInspector.encryptionStatus(body, playlistUrl)) {
            is EncryptionStatus.Rejected -> Prepare.Failed(encryption.kind, encryption.message)
            is EncryptionStatus.Aes128 -> verifyKeys(item, encryption.keyUrls)
            EncryptionStatus.Clear -> null
        }

    /** Each AES-128 key must download and be a real key (16 or 32 bytes), not an error page. */
    private fun verifyKeys(item: DownloadItem, urls: List<String>): Prepare.Failed? {
        for (keyUrl in urls) {
            try {
                val connection = open(keyUrl, headersFor(item, keyUrl))
                try {
                    val code = connection.responseCode
                    httpFailure(code, "Decryption key")?.let { return it }
                    val length = connection.inputStream.use { readUpTo(it, 64) }.size
                    if (!PlaylistInspector.isValidKeyLength(length)) {
                        return Prepare.Failed(
                            DownloadFailureKind.EXPIRED_URL,
                            "The stream's decryption key request returned something other than a key. Open the page and retry."
                        )
                    }
                } finally {
                    connection.disconnect()
                }
            } catch (error: Exception) {
                val mapped = classify(error)
                return Prepare.Failed(mapped.first, "The stream's decryption key couldn't be fetched (${error.message ?: "network error"}).")
            }
        }
        return null
    }

    /** Opens [url] and identifies it from its first bytes; reads the whole body only for HLS / DASH text. */
    private fun probe(url: String, headers: Map<String, String>): Probe {
        val connection = open(url, headers)
        try {
            val code = connection.responseCode
            val finalUrl = connection.url?.toString() ?: url
            if (code !in 200..299) return Probe(code, finalUrl, -1, SniffedKind.UNKNOWN, ByteArray(0))
            val length = connection.contentLengthLong
            connection.inputStream.use { input ->
                val head = readUpTo(input, StreamSniffer.SNIFF_BYTES)
                val kind = StreamSniffer.detect(head)
                val body = if (kind == SniffedKind.HLS || kind == SniffedKind.DASH) {
                    head + readUpTo(input, MANIFEST_LIMIT - head.size)
                } else {
                    head
                }
                return Probe(code, finalUrl, length, kind, body)
            }
        } finally {
            connection.disconnect()
        }
    }

    private fun open(url: String, headers: Map<String, String>): HttpURLConnection {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = true
            connectTimeout = 15_000
            readTimeout = 20_000
            requestMethod = "GET"
        }
        headers.forEach { (key, value) -> connection.setRequestProperty(key, value) }
        return connection
    }

    private fun headersFor(item: DownloadItem, url: String): Map<String, String> {
        val headers = linkedMapOf<String, String>()
        headers["User-Agent"] = item.userAgent.ifBlank { "Lobby" }
        item.pageOrigin?.let { headers["Referer"] = it }
        val cookie = cookieHeader(listOfNotNull(item.pageUrl, item.originalUrl, url))
        if (cookie.isNotBlank()) headers["Cookie"] = cookie
        return headers
    }

    private fun cookieHeader(urls: List<String>): String {
        val pairs = linkedMapOf<String, String>()
        val manager = runCatching { CookieManager.getInstance() }.getOrNull() ?: return ""
        for (url in urls.distinct()) {
            val raw = runCatching { manager.getCookie(url) }.getOrNull() ?: continue
            raw.split(';').forEach { part ->
                val trimmed = part.trim()
                val eq = trimmed.indexOf('=')
                if (eq > 0) pairs[trimmed.substring(0, eq)] = trimmed
            }
        }
        return pairs.values.joinToString("; ")
    }

    // endregion

    // region Media3 plumbing

    /** The URI, explicit MIME type (so extensionless playlists work) and saved renditions of an item. */
    private fun mediaItemFor(item: DownloadItem): MediaItem {
        val mime = when (item.format) {
            StreamFormat.HLS -> MimeTypes.APPLICATION_M3U8
            StreamFormat.DASH -> MimeTypes.APPLICATION_MPD
            StreamFormat.FILE -> null // progressive: the extractors identify the container from its bytes
        }
        return MediaItem.Builder()
            .setUri(item.mediaUrl ?: item.originalUrl)
            .setMimeType(mime)
            .setStreamKeys(StreamSelector.decode(item.streamKeys))
            .build()
    }

    private fun downloaderFor(item: DownloadItem): Downloader {
        val media = mediaItemFor(item)
        val factory = dataSourceFactory(item)
        return when (item.format) {
            StreamFormat.HLS -> HlsDownloader(media, factory)
            StreamFormat.DASH -> DashDownloader(media, factory)
            StreamFormat.FILE -> ProgressiveDownloader(media, factory)
        }
    }

    /** Network-backed cache source; AES-128 keys go through it too, so they are cached for offline play. */
    private fun dataSourceFactory(item: DownloadItem): CacheDataSource.Factory {
        val upstream = DefaultHttpDataSource.Factory()
            .setUserAgent(item.userAgent.ifBlank { "Lobby" })
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(20_000)
            .setReadTimeoutMs(20_000)
            .setDefaultRequestProperties(headersFor(item, item.mediaUrl ?: item.originalUrl))
        return CacheDataSource.Factory()
            .setCache(cache())
            .setUpstreamDataSourceFactory(upstream)
            .setCacheKeyFactory(cacheKeyFactory(item.id))
    }

    private fun cacheKeyFactory(itemId: String): CacheKeyFactory = CacheKeyFactory { spec ->
        val identity = spec.key ?: spec.uri.toString()
        "$itemId|$identity"
    }

    /** First bytes of a saved file, read from the cache only. */
    private fun cachedHead(item: DownloadItem): ByteArray {
        val source = CacheDataSource.Factory()
            .setCache(cache())
            .setCacheKeyFactory(cacheKeyFactory(item.id))
            .setUpstreamDataSourceFactory(null)
            .createDataSource()
        val uri = Uri.parse(item.mediaUrl ?: item.originalUrl)
        source.open(DataSpec.Builder().setUri(uri).setLength(StreamSniffer.SNIFF_BYTES.toLong()).build())
        try {
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(StreamSniffer.SNIFF_BYTES)
            while (out.size() < StreamSniffer.SNIFF_BYTES) {
                val read = source.read(buffer, 0, StreamSniffer.SNIFF_BYTES - out.size())
                if (read < 0) break
                out.write(buffer, 0, read)
            }
            return out.toByteArray()
        } finally {
            source.close()
        }
    }

    private fun cachedBytes(id: String): Long = runCatching {
        val prefix = "$id|"
        cache().keys.filter { it.startsWith(prefix) }.sumOf { key -> cache().getCachedSpans(key).sumOf { it.length } }
    }.getOrDefault(0L)

    @Synchronized
    private fun cache(): SimpleCache {
        cache?.let { return it }
        val directory = File(app.filesDir, "hls-cache").apply { mkdirs() }
        return SimpleCache(directory, NoOpCacheEvictor(), StandaloneDatabaseProvider(app)).also { cache = it }
    }

    private fun removeCached(id: String) {
        val prefix = "$id|"
        val keys = runCatching { cache().keys.filter { it.startsWith(prefix) } }.getOrDefault(emptyList())
        keys.forEach { key -> runCatching { cache().removeResource(key) } }
    }

    private fun availableBytes(): Long? = runCatching { StatFs(app.filesDir.absolutePath).availableBytes }.getOrNull()

    // endregion

    // region State

    private fun insertFailed(
        title: String,
        sourceId: String,
        pageUrl: String?,
        message: String,
        kind: DownloadFailureKind
    ) {
        val item = DownloadItem(
            id = UUID.randomUUID().toString(),
            title = title,
            sourceId = sourceId,
            originalUrl = "",
            pageUrl = pageUrl,
            mediaUrl = null,
            pageOrigin = null,
            userAgent = "",
            state = DownloadState.FAILED,
            progress = 0.0,
            bytes = 0,
            createdAt = System.currentTimeMillis(),
            errorMessage = message,
            failureKind = kind
        )
        items = listOf(item) + items
        persist()
    }

    private fun fail(id: String, kind: DownloadFailureKind, message: String) {
        update(id) { it.copy(state = DownloadState.FAILED, failureKind = kind, errorMessage = message) }
        items.firstOrNull { it.id == id }?.let { notifyResult(it) }
        postBanner(message)
    }

    private fun update(id: String, block: (DownloadItem) -> DownloadItem) {
        val index = items.indexOfFirst { it.id == id }
        if (index < 0) return
        val next = block(items[index])
        if (next == items[index]) return
        items = items.toMutableList().also { it[index] = next }
        persist()
    }

    private fun persist() {
        store.save(items)
    }

    private fun postBanner(text: String) {
        _banners.tryEmit(text)
    }

    private fun refreshService() {
        val active = items.any { it.state == DownloadState.DOWNLOADING || it.state == DownloadState.QUEUED }
        if (!active) {
            app.stopService(Intent(app, DownloadService::class.java))
            return
        }
        val running = service
        if (running != null) {
            running.showForeground(foregroundNotification())
        } else {
            runCatching {
                ContextCompat.startForegroundService(app, Intent(app, DownloadService::class.java))
            }
        }
    }

    private fun classify(error: Exception): Pair<DownloadFailureKind, String> {
        var cause: Throwable? = error
        while (cause != null) {
            if (cause is HttpDataSource.InvalidResponseCodeException) {
                httpFailure(cause.responseCode, "Video")?.let { return it.kind to it.message }
            }
            cause = cause.cause
        }
        val text = error.message?.lowercase().orEmpty()
        if (text.contains("no space") || text.contains("enospc") || text.contains("disk full")) {
            return DownloadFailureKind.NO_DISK_SPACE to "Download stopped because the device ran out of storage space."
        }
        if (text.contains("403") || text.contains("forbidden")) {
            return DownloadFailureKind.FORBIDDEN_403 to "Access denied (HTTP 403). The server rejected the session headers or cookies."
        }
        if (text.contains("401") || text.contains("410") || text.contains("expired")) {
            return DownloadFailureKind.EXPIRED_URL to "Signed stream URL expired. Open the page again and retry."
        }
        if (text.contains("drm") || text.contains("widevine") || text.contains("fairplay")) {
            return DownloadFailureKind.DRM_PROTECTED to "This stream uses DRM protection or an inaccessible encryption key and cannot be downloaded."
        }
        if (error is java.net.UnknownHostException ||
            error is java.net.SocketTimeoutException ||
            error is java.net.ConnectException ||
            error is IOException && (text.contains("network") || text.contains("host") || text.contains("timed out"))
        ) {
            return DownloadFailureKind.NETWORK_LOST to "Network connection was lost during the download. Check your connection and retry."
        }
        return DownloadFailureKind.OTHER to (error.message?.ifBlank { null } ?: "Download failed.")
    }

    // endregion

    // region Notifications

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = app.getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(CHANNEL_ID, "Downloads", NotificationManager.IMPORTANCE_LOW)
        channel.description = "Offline video downloads"
        manager.createNotificationChannel(channel)
    }

    private fun openAppIntent(): PendingIntent = PendingIntent.getActivity(
        app,
        0,
        Intent(app, MainActivity::class.java),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    /** A finished or failed notification, one per item (replaced if it is retried). */
    @SuppressLint("MissingPermission")
    private fun notifyResult(item: DownloadItem) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(app, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        val manager = NotificationManagerCompat.from(app)
        if (!manager.areNotificationsEnabled()) return
        val success = item.state == DownloadState.COMPLETED
        val notification = NotificationCompat.Builder(app, CHANNEL_ID)
            .setSmallIcon(com.bayonetbarontech.lobby.R.drawable.ic_stat_download)
            .setContentTitle(if (success) "Saved for offline" else "Download failed")
            .setContentText(item.title)
            .setStyle(
                NotificationCompat.BigTextStyle().bigText(
                    if (success) item.title else "${item.title}\n${item.errorMessage.orEmpty()}"
                )
            )
            .setContentIntent(openAppIntent())
            .setAutoCancel(true)
            .build()
        runCatching { manager.notify(resultNotificationId(item.id), notification) }
    }

    private fun cancelResultNotification(id: String) {
        runCatching { NotificationManagerCompat.from(app).cancel(resultNotificationId(id)) }
    }

    private fun resultNotificationId(id: String): Int = NOTIFICATION_ID + 1 + (id.hashCode() and 0xFFFFF)

    // endregion

    private fun readUpTo(input: InputStream, limit: Int): ByteArray {
        if (limit <= 0) return ByteArray(0)
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        var total = 0
        while (total < limit) {
            val read = input.read(buffer, 0, minOf(buffer.size, limit - total))
            if (read < 0) break
            output.write(buffer, 0, read)
            total += read
        }
        return output.toByteArray()
    }

    private class Probe(
        val code: Int,
        val url: String,
        val contentLength: Long,
        val kind: SniffedKind,
        val body: ByteArray
    ) {
        fun text(): String = body.toString(Charsets.UTF_8)
    }

    private sealed interface Prepare {
        data class Ready(val format: StreamFormat, val mediaUrl: String, val streamKeys: List<String>) : Prepare
        data class Failed(val kind: DownloadFailureKind, val message: String) : Prepare
    }

    companion object {
        private const val QUALITY_KEY = "downloads.preferredQuality.v1"
        private const val WIFI_ONLY_KEY = "downloads.wifiOnly.v1"
        /** Maximum downloads transferring at once; extras wait as QUEUED. */
        private const val MAX_CONCURRENT = 2
        /** Network drops tolerated in a row without progress in between. */
        private const val MAX_NETWORK_RETRIES = 5
        private const val MIN_FREE_BYTES = 60L * 1024 * 1024
        private const val MANIFEST_LIMIT = 4 * 1024 * 1024
        const val CHANNEL_ID = "lobby.downloads"
        const val NOTIFICATION_ID = 7101
    }
}

class DownloadService : Service() {
    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val app = application as? com.bayonetbarontech.lobby.LobbyApp
        app?.downloads?.attach(this)
        return START_NOT_STICKY
    }

    /** Android 15+: the dataSync time limit was reached. Pause the downloads and stop within the grace period. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        (application as? com.bayonetbarontech.lobby.LobbyApp)?.downloads?.onForegroundTimeout()
        stopSelf()
    }

    override fun onDestroy() {
        (application as? com.bayonetbarontech.lobby.LobbyApp)?.downloads?.detach(this)
        super.onDestroy()
    }

    fun showForeground(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(HlsDownloadManager.NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(HlsDownloadManager.NOTIFICATION_ID, notification)
        }
    }
}
