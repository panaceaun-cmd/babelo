package com.babelo.app

import android.content.Context
import com.google.mlkit.nl.translate.*
import com.k2fsa.sherpa.onnx.*
import kotlinx.coroutines.tasks.await
import java.io.File

object Engines {
    lateinit var stt: Stt; lateinit var translator: Translator; lateinit var tts: Tts
    private var sttKey: String? = null

    @Synchronized fun init(ctx: Context) {
        val size = Cfg.whisper(ctx)
        if (sttKey != size) { stt = SherpaStt(File(ModelStore.root(ctx), "whisper"), size); sttKey = size }
        if (!::translator.isInitialized) translator = MlKitTranslator()
        if (!::tts.isInitialized) tts = SherpaTts(File(ModelStore.root(ctx), "espeak-ng-data"),
            { Cfg.speedPct(ctx) / 100f }) { l -> ModelStore.voiceDir(ctx, l) }
    }
}

class SherpaStt(dir: File, size: String) : Stt {
    private val rec: OfflineRecognizer = OfflineRecognizer(config = OfflineRecognizerConfig(
        featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80),
        modelConfig = OfflineModelConfig(
            whisper = OfflineWhisperModelConfig(
                encoder = File(dir, "$size-encoder.int8.onnx").path, decoder = File(dir, "$size-decoder.int8.onnx").path,
                language = "", task = "transcribe"),          // "" = auto-detect language
            tokens = File(dir, "$size-tokens.txt").path, numThreads = 4, provider = "cpu")))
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
}

/** Plays at the voice's NATIVE sample rate (no resampling => clean sound). */
class SherpaTts(private val espeak: File, private val speed: () -> Float, private val voiceDir: (String) -> File) : Tts {
    private val cache = HashMap<String, OfflineTts>()
    private fun engine(lang: String): OfflineTts {
        val d = voiceDir(lang)
        return cache.getOrPut(d.path) {
            OfflineTts(config = OfflineTtsConfig(model = OfflineTtsModelConfig(
                vits = OfflineTtsVitsModelConfig(model = "${d.path}/model.onnx", tokens = "${d.path}/tokens.txt",
                    dataDir = espeak.path, noiseScale = 0.5f, noiseScaleW = 0.6f),
                numThreads = 4)))
        }
    }
    override suspend fun synth(text: String, lang: String): Audio {
        val a = engine(lang).generate(text, sid = 0, speed = speed())
        var peak = 0f; for (x in a.samples) peak = maxOf(peak, kotlin.math.abs(x))
        val gain = if (peak > 0.001f) (0.95f / peak).coerceIn(0.5f, 8f) else 1f     // normalise loudness
        return Audio(ShortArray(a.samples.size) { (a.samples[it] * gain).coerceIn(-1f, 1f).times(32767).toInt().toShort() }, a.sampleRate)
    }
}
