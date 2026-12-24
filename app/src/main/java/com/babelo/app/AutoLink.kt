package com.babelo.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast

/**
 * "No links": takes the address of the video from the media session of the phone; when there is none, the video is translated live by its sound.
 */
object AutoLink {
    private val h = Handler(Looper.getMainLooper())
    private val SHARE = listOf("Поделиться", "Share", "Compartir", "Teilen", "Partager", "Condividi")
    private val COPY = listOf("Копировать ссылку", "Скопировать ссылку", "Copy link", "Copiar enlace", "Copiar vínculo", "Link kopieren",
        "Copier le lien", "Copia link", "Копировать", "Copy", "Copiar")
    private val URLS = Regex("""(?:https?://)?[\w-]+(?:\.[\w-]+)+/[^\s]{4,}""")

    @Volatile var freshAt = 0L
    @Volatile var lastPkg = ""
    private val BROWSERS = listOf("chrome", "firefox", "browser", "edge", "opera", "brave", "duckduckgo", "vivaldi")
    /** Приложение без ссылки на видео (не YouTube и не браузер): его видео переводится «вживую». */
    private fun linkless(pkg: String) = pkg.isNotBlank() && !pkg.contains("youtube") && BROWSERS.none { pkg.contains(it) } && !pkg.contains("babelo")
    fun fresh() = System.currentTimeMillis() - freshAt < 5 * 60_000

    /** Grab the link of the video that is in front RIGHT NOW (call it while the video app is still on screen), then done(). */
    fun prefetch(ctx: Context, delayMs: Long = 350, done: () -> Unit) {
        freshAt = 0L                                                    // ссылка от прежнего видео не должна подставляться к новому
        info(ctx, "старт")
        // 1) the player of the phone often tells which video it plays (address / id in the metadata of its media session)
        fromSession(ctx)?.let { u -> put(ctx, u); info(ctx, "ссылка из медиа-сессии: $u"); done(); return }
        done()                                                          // the address is not on the media session: the caller translates by sound
    }

    private fun put(ctx: Context, u: String) {
        runCatching { ctx.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("url", u)) }
        freshAt = System.currentTimeMillis()
    }

    fun info(ctx: Context, s: String) {
        val p = Cfg.p(ctx)
        p.edit().putString("autolink_info", (p.getString("autolink_info", "") + "\n" + java.text.SimpleDateFormat("HH:mm:ss").format(java.util.Date()) + " " + s).takeLast(2800)).apply()
    }

    @Volatile private var origCtl: android.media.session.MediaController? = null
    private val CLOSE = listOf("Закрыть", "Close", "Cerrar", "Schließen", "Fermer", "Chiudi")

    /** The original video (its small YouTube window) must not play or disturb: stop it and close the little window. */
    fun closeOriginal(ctx: Context) {
        runCatching { origCtl?.transportControls?.pause(); origCtl?.transportControls?.stop() }
        origCtl = null
    }

    private val ID = Regex("""^[A-Za-z0-9_-]{11}$""")
    private fun fromSession(ctx: Context): String? {
        val c = runCatching { MediaBridge.session(ctx) }.getOrNull() ?: return null
        val md = c.metadata ?: return null
        if (c.packageName != ctx.packageName) origCtl = c
        val sb = StringBuilder("метаданные плеера ${c.packageName}:")
        var found: String? = null
        for (k in md.keySet()) {
            val v = runCatching { md.getString(k) }.getOrNull() ?: continue
            sb.append(" ").append(k.substringAfterLast('.')).append("=").append(v.take(60))
            if (found == null) {
                URLS.find(v)?.value?.let { if (it.contains("youtu") || it.startsWith("http")) found = (if (it.startsWith("http")) it else "https://$it") }
                if (found == null && c.packageName?.contains("youtube") == true && ID.matches(v)) found = "https://www.youtube.com/watch?v=$v"
            }
        }
        info(ctx, sb.toString())
        if (found == null && c.packageName?.contains("youtube") == true) {        // no id in the metadata: find this very video by its title and channel
            val title = md.getString(android.media.MediaMetadata.METADATA_KEY_TITLE)
            val ch = md.getString(android.media.MediaMetadata.METADATA_KEY_ARTIST) ?: ""
            if (!title.isNullOrBlank()) found = "https://m.youtube.com/results?search_query=" + java.net.URLEncoder.encode("$title $ch".trim(), "UTF-8")
        }
        return found
    }

    /** Take the link and open the video in our own window. */
    fun start(ctx: Context) {
        lastPkg = ""
        prefetch(ctx, 0) {
            if (fresh()) OwnPlayerActivity.open(ctx, null, true)        // the player told the address of the video
            else Toggle.startLive(ctx)                                  // no address (TikTok, a browser...): translate by the sound of the app
        }
    }
}
