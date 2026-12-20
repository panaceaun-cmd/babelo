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
    @Volatile private var seekTarget = -1L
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
            settings.userAgentString = "Mozilla/5.0 (Linux; Android 14; SM-S928B) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"   // without "; wv": YouTube does not refuse the window
            settings.mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            android.webkit.CookieManager.getInstance().setAcceptCookie(true)
            android.webkit.CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(v: WebView, u: String?) {
                    AutoLink.info(this@OwnPlayerActivity, "окно: страница ${u?.take(70)}")
                    if (u == null) return
                    if (u.contains("consent.")) acceptConsent(0)                                    // EU cookie page of Google
                    else if (u.contains("/results?search_query")) pickFirst(0)
                    else if (u.contains("/watch")) checkVideo(0)
                }
                override fun shouldOverrideUrlLoading(v: WebView, r: android.webkit.WebResourceRequest): Boolean {
                    val s = r.url.scheme ?: ""
                    if (s == "http" || s == "https") return false
                    AutoLink.info(this@OwnPlayerActivity, "окно: заблокирован переход $s:// (YouTube просит открыть своё приложение)")
                    return true                                                                   // stay in our window, do not leave for the YouTube app
                }
                override fun onReceivedError(v: WebView, r: android.webkit.WebResourceRequest, e: android.webkit.WebResourceError) {
                    if (r.isForMainFrame) AutoLink.info(this@OwnPlayerActivity, "окно: ошибка ${e.errorCode} ${e.description}")
                }
            }; webChromeClient = WebChromeClient()
        }
        setContentView(FrameLayout(this).apply { addView(web, ViewGroup.LayoutParams(-1, -1)) })
        val s = MediaSession(this, "SuperTranslationPlayer")
        s.setCallback(object : MediaSession.Callback() {
            override fun onPlay() { wantPlay = true; js("var v=document.querySelector('video');if(v)v.play();") }
            override fun onPause() { wantPlay = false; js("var v=document.querySelector('video');if(v)v.pause();") }
            override fun onSetPlaybackSpeed(speed: Float) { rate = speed.coerceIn(0.5f, 2.5f); js("var v=document.querySelector('video');if(v){v.playbackRate=$rate;}") }
            override fun onSeekTo(pos: Long) { seekTarget = pos; js("var v=document.querySelector('video');if(v)v.currentTime=${pos / 1000.0};") }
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
        AutoLink.closeOriginal(this)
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

    private fun acceptConsent(n: Int) {
        if (n > 8 || isFinishing) return
        js("var b=[].slice.call(document.querySelectorAll('button,[role=button]')).filter(function(x){return /accept all|aceptar todo|принять все|alle akzeptieren|tout accepter/i.test(x.innerText||x.getAttribute('aria-label')||'')})[0]; if(b){b.click();return 'ok'} return ''") { r ->
            AutoLink.info(this, "окно: согласие cookies " + (if (r.contains("ok")) "принято" else "кнопка не найдена"))
            if (!r.contains("ok")) web.postDelayed({ acceptConsent(n + 1) }, 600)
        }
    }

    /** If no video appears on the watch page, say why in the diagnostics. */
    private fun checkVideo(n: Int) {
        if (n > 12 || isFinishing) return
        js("var v=document.querySelector('video'); return v?('v:'+v.readyState+':'+v.videoWidth+'x'+v.videoHeight+':'+v.paused):''") { r ->
            if (r.length < 4) web.postDelayed({ checkVideo(n + 1) }, 1000)
            else if (n == 0 || n % 4 == 3) AutoLink.info(this, "окно: video $r")
        }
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
