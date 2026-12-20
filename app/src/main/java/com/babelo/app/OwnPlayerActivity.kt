package com.babelo.app

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.ViewGroup
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.Toast

/**
 * Own video window (same idea as the built-in browser on Windows): the page is opened here, so the program
 * fully controls the video (pause / seek / play) through its own MediaSession and continuous translation works
 * for any site and any app (YouTube Shorts, etc.). Opens from "Share → Super Translation Panacea",
 * from a link in the clipboard, or from the pasted link.
 */
class OwnPlayerActivity : Activity() {
    companion object {
        @Volatile var session: MediaSession? = null
        fun controller(ctx: Context): MediaController? = session?.let { runCatching { MediaController(ctx, it.sessionToken) }.getOrNull() }
        fun isActive() = session != null
        val URL_RE = Regex("""https?://[^\s<>"']+""")
        fun firstUrl(t: String?): String? = t?.let { URL_RE.find(it)?.value?.trimEnd('.', ',', ')') }

        /** youtu.be/ID and youtube.com/... become the mobile page, which plays inside a WebView. */
        fun normalize(u: String): String {
            val uri = Uri.parse(u); val host = uri.host ?: return u
            return when {
                host == "youtu.be" -> "https://m.youtube.com/watch?v=" + (uri.lastPathSegment ?: "")
                host.endsWith("youtube.com") && host != "m.youtube.com" -> u.replaceFirst(host, "m.youtube.com")
                else -> u
            }
        }
        fun open(c: Context, url: String? = null, fresh: Boolean = false) =
            c.startActivity(Intent(c, OwnPlayerActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).apply { if (url != null) putExtra("url", url); putExtra("fresh", fresh) })
    }

    private lateinit var web: WebView
    private val h = Handler(Looper.getMainLooper())
    private var autoStarted = false
    private var askedFocus = false
    private var loaded = false
    private var wantPlay = true
    private var rate = 1f

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        window.statusBarColor = Color.BLACK
        web = WebView(this).apply {
            setBackgroundColor(Color.BLACK)
            settings.javaScriptEnabled = true; settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(v: WebView, u: String?) { if (u != null && u.contains("/results?search_query")) pickFirst(0) }
            }; webChromeClient = WebChromeClient()
        }
        setContentView(FrameLayout(this).apply { addView(web, ViewGroup.LayoutParams(-1, -1)) })
        val s = MediaSession(this, "SuperTranslationPlayer")
        s.setCallback(object : MediaSession.Callback() {
            override fun onPlay() { wantPlay = true; js("var v=document.querySelector('video');if(v)v.play();") }
            override fun onPause() { wantPlay = false; js("var v=document.querySelector('video');if(v)v.pause();") }
            override fun onSetPlaybackSpeed(speed: Float) { rate = speed.coerceIn(0.5f, 2.5f); js("var v=document.querySelector('video');if(v){v.playbackRate=$rate;}") }
            override fun onSeekTo(pos: Long) { js("var v=document.querySelector('video');if(v)v.currentTime=${pos / 1000.0};") }
        })
        s.isActive = true; session = s
        setState(PlaybackState.STATE_PAUSED, 0L)
        handleIntent(intent)
        h.post(poll)
    }

    override fun onNewIntent(i: Intent) { super.onNewIntent(i); setIntent(i); handleIntent(i) }

    private fun handleIntent(i: Intent?) {
        val u = firstUrl(i?.getStringExtra("url")) ?: firstUrl(i?.getStringExtra(Intent.EXTRA_TEXT)) ?: i?.dataString
        if (u != null) load(u)
    }

    private fun load(u: String) {
        loaded = true; autoStarted = false; AutoLink.freshAt = 0L
        Toast.makeText(this, "Открываю видео в окне программы…", Toast.LENGTH_SHORT).show()
        web.loadUrl(normalize(u))
    }

    /** Foreground window may read the clipboard: a copied link opens at once, otherwise ask for it. */
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || askedFocus || loaded) return
        askedFocus = true
        val cm = getSystemService(ClipboardManager::class.java)
        val u = firstUrl(cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString())
        if (u != null && intent.getBooleanExtra("fresh", false)) { load(u); return }          // the link was taken a moment ago by itself
        val et = EditText(this).apply { hint = "https://…"; setSingleLine(true); if (u != null) setText(u) }
        AlertDialog.Builder(this).setTitle("Ссылка на видео")
            .setMessage("В YouTube: Поделиться → Копировать ссылку, потом вернитесь сюда — или выберите «Поделиться → Super Translation Panacea». Можно вставить ссылку здесь.")
            .setView(et).setPositiveButton("Открыть") { _, _ -> firstUrl(et.text.toString())?.let { load(it) } ?: finish() }
            .setNegativeButton("Отмена") { _, _ -> finish() }.setOnCancelListener { finish() }.show()
    }

    /** The link was found by title: open the first search result (the video itself). */
    private fun pickFirst(n: Int) {
        if (n > 20 || isFinishing) return
        js("var a=document.querySelector('a[href*=\"/watch?v=\"]'); if(a){location.href=a.href;return 'ok'} return ''") { r ->
            if (!r.contains("ok")) web.postDelayed({ pickFirst(n + 1) }, 500)
        }
    }

    private fun js(code: String, cb: ((String) -> Unit)? = null) {
        runCatching { web.evaluateJavascript("(function(){$code})()") { r -> cb?.invoke(r ?: "") } }
    }

    private fun setState(st: Int, pos: Long) {
        session?.setPlaybackState(PlaybackState.Builder()
            .setActions(PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_SEEK_TO)
            .setState(st, pos, if (st == PlaybackState.STATE_PLAYING) rate else 0f, SystemClock.elapsedRealtime()).build())
    }

    private val poll = object : Runnable {
        override fun run() {
            if (loaded) js("var v=document.querySelector('video');return v?(v.currentTime+','+(v.paused?0:1)+','+v.readyState):''") { r ->
                val p = r.trim('"').split(',')
                if (p.size == 3) {
                    val pos = ((p[0].toDoubleOrNull() ?: 0.0) * 1000).toLong()
                    val playing = p[1] == "1"; val ready = (p[2].toIntOrNull() ?: 0) >= 2
                    setState(if (playing) PlaybackState.STATE_PLAYING else if (!ready) PlaybackState.STATE_BUFFERING else PlaybackState.STATE_PAUSED, pos)
                    if (ready && !autoStarted) {                            // the video is up: start continuous translation by itself
                        autoStarted = true
                        if (!playing) js("document.querySelector('video').play();")
                        if (TranslateService.running) {                        // started earlier without a controllable player: restart on ours
                            Toggle.stopNow(this@OwnPlayerActivity)
                            h.postDelayed({ Toggle.begin(this@OwnPlayerActivity, true) }, 1500)
                        } else Toggle.begin(this@OwnPlayerActivity, true)
                    }
                }
            }
            h.postDelayed(this, 300)
        }
    }

    override fun onDestroy() {
        h.removeCallbacksAndMessages(null)
        if (TranslateService.running) Toggle.stopNow(this)
        session?.release(); session = null
        runCatching { web.destroy() }
        super.onDestroy()
    }
}
