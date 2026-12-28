package com.babelo.app.st

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import com.babelo.app.sv.OcrItem
import com.googlecode.tesseract.android.TessBaseAPI

/** Распознавание текста Tesseract: общий код для панели на экране и для режима «Фото». */
object StOcr {
    class Seg(var l: Int, var t: Int, var r: Int, var b: Int, val sb: StringBuilder, var confSum: Float, var chars: Int)

    /** Сколько em занимает рамка строки: по буквам внутри (с выносными элементами сверху/снизу или без). */
    private fun emFor(text: String, h: Int): Float {
        if (text.any { Character.UnicodeBlock.of(it).let { b -> b == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS || b == Character.UnicodeBlock.HIRAGANA ||
                b == Character.UnicodeBlock.KATAKANA || b == Character.UnicodeBlock.HANGUL_SYLLABLES } }) return h / 1.0f
        val asc = text.any { it.isUpperCase() || it.isDigit() || it in "bdfhklt" || it in "бдфйЙ" }
        val desc = text.any { it in "gjpqy,;()Q" || it in "руцщдф" }
        val f = when { asc && desc -> 0.96f; asc -> 0.76f; desc -> 0.73f; else -> 0.54f }
        return h / f
    }

    /** Цвета: фон - самый частый цвет внутри рамки, текст - средний цвет самых отличающихся от фона точек. */
    private fun estimateColors(bmp: Bitmap, r: Rect): Pair<Int, Int> {
        try {
            val x0 = r.left.coerceIn(0, bmp.width - 1); val y0 = r.top.coerceIn(0, bmp.height - 1)
            val x1 = r.right.coerceIn(x0 + 1, bmp.width); val y1 = r.bottom.coerceIn(y0 + 1, bmp.height)
            val stepX = maxOf(1, (x1 - x0) / 48); val stepY = maxOf(1, (y1 - y0) / 14)
            val px = ArrayList<Int>()
            var y = y0
            while (y < y1) { var x = x0; while (x < x1) { px.add(bmp.getPixel(x, y)); x += stepX }; y += stepY }
            if (px.isEmpty()) return Pair(Color.WHITE, Color.BLACK)
            val cnt = HashMap<Int, Int>()
            for (p in px) { val k = ((Color.red(p) shr 4) shl 8) or ((Color.green(p) shr 4) shl 4) or (Color.blue(p) shr 4); cnt[k] = (cnt[k] ?: 0) + 1 }
            val mode = cnt.maxByOrNull { it.value }!!.key
            var br = 0; var bg = 0; var bb = 0; var bn = 0
            for (p in px) { val k = ((Color.red(p) shr 4) shl 8) or ((Color.green(p) shr 4) shl 4) or (Color.blue(p) shr 4)
                if (k == mode) { br += Color.red(p); bg += Color.green(p); bb += Color.blue(p); bn++ } }
            val bgc = Color.rgb(br / bn, bg / bn, bb / bn)
            var fr = 0; var fg = 0; var fb = 0; var fn = 0
            for (p in px) {
                val d = Math.abs(Color.red(p) - Color.red(bgc)) + Math.abs(Color.green(p) - Color.green(bgc)) + Math.abs(Color.blue(p) - Color.blue(bgc))
                if (d > 200) { fr += Color.red(p); fg += Color.green(p); fb += Color.blue(p); fn++ }
            }
            fun lum(c: Int) = 0.299 * Color.red(c) + 0.587 * Color.green(c) + 0.114 * Color.blue(c)
            var fgc = if (fn >= 2) Color.rgb(fr / fn, fg / fn, fb / fn) else (if (lum(bgc) > 140) Color.BLACK else Color.WHITE)
            if (Math.abs(lum(fgc) - lum(bgc)) < 70) fgc = if (lum(bgc) > 140) Color.BLACK else Color.WHITE
            return Pair(bgc, fgc)
        } catch (e: Exception) { return Pair(Color.WHITE, Color.BLACK) }
    }

    /** Один проход распознавания по картинке bmp (k - во сколько раз она увеличена относительно экрана); цвета берутся с настоящего кадра src. */
    fun ocrPass(api: TessBaseAPI, bmp: Bitmap, k: Float, src: Bitmap, minWord: Float = 30f, minSeg: Float = 40f): List<OcrItem> {
        api.setImage(bmp)
        api.getUTF8Text()
        val out = ArrayList<OcrItem>()
        val it = api.resultIterator ?: return out
        var seg: Seg? = null
        fun flush() {
            val g = seg ?: return
            seg = null
            val text = g.sb.toString().trim()
            val rect = Rect((g.l / k).toInt(), (g.t / k).toInt(), Math.ceil((g.r / k).toDouble()).toInt(), Math.ceil((g.b / k).toDouble()).toInt())
            val conf = if (g.chars > 0) g.confSum / g.chars else 0f
            if (text.length >= 2 && text.any { c -> c.isLetter() } && rect.width() > 8 && rect.height() > 6 && conf >= minSeg) {
                val (bg, fg) = estimateColors(src, rect)
                out.add(OcrItem(rect, text, null, bg, fg, emFor(text, rect.height()), conf))
            }
        }
        try {
            it.begin()
            do {
                val w = (it.getUTF8Text(TessBaseAPI.PageIteratorLevel.RIL_WORD) ?: "").trim()
                val r = it.getBoundingRect(TessBaseAPI.PageIteratorLevel.RIL_WORD)
                val conf = it.confidence(TessBaseAPI.PageIteratorLevel.RIL_WORD)
                if (w.isEmpty() || r == null || conf < minWord || r.height() < 5) continue
                val g = seg
                if (g != null) {
                    val gh = g.b - g.t; val rh = r.height()
                    val ov = minOf(g.b, r.bottom) - maxOf(g.t, r.top)
                    val h = maxOf(gh, rh)
                    // то же слово-строка: по высоте совпадает, идёт правее и промежуток обычный (больше - это другой столбец таблицы)
                    if (ov >= 0.5f * minOf(gh, rh) && r.left >= g.r - h * 0.3f && r.left - g.r <= h * 1.0f) {
                        g.sb.append(' ').append(w)
                        g.l = minOf(g.l, r.left); g.t = minOf(g.t, r.top); g.r = maxOf(g.r, r.right); g.b = maxOf(g.b, r.bottom)
                        g.confSum += conf * w.length; g.chars += w.length
                        continue
                    }
                    flush()
                }
                seg = Seg(r.left, r.top, r.right, r.bottom, StringBuilder(w), conf * w.length, w.length)
            } while (it.next(TessBaseAPI.PageIteratorLevel.RIL_WORD))
            flush()
        } finally { it.delete() }
        return out
    }

    /** Объединяет два прохода: строки второго добавляются, если не совпадают с найденными, или заменяют их при заметно большей уверенности. */
    fun mergePasses(a: List<OcrItem>, b: List<OcrItem>): List<OcrItem> {
        val res = ArrayList(a)
        for (n in b) {
            val area = (n.rect.width() * n.rect.height()).toFloat().coerceAtLeast(1f)
            val hits = res.filter { o -> Rect.intersects(o.rect, n.rect) &&
                (maxOf(0, minOf(o.rect.right, n.rect.right) - maxOf(o.rect.left, n.rect.left)) * maxOf(0, minOf(o.rect.bottom, n.rect.bottom) - maxOf(o.rect.top, n.rect.top))) / area > 0.4f }
            if (hits.isEmpty()) res.add(n)
            else if (n.conf > (hits.maxOf { it.conf }) + 10f && n.text.length >= hits.sumOf { it.text.length } * 0.8) { res.removeAll(hits.toSet()); res.add(n) }
        }
        return res
    }

}
