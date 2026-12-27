package com.babelo.app.tt

import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Голосовой отпечаток (MFCC + высота голоса): без внешних моделей. Тот же алгоритм, что в Windows-версии (sv/duplex.py). */
object VoicePrint {
    class Vp(val m: DoubleArray, val s: DoubleArray, val f0: Double)

    private const val SR = 16000
    private const val NFFT = 512
    private const val NMEL = 26
    private const val NCEP = 20
    private val fb: Array<DoubleArray> by lazy { melBank() }
    private val dct: Array<DoubleArray> by lazy {
        Array(NCEP) { k -> DoubleArray(NMEL) { n -> Math.cos(Math.PI * k * (2 * n + 1) / (2.0 * NMEL)) } }
    }
    private val win = DoubleArray(400) { 0.54 - 0.46 * Math.cos(2 * Math.PI * it / 399.0) }

    private fun melBank(): Array<DoubleArray> {
        fun h2m(h: Double) = 2595.0 * Math.log10(1.0 + h / 700.0)
        fun m2h(m: Double) = 700.0 * (Math.pow(10.0, m / 2595.0) - 1.0)
        val lo = h2m(80.0); val hi = h2m(7600.0)
        val pts = DoubleArray(NMEL + 2) { m2h(lo + (hi - lo) * it / (NMEL + 1)) }
        val bins = IntArray(NMEL + 2) { Math.floor((NFFT + 1) * pts[it] / SR).toInt() }
        val out = Array(NMEL) { DoubleArray(NFFT / 2 + 1) }
        for (i in 1..NMEL) {
            val l = bins[i - 1]; val c = bins[i]; val r = bins[i + 1]
            for (k in l until c) out[i - 1][k] = (k - l).toDouble() / maxOf(1, c - l)
            for (k in c until r) out[i - 1][k] = (r - k).toDouble() / maxOf(1, r - c)
        }
        return out
    }

    private fun fft(re: DoubleArray, im: DoubleArray) {
        val n = re.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
            j = j xor bit
            if (i < j) { val tr = re[i]; re[i] = re[j]; re[j] = tr; val ti = im[i]; im[i] = im[j]; im[j] = ti }
        }
        var len = 2
        while (len <= n) {
            val ang = -2 * Math.PI / len
            val wr = Math.cos(ang); val wi = Math.sin(ang)
            var i = 0
            while (i < n) {
                var cr = 1.0; var ci = 0.0
                for (k in 0 until len / 2) {
                    val a = i + k; val b = i + k + len / 2
                    val xr = re[b] * cr - im[b] * ci; val xi = re[b] * ci + im[b] * cr
                    re[b] = re[a] - xr; im[b] = im[a] - xi; re[a] += xr; im[a] += xi
                    val nr = cr * wr - ci * wi; ci = cr * wi + ci * wr; cr = nr
                }
                i += len
            }
            len = len shl 1
        }
    }

    private fun f0Of(fr: DoubleArray): Double {
        var mean = 0.0; for (v in fr) mean += v; mean /= fr.size
        val x = DoubleArray(fr.size) { fr[it] - mean }
        var mx = 0.0; for (v in x) mx = maxOf(mx, Math.abs(v))
        if (mx < 1e-4) return 0.0
        val lo = SR / 400; val hi = SR / 70
        var ac0 = 0.0; for (v in x) ac0 += v * v
        if (ac0 <= 0) return 0.0
        var best = 0.0; var bl = 0
        for (lag in lo until hi) {
            var s = 0.0
            for (i in 0 until x.size - lag) s += x[i] * x[i + lag]
            if (s > best) { best = s; bl = lag }
        }
        return if (bl == 0 || best / ac0 < 0.30) 0.0 else SR.toDouble() / bl
    }

    fun compute(audio: FloatArray): Vp? {
        if (audio.size < SR / 2) return null
        val x = DoubleArray(audio.size) { if (it == 0) audio[0].toDouble() else audio[it] - 0.97 * audio[it - 1] }
        val fl = 400; val hop = 160
        val n = 1 + (x.size - fl) / hop
        if (n < 10) return null
        val en = DoubleArray(n) { f -> var s = 0.0; for (i in 0 until fl) { val v = x[f * hop + i]; s += v * v }; s / fl }
        val sorted = en.sorted()
        val thr = sorted[(0.4 * (n - 1)).toInt()]
        val keep = (0 until n).filter { en[it] > thr }
        if (keep.size < 8) return null
        val cep = ArrayList<DoubleArray>()
        val f0s = ArrayList<Double>()
        val re = DoubleArray(NFFT); val im = DoubleArray(NFFT)
        for ((idx, f) in keep.withIndex()) {
            java.util.Arrays.fill(re, 0.0); java.util.Arrays.fill(im, 0.0)
            val fr = DoubleArray(fl) { x[f * hop + it] * win[it] }
            for (i in 0 until fl) re[i] = fr[i]
            fft(re, im)
            val pw = DoubleArray(NFFT / 2 + 1) { re[it] * re[it] + im[it] * im[it] }
            val mel = DoubleArray(NMEL) { m -> var s = 0.0; val row = fb[m]; for (k in pw.indices) s += row[k] * pw[k]; Math.log(s + 1e-8) }
            cep.add(DoubleArray(NCEP - 1) { c -> var s = 0.0; for (m in 0 until NMEL) s += dct[c + 1][m] * mel[m]; s })
            if (idx < 60) { val v = f0Of(fr); if (v > 0) f0s.add(v) }
        }
        val d = NCEP - 1
        val mean = DoubleArray(d); val sd = DoubleArray(d)
        for (c in cep) for (i in 0 until d) mean[i] += c[i]
        for (i in 0 until d) mean[i] = mean[i] / cep.size.toDouble()
        for (c in cep) for (i in 0 until d) { val t = c[i] - mean[i]; sd[i] += t * t }
        for (i in 0 until d) sd[i] = Math.sqrt(sd[i] / cep.size)
        val f0 = if (f0s.size >= 4) f0s.sorted()[f0s.size / 2] else 0.0
        return Vp(mean, sd, f0)
    }

    fun distance(a: Vp?, b: Vp?): Double {
        if (a == null || b == null) return 9.9
        var dm = 0.0; var ds = 0.0
        for (i in a.m.indices) { dm += (a.m[i] - b.m[i]).let { it * it }; ds += (a.s[i] - b.s[i]).let { it * it } }
        val df = if (a.f0 > 0 && b.f0 > 0) Math.abs(Math.log(a.f0 / b.f0)) * 2.5 else 0.4
        return Math.sqrt(dm) / 6.0 + 0.5 * Math.sqrt(ds) / 6.0 + df
    }

    fun blend(o: Vp?, n: Vp?, k: Double = 0.2): Vp? {
        if (o == null) return n
        if (n == null) return o
        val f0 = if (o.f0 <= 0) n.f0 else if (n.f0 <= 0) o.f0 else Math.exp((1 - k) * Math.log(o.f0) + k * Math.log(n.f0))
        return Vp(DoubleArray(o.m.size) { (1 - k) * o.m[it] + k * n.m[it] }, DoubleArray(o.s.size) { (1 - k) * o.s[it] + k * n.s[it] }, f0)
    }
}

/** Режим «Собеседник»: непрерывно слушает, по голосу и языку понимает, кто говорит, переводит тому, кому нужно, и сохраняет разговор. */
class Duplex(private val host: Host) {
    interface Host {
        fun asr(samples: FloatArray, lang: Int): Pair<String, String?>
        fun translate(text: String, from: Int, to: Int): String?
        /** Озвучка и ожидание конца; left/right — громкость в левом и правом наушнике (оба 1 — как обычно). */
        fun speakPanned(text: String, lang: Int, left: Float, right: Float)
        fun identify(text: String): String
        fun shown(side: Int, orig: String, tr: String, from: Int, to: Int)
        fun say(msg: String)
        fun level(v: Float)
        fun src(): Int
        fun dst(): Int
        fun micGain(): Double
        fun headphones(): Boolean
        fun myEarLeft(): Boolean
        fun baseDir(): File
        fun slowText(lang: Int): String
        fun tagOf(i: Int): String
    }

    val vp = arrayOfNulls<VoicePrint.Vp>(2)
    @Volatile var running = false
    @Volatile private var speaking = false
    @Volatile private var muteUntil = 0L
    private class Item(val pcm: FloatArray, val t: Long, val dur: Float)
    private val q = LinkedBlockingQueue<Item>()
    private var dir: File? = null
    private var n = 0
    private var lastWarn = 0L

    fun ready() = vp[0] != null && vp[1] != null

    fun start() {
        if (running) return
        running = true; dir = null; n = 0
        thread(name = "duplex-capture") { capture() }
        thread(name = "duplex-worker") { worker() }
    }

    fun stop() { running = false; q.clear() }

    private fun capture() {
        val sr = 16000
        var ar: AudioRecord? = null
        try {
            val minBuf = AudioRecord.getMinBufferSize(sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val r0 = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, sr, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf, sr * 2))
            ar = r0
            r0.startRecording()
            val chunk = ShortArray(sr / 10)
            val buf = ArrayList<FloatArray>()
            var speech = false; var quiet = 0; var agcT = 0.0; var noise = 0.01
            while (running) {
                val r = r0.read(chunk, 0, chunk.size)
                if (r <= 0) continue
                var s0 = 0.0
                for (i in 0 until r) { val v = chunk[i] / 32768.0; s0 += v * v }
                agcT = maxOf(Math.sqrt(s0 / r), agcT * 0.992)
                val g = minOf(host.micGain(), maxOf(1.0, 0.09 / maxOf(agcT, 1e-5))).toFloat()
                val x = FloatArray(r) { (chunk[it] / 32768f * g).coerceIn(-0.98f, 0.98f) }
                if ((speaking && !host.headphones()) || System.currentTimeMillis() < muteUntil) {   // без наушников не слушаем собственную озвучку
                    buf.clear(); speech = false; quiet = 0; continue
                }
                var sum = 0.0; for (v in x) sum += (v * v).toDouble()
                val rms = Math.sqrt(sum / r)
                host.level((rms * 8).toFloat())
                val thr = maxOf(0.012, 3.0 * noise)
                if (!speech) {
                    noise = 0.97 * noise + 0.03 * rms
                    buf.add(x); while (buf.size > 5) buf.removeAt(0)
                    if (rms > thr) { speech = true; quiet = 0 }
                    continue
                }
                buf.add(x)
                quiet = if (rms <= thr) quiet + 1 else 0
                val dur = buf.size * 0.1f
                if (quiet >= 9 || dur >= 14f) {
                    val total = buf.sumOf { it.size }
                    val pcm = FloatArray(total); var p = 0
                    for (c in buf) { System.arraycopy(c, 0, pcm, p, c.size); p += c.size }
                    val spoken = dur - quiet * 0.1f
                    buf.clear(); speech = false; quiet = 0
                    if (spoken >= 0.5f) q.put(Item(pcm, System.currentTimeMillis(), dur))
                }
            }
        } catch (e: Throwable) {
            host.say("Микрофон не открылся: ${e.message}")
            running = false
        } finally {
            try { ar?.stop() } catch (e: Throwable) { }
            try { ar?.release() } catch (e: Throwable) { }
            host.level(0f)
        }
    }

    private fun worker() {
        while (running) {
            val it = q.poll(300, TimeUnit.MILLISECONDS) ?: continue
            try { handle(it) } catch (e: Throwable) { host.say("Ошибка: ${e.message}") }
        }
    }

    private fun handle(it: Item) {
        val late = System.currentTimeMillis() - it.t
        val backlog = q.size
        host.say("Распознаю…")
        val me = host.src(); val pa = host.dst()
        val p = VoicePrint.compute(it.pcm)
        val d0 = VoicePrint.distance(p, vp[0]); val d1 = VoicePrint.distance(p, vp[1])
        val voiceSide = if (d0 <= d1) 0 else 1
        val margin = Math.abs(d0 - d1) / (d0 + d1 + 1e-6)
        var side = voiceSide
        var lang = if (side == 0) me else pa
        var r = host.asr(it.pcm, lang)
        if (r.second != null) { host.say("Ошибка распознавания: ${r.second}"); return }
        var text = r.first.trim()
        if (text.length < 2) return
        if (me != pa && margin < 0.25) {                                  // голос неуверенный — решает язык сказанного
            val id = host.identify(text)
            val myTag = host.tagOf(me); val paTag = host.tagOf(pa)
            val other = if (side == 0) pa else me
            if (id == (if (side == 0) paTag else myTag) && id != (if (side == 0) myTag else paTag)) {
                side = 1 - side; lang = other
                r = host.asr(it.pcm, lang)
                if (r.second != null) return
                text = r.first.trim()
                if (text.length < 2) return
            }
        }
        if (margin > 0.15 && side == voiceSide) vp[side] = VoicePrint.blend(vp[side], p)
        val from = if (side == 0) me else pa
        val to = if (side == 0) pa else me
        val tr = (if (from == to) text else host.translate(text, from, to)) ?: return
        host.shown(side, text, tr, from, to)
        save(it.pcm, side, from, to, text, tr)
        val slow = backlog >= 1 || late > maxOf(10000f, 3000f * it.dur)
        if (slow && System.currentTimeMillis() - lastWarn > 25000) {
            lastWarn = System.currentTimeMillis()
            host.say("Не успеваю переводить — говорите помедленнее.")
            say(host.slowText(from), from, side)
        }
        host.say(if (side == 0) "Говорю я → перевожу собеседнику…" else "Говорит собеседник → перевожу мне…")
        say(tr, to, 1 - side)
        host.say("Слушаю…")
    }

    /** ear: 0 — слушатель я, 1 — слушатель собеседник. */
    private fun say(text: String, lang: Int, ear: Int) {
        speaking = true
        try {
            if (host.headphones()) {
                val leftIsMe = host.myEarLeft()
                val toLeft = (ear == 0) == leftIsMe
                host.speakPanned(text, lang, if (toLeft) 1f else 0f, if (toLeft) 0f else 1f)
            } else host.speakPanned(text, lang, 1f, 1f)
        } finally {
            muteUntil = System.currentTimeMillis() + 600
            speaking = false
        }
    }

    private fun save(pcm: FloatArray, side: Int, from: Int, to: Int, text: String, tr: String) {
        try {
            val d = dir ?: File(host.baseDir(), "conv_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())).also { it.mkdirs(); dir = it }
            n++
            val name = "%03d_%s_%s.wav".format(n, SimpleDateFormat("HHmmss", Locale.US).format(Date()), if (side == 0) "ya" else "sobesednik")
            writeWav(File(d, name), pcm)
            val stamp = SimpleDateFormat("dd.MM.yyyy HH:mm:ss", Locale.US).format(Date())
            File(d, "razgovor.txt").appendText("[$stamp] ${if (side == 0) "Я" else "Собеседник"}  аудио: $name\n  Оригинал: $text\n  Перевод:  $tr\n\n")
            File(d, "razgovor.jsonl").appendText(JSONObject().put("time", stamp).put("speaker", if (side == 0) "me" else "partner")
                .put("original", text).put("translation", tr).put("audio", name).toString() + "\n")
        } catch (e: Throwable) { host.say("Не сохранилось: ${e.message}") }
    }

    fun folder(): File? = dir

    private fun writeWav(f: File, pcm: FloatArray) {
        val bb = java.nio.ByteBuffer.allocate(44 + pcm.size * 2).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        bb.put("RIFF".toByteArray()); bb.putInt(36 + pcm.size * 2); bb.put("WAVE".toByteArray()); bb.put("fmt ".toByteArray())
        bb.putInt(16); bb.putShort(1); bb.putShort(1); bb.putInt(16000); bb.putInt(32000); bb.putShort(2); bb.putShort(16)
        bb.put("data".toByteArray()); bb.putInt(pcm.size * 2)
        for (v in pcm) bb.putShort((v.coerceIn(-1f, 1f) * 32767f).toInt().toShort())
        f.writeBytes(bb.array())
    }
}
