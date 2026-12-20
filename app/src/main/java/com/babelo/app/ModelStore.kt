package com.babelo.app

import android.content.Context
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.*
import java.net.HttpURLConnection
import java.net.URL

/** Models are downloaded once into <externalFilesDir>/models and then used fully offline. */
object ModelStore {
    private const val T = "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/"
    data class Voice(val id: String, val label: String, val archive: String)
    val WHISPER_SIZES = listOf("tiny", "base", "small", "turbo")
    val VOICES: Map<String, List<Voice>> = mapOf(
        "ru" to listOf(
            Voice("ru_RU-denis-medium", "Денис (мужской)", "vits-piper-ru_RU-denis-medium"),
            Voice("ru_RU-dmitri-medium", "Дмитрий (мужской)", "vits-piper-ru_RU-dmitri-medium"),
            Voice("ru_RU-irina-medium", "Ирина (женский)", "vits-piper-ru_RU-irina-medium")),
        "en" to listOf(
            Voice("en_US-lessac-high", "Lessac high (мужской, лучшее качество)", "vits-piper-en_US-lessac-high"),
            Voice("en_US-ryan-high", "Ryan high (мужской, лучшее качество)", "vits-piper-en_US-ryan-high"),
            Voice("en_US-lessac-medium", "Lessac (мужской)", "vits-piper-en_US-lessac-medium"),
            Voice("en_US-amy-medium", "Amy (женский)", "vits-piper-en_US-amy-medium"),
            Voice("en_US-joe-medium", "Joe (мужской)", "vits-piper-en_US-joe-medium")))

    fun whisperFiles(size: String) = listOf("$size-encoder.int8.onnx", "$size-decoder.int8.onnx", "$size-tokens.txt")
    fun voice(c: Context, lang: String): Voice {
        val l = VOICES[lang] ?: VOICES["ru"]!!
        return l.firstOrNull { it.id == Cfg.voiceId(c, lang) } ?: l[0]
    }
    fun root(c: Context) = File(c.getExternalFilesDir(null), "models")
    fun dir(c: Context, @Suppress("UNUSED_PARAMETER") pack: String, sub: String): File? =
        File(root(c), sub).takeIf(File::exists)
    fun voiceDir(c: Context, lang: String) = File(root(c), "piper/" + voice(c, lang).id)

    private fun whisperOk(c: Context) = whisperFiles(Cfg.whisper(c)).all { File(root(c), "whisper/$it").length() > 0 }
    private fun voiceOk(c: Context, l: String) =
        File(voiceDir(c, l), "model.onnx").exists() && File(root(c), "espeak-ng-data").exists()
    fun isSystemVoice(c: Context, lang: String) = Cfg.voiceId(c, lang)?.startsWith("sys") == true
    fun whisperReady(c: Context) = whisperOk(c)
    /** whisper: нужна ли модель распознавания (в онлайн-режиме не нужна, пока её не выбрали вручную). */
    fun missing(c: Context, lang: String, whisper: Boolean = Cfg.offline(c)) = buildList {
        if (whisper && !whisperOk(c)) add("whisper"); if (!isSystemVoice(c, lang) && !voiceOk(c, lang)) add("voice_$lang")
    }

    /** Blocking; run on a background thread. onProgress(percent, label). */
    fun download(c: Context, lang: String, whisper: Boolean = Cfg.offline(c), onProgress: (Int, String) -> Unit) {
        val miss = missing(c, lang, whisper)
        val span = if ("whisper" in miss) 20 else 100; val base = if ("whisper" in miss) 80 else 0
        if ("whisper" in miss) {
            val size = Cfg.whisper(c); val files = whisperFiles(size)
            files.forEachIndexed { i, f ->
                get("https://huggingface.co/csukuangfj/sherpa-onnx-whisper-$size/resolve/main/$f",
                    File(root(c), "whisper/$f")) { p -> onProgress((i * 100 + p) * 80 / (files.size * 100), "Whisper $size: $f") }
            }
        }
        if ("voice_$lang" in miss) {
            val v = voice(c, lang); val tmp = File(c.cacheDir, "voice.tar.bz2")
            get(T + v.archive + ".tar.bz2", tmp) { p -> onProgress(base + p * span / 100, "Голос: ${v.label}") }
            untar(tmp, c, lang); tmp.delete()
        }
        onProgress(100, "Готово")
    }

    private fun get(url: String, out: File, p: (Int) -> Unit) {
        if (out.exists() && out.length() > 0) { p(100); return }
        out.parentFile!!.mkdirs()
        val part = File(out.path + ".part")
        val con = URL(url).openConnection() as HttpURLConnection
        con.connectTimeout = 20000; con.readTimeout = 60000
        val total = con.contentLengthLong; var got = 0L
        con.inputStream.use { i -> part.outputStream().use { o ->
            val b = ByteArray(1 shl 16); var n: Int
            while (i.read(b).also { n = it } > 0) { o.write(b, 0, n); got += n; if (total > 0) p((got * 100 / total).toInt()) }
        } }
        part.renameTo(out)
    }

    private fun untar(f: File, c: Context, lang: String) {
        val vd = voiceDir(c, lang)
        TarArchiveInputStream(BZip2CompressorInputStream(BufferedInputStream(f.inputStream()))).use { t ->
            while (true) {
                val e = t.nextEntry ?: break
                if (e.isDirectory) continue
                val parts = e.name.split("/")
                val dst = when {
                    "espeak-ng-data" in parts ->
                        File(root(c), "espeak-ng-data/" + parts.dropWhile { it != "espeak-ng-data" }.drop(1).joinToString("/"))
                            .takeUnless { it.exists() }
                    e.name.endsWith(".onnx") -> File(vd, "model.onnx")
                    e.name.endsWith("tokens.txt") -> File(vd, "tokens.txt")
                    else -> null
                } ?: continue
                dst.parentFile!!.mkdirs(); dst.outputStream().use { t.copyTo(it) }
            }
        }
    }
}
