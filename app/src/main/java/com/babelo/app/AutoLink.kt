package com.babelo.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast

/**
 * "No links": takes the address of the video that is open in front of you by itself (accessibility service):
 * a browser - reads its address bar; the YouTube app - presses Share -> Copy link. Then the video opens in our own window.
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
        info(ctx, "старт: служба=${GestureService.instance != null}")
        // 1) the player of the phone often tells which video it plays (address / id in the metadata of its media session)
        fromSession(ctx)?.let { u -> put(ctx, u); info(ctx, "ссылка из медиа-сессии: $u"); done(); return }
        val svc = GestureService.instance
        if (svc == null) { done(); return }
        h.postDelayed({ run(ctx, svc, done) }, delayMs)
    }

    private fun put(ctx: Context, u: String) {
        runCatching { ctx.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("url", u)) }
        freshAt = System.currentTimeMillis()
    }

    fun info(ctx: Context, s: String) {
        val p = Cfg.p(ctx)
        p.edit().putString("autolink_info", (p.getString("autolink_info", "") + "\n" + s).takeLast(900)).apply()
    }

    @Volatile private var origCtl: android.media.session.MediaController? = null
    private val CLOSE = listOf("Закрыть", "Close", "Cerrar", "Schließen", "Fermer", "Chiudi")

    /** The original video (its small YouTube window) must not play or disturb: stop it and close the little window. */
    fun closeOriginal(ctx: Context) {
        runCatching { origCtl?.transportControls?.pause(); origCtl?.transportControls?.stop() }
        origCtl = null
        val svc = GestureService.instance ?: return
        var tries = 0
        val t = object : Runnable {
            override fun run() {
                var closed = false
                runCatching {
                    for (w in svc.windows) {
                        val r = w.root ?: continue
                        if (r.packageName?.toString()?.contains("youtube") != true) continue
                        if (clickByText(r, CLOSE)) { closed = true; info(ctx, "маленькое окно YouTube закрыто"); break }
                    }
                }
                if (!closed && ++tries < 6) h.postDelayed(this, 700)
            }
        }
        h.postDelayed(t, 600)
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
        if (GestureService.instance == null)
            Toast.makeText(ctx, "Включите службу «Специальные возможности» (шаг 2) — тогда ссылка берётся сама. Пока вставьте ссылку.", Toast.LENGTH_LONG).show()
        lastPkg = ""
        prefetch(ctx, 1100) {
            if (fresh()) OwnPlayerActivity.open(ctx, null, true)
            else if (linkless(lastPkg)) Toggle.startLive(ctx)               // TikTok и т. п.: ссылки нет — не просим её, а переводим по звуку
            else OwnPlayerActivity.open(ctx, null, false)
        }
    }

    private fun walk(n: AccessibilityNodeInfo?, depth: Int = 0, f: (AccessibilityNodeInfo) -> Unit) {
        if (n == null || depth > 25) return
        f(n)
        for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1, f)
    }

    private fun addressBar(root: AccessibilityNodeInfo): String? {
        var found: String? = null
        walk(root) { n ->
            if (found != null) return@walk
            val id = n.viewIdResourceName ?: ""
            val t = n.text?.toString() ?: ""
            if (t.isNotEmpty() && (id.contains("url") || id.contains("location") || id.contains("address") || id.contains("omnibox")) && URLS.containsMatchIn(t))
                found = (if (t.startsWith("http")) t else "https://$t")
        }
        return found
    }

    private fun clickByText(root: AccessibilityNodeInfo?, words: List<String>): Boolean {
        if (root == null) return false
        for (w in words) {
            for (n in root.findAccessibilityNodeInfosByText(w)) {
                val label = (n.text ?: n.contentDescription)?.toString() ?: continue
                if (!label.contains(w, true) || label.length > w.length + 25) continue
                var c: AccessibilityNodeInfo? = n; var k = 0
                while (c != null && !c.isClickable && k++ < 5) c = c.parent
                if (c != null && c.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            }
        }
        return false
    }

    private fun run(ctx: Context, svc: GestureService, done: () -> Unit) {
        val root = svc.rootInActiveWindow
        val pkg = root?.packageName?.toString() ?: ""
        lastPkg = pkg
        info(ctx, "окно: ${if (root == null) "недоступно (служба не читает экран — выключите и включите её)" else pkg}")
        val cm = ctx.getSystemService(ClipboardManager::class.java)
        root?.let { r -> addressBar(r)?.let { u ->                                              // browser: the address is on screen
            runCatching { cm.setPrimaryClip(ClipData.newPlainText("url", u)) }; freshAt = System.currentTimeMillis(); done(); return } }
        if (!pkg.contains("youtube")) { info(ctx, "адресная строка не найдена, это не YouTube"); done(); return }
        runCatching { cm.setPrimaryClip(ClipData.newPlainText("wait", "babelo-wait")) }         // an old link must not be taken for the new one
        if (!clickByText(root, SHARE)) { info(ctx, "кнопка «Поделиться» не найдена"); done(); return }
        info(ctx, "нажато «Поделиться»")
        var tries = 0
        val poll = object : Runnable {
            override fun run() {
                if (clickByText(svc.rootInActiveWindow, COPY)) { info(ctx, "нажато «Копировать ссылку»"); freshAt = System.currentTimeMillis(); h.postDelayed({ done() }, 700); return }
                if (++tries < 10) h.postDelayed(this, 350) else { info(ctx, "«Копировать ссылку» не найдено (${svc.rootInActiveWindow?.packageName})"); done() }
            }
        }
        h.postDelayed(poll, 800)
    }
}
