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

    fun start(ctx: Context) {
        val svc = GestureService.instance
        if (svc == null) {
            Toast.makeText(ctx, "Включите службу «Специальные возможности» (шаг 2) — тогда ссылка берётся сама. Пока вставьте ссылку.", Toast.LENGTH_LONG).show()
            OwnPlayerActivity.open(ctx); return
        }
        h.postDelayed({ run(ctx, svc) }, 700)                      // the menu has folded away, the video app is in front again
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

    private fun run(ctx: Context, svc: GestureService) {
        val root = svc.rootInActiveWindow
        val pkg = root?.packageName?.toString() ?: ""
        root?.let { r -> addressBar(r)?.let { OwnPlayerActivity.open(ctx, it); return } }       // browser: the address is on screen
        val cm = ctx.getSystemService(ClipboardManager::class.java)
        runCatching { cm.setPrimaryClip(ClipData.newPlainText("wait", "babelo-wait")) }         // an old link must not be taken for the new one
        if (!pkg.contains("youtube") || !clickByText(root, SHARE)) { OwnPlayerActivity.open(ctx); return }
        var tries = 0
        val poll = object : Runnable {
            override fun run() {
                if (clickByText(svc.rootInActiveWindow, COPY)) { h.postDelayed({ OwnPlayerActivity.open(ctx) }, 700); return }
                if (++tries < 10) h.postDelayed(this, 350) else OwnPlayerActivity.open(ctx)
            }
        }
        h.postDelayed(poll, 800)
    }
}
