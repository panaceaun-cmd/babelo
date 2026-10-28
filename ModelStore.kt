package com.babelo.app

import android.content.Context
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.*
import java.net.HttpURLConnection
import java.net.URL

/** Models are downloaded once into <externalFilesDir>/models and then used fully offline. */
object ModelStore {
    private const val W = "https://huggingface.co/csukuangfj/sherpa-onnx-whisper-small/resolve/main/"
    private const val T = "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/"
    private val WHISPER = listOf("small-encoder.int8.onnx", "small-decoder.int8.onnx", "small-tokens.txt")
    /** Piper voice archive per target language (test build: ru, en). */
    val VOICE_URL = mapOf(
        "ru" to T + "vits-piper-ru_RU-denis-medium.tar.bz2",
        "en" to T + "vits-piper-en_US-lessac-medium.tar.bz2")
    val VOICES get() = VOICE_URL.keys

    fun root(c: Context) = File(c.getExternalFilesDir(null), "models")
    fun dir(c: Context, @Suppress("UNUSED_PARAMETER") pack: String, sub: String): File? =
        File(root(c), sub).takeIf(File::exists)
    private fun whisperOk(c: Context) = WHISPER.all { File(root(c), "whisper/$it").length() > 0 }
    private fun voiceOk(c: Context, l: String) =
        File(root(c), "piper/$l/model.onnx").exists() && File(root(c), "espeak-ng-data").exists()
    fun missing(c: Context, lang: String) = buildList {
        if (!whisperOk(c)) add("whisper"); if (!voiceOk(c, lang)) add("voice_$lang")
    }

    /** Blocking; run on a background thread. onProgress(percent, label). */
    fun download(c: Context, lang: String, onProgress: (Int, String) -> Unit) {
        val miss = missing(c, lang)
        if ("whisper" in miss) {
            WHISPER.forEachIndexed { i, f ->
                get(W + f, File(root(c), "whisper/$f")) { p -> onProgress((i * 100 + p) / (WHISPER.size + 1), "Whisper small: $f") }
            }
        }
        if ("voice_$lang" in miss) {
            val tmp = File(c.cacheDir, "voice.tar.bz2")
            get(VOICE_URL[lang]!!, tmp) { p -> onProgress(75 + p / 5, "Голос $lang") }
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
        TarArchiveInputStream(BZip2CompressorInputStream(BufferedInputStream(f.inputStream()))).use { t ->
            while (true) {
                val e = t.nextEntry ?: break
                if (e.isDirectory) continue
                val parts = e.name.split("/")
                val dst = when {
                    "espeak-ng-data" in parts ->
                        File(root(c), "espeak-ng-data/" + parts.dropWhile { it != "espeak-ng-data" }.drop(1).joinToString("/"))
                    e.name.endsWith(".onnx") -> File(root(c), "piper/$lang/model.onnx")
                    e.name.endsWith("tokens.txt") -> File(root(c), "piper/$lang/tokens.txt")
                    else -> null
                } ?: continue
                dst.parentFile!!.mkdirs(); dst.outputStream().use { t.copyTo(it) }
            }
        }
    }
}
