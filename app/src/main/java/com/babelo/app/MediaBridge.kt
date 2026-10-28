package com.babelo.app

import android.content.ComponentName
import android.content.Context
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.SystemClock
import android.service.notification.NotificationListenerService

/** Empty listener: enabling it in settings lets us control the active player (pause / seek / play). */
class MediaBridge : NotificationListenerService() {
    companion object {
        /** Null when notification access is not granted: translation then runs in "dub only" mode (no pause/seek). */
        fun active(ctx: Context): MediaController? = runCatching {
            ctx.getSystemService(MediaSessionManager::class.java)
                .getActiveSessions(ComponentName(ctx, MediaBridge::class.java))
                .firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING }
        }.getOrNull()

        /** Current playback position of the source, extrapolated; null if player has no usable position. */
        fun position(c: MediaController?): Long? {
            val s = c?.playbackState ?: return null
            if (s.position < 0) return null
            return if (s.state == PlaybackState.STATE_PLAYING)
                s.position + ((SystemClock.elapsedRealtime() - s.lastPositionUpdateTime) * s.playbackSpeed).toLong()
            else s.position
        }

        fun canSeek(c: MediaController?) =
            (c?.playbackState?.actions ?: 0L) and PlaybackState.ACTION_SEEK_TO != 0L
    }
}
