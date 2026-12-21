package com.babelo.app.tt

import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import java.io.File

/**
 * Распознавание речи NVIDIA Parakeet-TDT-0.6B-v3 (int8) через sherpa-onnx.
 * Язык определяется моделью автоматически (25 европейских языков, включая русский и испанский).
 * Работает в отдельном процессе (AsrService).
 */
class ParakeetImpl : OfflineAsr {
    private var rec: OfflineRecognizer? = null
    private var loadedDir = ""

    override fun load(modelDir: String, lang: String, maxLoaded: Int): Boolean {
        if (rec != null && loadedDir == modelDir) return true
        val d = File(modelDir)
        fun find(prefix: String) = d.walkTopDown().firstOrNull { it.isFile && it.name.startsWith(prefix) && it.name.endsWith(".onnx") }
        val enc = find("encoder") ?: return false
        val dec = find("decoder") ?: return false
        val joi = find("joiner") ?: return false
        val tok = d.walkTopDown().firstOrNull { it.isFile && it.name == "tokens.txt" } ?: return false
        if (enc.length() < 1_000_000L || tok.length() < 100L) return false
        try { rec?.release() } catch (e: Throwable) { }
        rec = null
        val tr = OfflineTransducerModelConfig(
            encoder = enc.absolutePath,
            decoder = dec.absolutePath,
            joiner = joi.absolutePath
        )
        val mc = OfflineModelConfig(
            transducer = tr,
            tokens = tok.absolutePath,
            numThreads = minOf(6, Runtime.getRuntime().availableProcessors()),
            debug = false,
            provider = "cpu",
            modelType = "nemo_transducer"
        )
        rec = OfflineRecognizer(assetManager = null, config = OfflineRecognizerConfig(modelConfig = mc))
        loadedDir = modelDir
        return true
    }

    override fun transcribe(samples: FloatArray, lang: String): String {
        val r = rec ?: return ""
        val s = r.createStream()
        try {
            s.acceptWaveform(samples, 16000)
            r.decode(s)
            return r.getResult(s).text.trim()
        } finally {
            s.release()
        }
    }

    override fun release() {
        try { rec?.release() } catch (e: Throwable) { }
        rec = null
        loadedDir = ""
    }
}
