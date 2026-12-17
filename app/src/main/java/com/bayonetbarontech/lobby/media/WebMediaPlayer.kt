package com.bayonetbarontech.lobby.media

import android.net.Uri
import android.os.Looper
import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.util.UnstableApi
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import org.json.JSONObject
import java.util.Locale

/**
 * A Media3 [Player] that mirrors the video playing inside the WebView, so the media session (notification,
 * lock screen, headset and Bluetooth buttons) can show and control it.
 *
 * The page script reports each frame's active media element through `LobbyBridge.postMedia`; commands go
 * back as `window.__lobbyMedia(cmd, value)` in the main frame, which forwards them to iframes.
 */
@OptIn(UnstableApi::class)
class WebMediaPlayer : SimpleBasePlayer(Looper.getMainLooper()) {
    private data class FrameReport(
        val frameId: String,
        val playing: Boolean,
        val ended: Boolean,
        val buffering: Boolean,
        val positionMs: Long,
        /** C.TIME_UNSET when unknown or live. */
        val durationMs: Long,
        val rate: Float,
        val title: String,
        val artist: String,
        val album: String,
        val artworkUrl: String,
        val pageTitle: String,
        val isMainFrame: Boolean,
        /** elapsedRealtime when the report arrived; positions are extrapolated from it. */
        val at: Long
    )

    private val frames = LinkedHashMap<String, FrameReport>()
    /** Optimistic play/pause state after a command, until the page confirms it. */
    private var pendingPlay: Boolean? = null

    /** Runs JavaScript in the main frame of the WebView, or does nothing when there is none. */
    var commandSink: ((String) -> Unit)? = null
    /** Page title and site name, used when the page sets no media metadata. */
    var fallbackMetadata: () -> Pair<String, String> = { "" to "" }
    /** Called after every change, so [NowPlaying] can start or stop the playback service. */
    var onChanged: (() -> Unit)? = null

    val hasMedia: Boolean get() = frames.isNotEmpty()
    val hasPlayingMedia: Boolean get() = (pendingPlay ?: current()?.playing) == true

    /** The frame with the most recent playing media, else the most recently reported one. */
    private fun current(): FrameReport? =
        frames.values.filter { it.playing }.maxByOrNull { it.at } ?: frames.values.maxByOrNull { it.at }

    fun onReport(payload: String) {
        val json = runCatching { JSONObject(payload) }.getOrNull() ?: return
        val id = json.optString("frameId")
        if (id.isEmpty()) return
        if (json.optBoolean("gone")) {
            frames.remove(id)
        } else {
            val duration = json.optDouble("duration", -1.0)
            frames[id] = FrameReport(
                frameId = id,
                playing = json.optBoolean("playing"),
                ended = json.optBoolean("ended"),
                buffering = json.optBoolean("buffering"),
                positionMs = (json.optDouble("position", 0.0) * 1000).toLong().coerceAtLeast(0),
                durationMs = if (duration > 0 && duration.isFinite()) (duration * 1000).toLong() else C.TIME_UNSET,
                rate = json.optDouble("rate", 1.0).toFloat().takeIf { it > 0f } ?: 1f,
                title = json.optString("title").trim(),
                artist = json.optString("artist").trim(),
                album = json.optString("album").trim(),
                artworkUrl = json.optString("artwork").trim(),
                pageTitle = json.optString("pageTitle").trim(),
                isMainFrame = json.optBoolean("isMainFrame"),
                at = SystemClock.elapsedRealtime()
            )
        }
        pendingPlay = null
        invalidateState()
        onChanged?.invoke()
    }

    /** The main frame navigated: every reported frame is gone. */
    fun reset() {
        if (frames.isEmpty() && pendingPlay == null) return
        frames.clear()
        pendingPlay = null
        invalidateState()
        onChanged?.invoke()
    }

    /** While the app is in the background, tell pages they are still visible so players don't pause themselves. */
    fun setKeepVisible(keep: Boolean) {
        send("keepvisible", if (keep) 1.0 else 0.0)
    }

    override fun getState(): State {
        val report = current()
        val commands = Player.Commands.Builder()
            .addAll(
                Player.COMMAND_PLAY_PAUSE,
                Player.COMMAND_STOP,
                Player.COMMAND_GET_CURRENT_MEDIA_ITEM,
                Player.COMMAND_GET_METADATA,
                Player.COMMAND_GET_TIMELINE
            )
        if (report == null) {
            return State.Builder()
                .setAvailableCommands(commands.build())
                .setPlaybackState(Player.STATE_IDLE)
                .setPlaylist(emptyList())
                .build()
        }
        val seekable = report.durationMs != C.TIME_UNSET
        if (seekable) {
            commands.addAll(
                Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
                Player.COMMAND_SEEK_BACK,
                Player.COMMAND_SEEK_FORWARD
            )
        }
        val playing = pendingPlay ?: report.playing
        val (fallbackTitle, siteName) = fallbackMetadata()
        val title = report.title.ifEmpty {
            if (report.isMainFrame) report.pageTitle.ifEmpty { fallbackTitle } else fallbackTitle.ifEmpty { report.pageTitle }
        }
        val metadata = MediaMetadata.Builder()
            .setTitle(title.ifEmpty { siteName })
            .setArtist(report.artist.ifEmpty { siteName })
            .apply {
                if (report.album.isNotEmpty()) setAlbumTitle(report.album)
                if (report.artworkUrl.startsWith("https://") || report.artworkUrl.startsWith("http://")) {
                    setArtworkUri(Uri.parse(report.artworkUrl))
                }
            }
            .build()
        val uid = "${report.frameId}|$title"
        val item = MediaItemData.Builder(uid)
            .setMediaItem(MediaItem.Builder().setMediaId(uid).setMediaMetadata(metadata).build())
            .setMediaMetadata(metadata)
            .setDurationUs(if (seekable) report.durationMs * 1000 else C.TIME_UNSET)
            .setIsSeekable(seekable)
            .setIsDynamic(!seekable)
            .build()
        val elapsed = if (report.playing && !report.buffering) {
            ((SystemClock.elapsedRealtime() - report.at) * report.rate).toLong()
        } else {
            0L
        }
        var position = report.positionMs + elapsed
        if (seekable) position = position.coerceAtMost(report.durationMs)
        val advancing = playing && !report.buffering && !report.ended
        return State.Builder()
            .setAvailableCommands(commands.build())
            .setPlayWhenReady(playing, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            .setPlaybackState(
                when {
                    report.ended -> Player.STATE_ENDED
                    report.buffering -> Player.STATE_BUFFERING
                    else -> Player.STATE_READY
                }
            )
            .setPlaylist(listOf(item))
            .setCurrentMediaItemIndex(0)
            .setContentPositionMs(PositionSupplier.getExtrapolating(position, if (advancing) report.rate else 0f))
            .setPlaybackParameters(PlaybackParameters(report.rate))
            .setSeekBackIncrementMs(SEEK_INCREMENT_MS)
            .setSeekForwardIncrementMs(SEEK_INCREMENT_MS)
            .build()
    }

    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
        pendingPlay = playWhenReady
        send(if (playWhenReady) "play" else "pause", 0.0)
        onChanged?.invoke()
        return Futures.immediateVoidFuture()
    }

    override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int): ListenableFuture<*> {
        if (positionMs == C.TIME_UNSET) return Futures.immediateVoidFuture()
        val target = positionMs.coerceAtLeast(0)
        current()?.let { report ->
            frames[report.frameId] = report.copy(positionMs = target, ended = false, at = SystemClock.elapsedRealtime())
        }
        send("seekto", target / 1000.0)
        return Futures.immediateVoidFuture()
    }

    override fun handleStop(): ListenableFuture<*> {
        pendingPlay = false
        send("pause", 0.0)
        onChanged?.invoke()
        return Futures.immediateVoidFuture()
    }

    override fun handleRelease(): ListenableFuture<*> = Futures.immediateVoidFuture()

    private fun send(command: String, value: Double) {
        val number = String.format(Locale.US, "%.3f", value)
        commandSink?.invoke("window.__lobbyMedia&&window.__lobbyMedia('$command',$number)")
    }

    private companion object {
        const val SEEK_INCREMENT_MS = 10_000L
    }
}
