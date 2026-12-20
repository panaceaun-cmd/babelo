package com.babelo.app

import android.content.ComponentName
import android.content.Context
import android.media.AudioManager
import android.media.session.MediaController
import android.view.KeyEvent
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

        /** Any active player (playing first, else the most recent one). Null without Notification access. */
        fun session(ctx: Context): MediaController? = OwnPlayerActivity.controller(ctx) ?: runCatching {
            val l = ctx.getSystemService(MediaSessionManager::class.java)
                .getActiveSessions(ComponentName(ctx, MediaBridge::class.java))
            l.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING } ?: l.firstOrNull()
        }.getOrNull()

        private fun key(ctx: Context, code: Int) {
            val am = ctx.getSystemService(AudioManager::class.java)
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
        }
        /** Works even without Notification access (falls back to media keys). */
        fun play(ctx: Context, c: MediaController?) { if (c != null) c.transportControls.play() else key(ctx, KeyEvent.KEYCODE_MEDIA_PLAY) }
        fun pause(ctx: Context, c: MediaController?) { if (c != null) c.transportControls.pause() else key(ctx, KeyEvent.KEYCODE_MEDIA_PAUSE) }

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
