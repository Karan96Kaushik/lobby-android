package com.bayonetbarontech.lobby.media

import android.app.PendingIntent
import android.content.Intent
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.bayonetbarontech.lobby.LobbyApp
import com.bayonetbarontech.lobby.MainActivity

/**
 * Hosts the media session. Media3 posts the media notification and keeps the service in the foreground
 * (type mediaPlayback) while something is playing, which is what keeps background playback alive.
 */
@OptIn(UnstableApi::class)
class PlaybackService : MediaSessionService() {
    private var session: MediaSession? = null
    private val nowPlaying: NowPlaying get() = (application as LobbyApp).nowPlaying

    override fun onCreate() {
        super.onCreate()
        val open = PendingIntent.getActivity(
            this,
            1,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val created = MediaSession.Builder(this, nowPlaying.activePlayer)
            .setSessionActivity(open)
            .build()
        session = created
        addSession(created)
        nowPlaying.attach(this)
    }

    fun usePlayer(player: Player) {
        val current = session ?: return
        if (current.player !== player) current.player = player
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    /** Swiping the app away closes the WebView and the offline player, so stop with them. */
    override fun onTaskRemoved(rootIntent: Intent?) {
        session?.player?.pause()
        stopSelf()
    }

    override fun onDestroy() {
        nowPlaying.detach(this)
        session?.release()
        session = null
        super.onDestroy()
    }
}
