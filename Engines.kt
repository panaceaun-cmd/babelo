package com.babelo.app

import android.content.Context
import com.google.mlkit.nl.translate.*
import com.k2fsa.sherpa.onnx.*
import kotlinx.coroutines.tasks.await
import java.io.File

/** Models live in <externalFilesDir>/models (see README for the layout and what to download). */
object Engines {
    lateinit var stt: Stt; lateinit var translator: Translator; lateinit var tts: Tts
    private var ready = false

    @Synchronized fun init(ctx: Context) {
        if (ready) return
        stt = SherpaStt(ModelStore.dir(ctx, "", "whisper")!!)
        translator = MlKitTranslator()
        tts = SherpaTts(ModelStore.dir(ctx, "", "espeak-ng-data")!!) { l -> ModelStore.dir(ctx, "", "piper/$l")!! }
        ready = true
    }
}

class SherpaStt(dir: File) : Stt {
    private val rec: OfflineRecognizer = run {
        val d = dir.path     // any size works (base/small/medium): files are found by pattern
        fun f(p: String) = dir.listFiles()!!.first { it.name.matches(Regex(p)) }.path
        OfflineRecognizer(config = OfflineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80),
            modelConfig = OfflineModelConfig(
                whisper = OfflineWhisperModelConfig(
                    encoder = f(".*encoder.*\\.onnx"), decoder = f(".*decoder.*\\.onnx"),
                    language = "", task = "transcribe"),   // "" = auto-detect language
                tokens = f(".*tokens\\.txt"), numThreads = 4, provider = "cpu")))
    }
    override suspend fun transcribe(pcm: ShortArray, rate: Int, hint: String?): Pair<String, String> {
        val st = rec.createStream()
        st.acceptWaveform(FloatArray(pcm.size) { pcm[it] / 32768f }, rate)
        rec.decode(st)
        val r = rec.getResult(st); st.release()
        return r.text.trim() to r.lang.replace(Regex("[^a-zA-Z-]"), "").ifBlank { hint ?: "en" }
    }
}

class MlKitTranslator : Translator {
    private val cache = HashMap<String, com.google.mlkit.nl.translate.Translator>()
    override suspend fun translate(text: String, from: String, to: String): String {
        val src = TranslateLanguage.fromLanguageTag(from) ?: return text
        val dst = TranslateLanguage.fromLanguageTag(to) ?: return text
        val t = cache.getOrPut("$src>$dst") {
            Translation.getClient(TranslatorOptions.Builder().setSourceLanguage(src).setTargetLanguage(dst).build())
        }
        t.downloadModelIfNeeded().await()    // instant when the pack is already on the device
        return t.translate(text).await()
    }
    /** Call from the settings screen (needs internet once per language pair/pack). */
    suspend fun prepare(from: String, to: String) { translate(".", from, to) }
}

class SherpaTts(private val espeak: File, private val voiceDir: (String) -> File) : Tts {
    private val cache = HashMap<String, OfflineTts>()
    // one Piper voice per target language: models/piper/<lang>/{model.onnx,tokens.txt} + models/espeak-ng-data
    private fun engine(lang: String) = cache.getOrPut(lang) {
        val d = voiceDir(lang).path
        OfflineTts(config = OfflineTtsConfig(model = OfflineTtsModelConfig(
            vits = OfflineTtsVitsModelConfig(model = "$d/model.onnx", tokens = "$d/tokens.txt",
                dataDir = espeak.path),
            numThreads = 4)))
    }
    override suspend fun synth(text: String, lang: String): ShortArray {
        val e = engine(lang)
        val a = e.generate(text, sid = 0, speed = 1.0f)
        val s = a.samples; val ratio = a.sampleRate / 16000.0   // resample to 16 kHz (linear)
        return ShortArray((s.size / ratio).toInt()) { i -> (s[(i * ratio).toInt().coerceAtMost(s.size - 1)] * 32767).toInt().toShort() }
    }
}
