package com.babelo.app.tt

import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig
import java.io.File

/**
 * Офлайн-распознавание речи Whisper через sherpa-onnx.
 * Работает в отдельном процессе (AsrService) и держит в памяти до maxLoaded распознавателей.
 * lang = "" — язык определяется автоматически (для больших моделей, чтобы не перезагружать модель).
 */
class WhisperImpl : OfflineAsr {
    private val recs = LinkedHashMap<String, OfflineRecognizer>()
    private var loadedDir = ""

    override fun load(modelDir: String, lang: String, maxLoaded: Int): Boolean {
        if (loadedDir != modelDir) { releaseAll(); loadedDir = modelDir }
        if (recs.containsKey(lang)) return true
        val d = File(modelDir.substringBefore('#'))
        val pre = modelDir.substringAfter('#', "")                     // общая папка whisper: файлы «<размер>-encoder.int8.onnx» и т.д.
        val enc = d.walkTopDown().firstOrNull { it.isFile && it.name == (if (pre.isEmpty()) it.name else "$pre-encoder.int8.onnx") && it.name.endsWith("encoder.int8.onnx") } ?: return false
        val dec = d.walkTopDown().firstOrNull { it.isFile && it.name == (if (pre.isEmpty()) it.name else "$pre-decoder.int8.onnx") && it.name.endsWith("decoder.int8.onnx") } ?: return false
        val tok = d.walkTopDown().firstOrNull { it.isFile && it.name == (if (pre.isEmpty()) it.name else "$pre-tokens.txt") && it.name.endsWith("tokens.txt") } ?: return false
        if (enc.length() < 1_000_000L || dec.length() < 1_000_000L || tok.length() < 100L) return false
        while (recs.size >= maxOf(1, maxLoaded)) {
            val k = recs.keys.first()
            try { recs.remove(k)?.release() } catch (e: Throwable) { }
        }
        val whisper = OfflineWhisperModelConfig(
            encoder = enc.absolutePath,
            decoder = dec.absolutePath,
            language = lang,
            task = "transcribe"
        )
        val mc = OfflineModelConfig(
            whisper = whisper,
            tokens = tok.absolutePath,
            numThreads = minOf(6, Runtime.getRuntime().availableProcessors()),
            debug = false,
            provider = "cpu"
        )
        recs[lang] = OfflineRecognizer(assetManager = null, config = OfflineRecognizerConfig(modelConfig = mc))
        return true
    }

    override fun transcribe(samples: FloatArray, lang: String): String {
        val r = recs[lang] ?: return ""
        val s = r.createStream()
        try {
            s.acceptWaveform(samples, 16000)
            r.decode(s)
            return r.getResult(s).text.trim()
        } finally {
            s.release()
        }
    }

    private fun releaseAll() {
        for (r in recs.values) { try { r.release() } catch (e: Throwable) { } }
        recs.clear()
    }

    override fun release() { releaseAll(); loadedDir = "" }
}
