package com.bayonetbarontech.lobby.media

import android.app.Application
import android.content.Intent
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import com.bayonetbarontech.lobby.device.isFireTv

/**
 * Decides what Android's "now playing" shows: an offline download while its player is open, otherwise
 * whatever the WebView is playing. Owns the web player; the [PlaybackService] owns the media session.
 * Off on Fire TV.
 */
@OptIn(UnstableApi::class)
class NowPlaying(private val app: Application) {
    val enabled: Boolean = !app.isFireTv()
    val webPlayer = WebMediaPlayer()
    private var offline: Player? = null
    private var service: PlaybackService? = null

    val activePlayer: Player get() = offline ?: webPlayer

    init {
        webPlayer.onChanged = { onWebChanged() }
    }

    /** A report from the page script (any frame). */
    fun onWebReport(payload: String) {
        if (!enabled) return
        webPlayer.onReport(payload)
    }

    /** The main frame started loading a new page. */
    fun onPageStarted() {
        webPlayer.reset()
    }

    fun useOffline(player: Player) {
        if (!enabled) return
        offline = player
        service?.usePlayer(player)
        ensureService()
    }

    /** Call before releasing the offline player. */
    fun releaseOffline(player: Player) {
        if (offline !== player) return
        offline = null
        service?.usePlayer(webPlayer)
        stopServiceIfIdle()
    }

    /** Keeps the page's video playing while the app is in the background. */
    fun onAppBackground(background: Boolean) {
        if (!enabled) return
        webPlayer.setKeepVisible(background && offline == null && webPlayer.hasPlayingMedia)
    }

    fun attach(service: PlaybackService) {
        this.service = service
    }

    fun detach(service: PlaybackService) {
        if (this.service === service) this.service = null
    }

    private fun onWebChanged() {
        if (webPlayer.hasPlayingMedia) ensureService() else stopServiceIfIdle()
    }

    private fun ensureService() {
        if (service != null) return
        // Allowed while the app is in the foreground, which is when playback starts.
        runCatching { app.startService(Intent(app, PlaybackService::class.java)) }
    }

    private fun stopServiceIfIdle() {
        if (offline == null && !webPlayer.hasMedia) service?.stopSelf()
    }
}
