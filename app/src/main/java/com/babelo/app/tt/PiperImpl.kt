package com.babelo.app.tt

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import java.io.File

/** Нейросетевая озвучка Piper через sherpa-onnx. Подключается только если сборка скачала sherpa-onnx. */
class PiperImpl : NeuralTts {
    private var tts: OfflineTts? = null
    private var track: AudioTrack? = null
    init { TtVol.apply = { g -> try { track?.setVolume(g) } catch (e: Throwable) { } } }

    override fun load(modelDir: String): Boolean {
        val onnx = File(modelDir).walkTopDown().firstOrNull { it.isFile && it.name.endsWith(".onnx") } ?: return false
        val dir = onnx.parentFile ?: return false
        val vits = OfflineTtsVitsModelConfig(
            model = onnx.absolutePath,
            tokens = File(dir, "tokens.txt").absolutePath,
            dataDir = listOf(File(dir, "espeak-ng-data"), File(dir.parentFile?.parentFile, "espeak-ng-data")).firstOrNull { it.exists() }?.absolutePath ?: File(dir, "espeak-ng-data").absolutePath
        )
        val mc = OfflineTtsModelConfig(vits = vits, numThreads = 2, debug = false, provider = "cpu")
        try { tts?.release() } catch (e: Throwable) { }
        tts = OfflineTts(assetManager = null, config = OfflineTtsConfig(model = mc))
        return true
    }

    override fun speak(text: String): Float {
        val tt = tts ?: return 0f
        val audio = tt.generate(text = text, sid = 0, speed = 1.0f)
        if (audio.samples.isEmpty()) return 0f
        play(audio.samples, audio.sampleRate)
        return audio.samples.size.toFloat() / audio.sampleRate
    }

    private fun play(samples: FloatArray, sampleRate: Int) {
        stop()
        val minBuf = AudioTrack.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_FLOAT)
        val tr = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                .setSampleRate(sampleRate)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setBufferSizeInBytes(maxOf(minBuf, sampleRate * 2))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        tr.setVolume(TtVol.gain)
        track = tr
        tr.play()
        var off = 0
        while (off < samples.size) {
            val n = tr.write(samples, off, minOf(samples.size - off, 4096), AudioTrack.WRITE_BLOCKING)
            if (n <= 0) break
            off += n
        }
        try { tr.stop() } catch (e: Throwable) { }
    }

    private var lastRate = 22050

    override fun synth(text: String, speed: Float): FloatArray {
        val tt = tts ?: return FloatArray(0)
        val audio = tt.generate(text = text, sid = 0, speed = speed)
        lastRate = audio.sampleRate
        return audio.samples
    }

    override fun sampleRate(): Int = lastRate

    override fun playSamples(samples: FloatArray) {
        if (samples.isNotEmpty()) play(samples, lastRate)
    }

    override fun stop() {
        track?.let { try { it.stop() } catch (e: Throwable) { }; try { it.release() } catch (e: Throwable) { } }
        track = null
    }

    override fun release() {
        stop()
        try { tts?.release() } catch (e: Throwable) { }
        tts = null
    }
}

/** Громкость озвучки Talking Translator (0..1). Меняется ползунком на главном экране, действует и на уже играющий звук. */
object TtVol {
    @Volatile var gain = 1f
    @Volatile var apply: ((Float) -> Unit)? = null
    fun set(g: Float) { gain = g.coerceIn(0f, 1f); try { apply?.invoke(gain) } catch (e: Throwable) { } }
}
