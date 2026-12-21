package com.babelo.app.tt

import android.app.Service
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Служба распознавания речи в ОТДЕЛЬНОМ процессе (:asr).
 * Если модель упадёт или не хватит памяти, закроется только этот процесс, а не всё приложение.
 * Сообщения: 1 — загрузить модель, 2 — распознать файл с аудио, 3 — освободить память.
 */
class AsrService : Service() {
    private val engines = HashMap<String, OfflineAsr>()
    private lateinit var worker: HandlerThread
    private lateinit var messenger: Messenger

    override fun onCreate() {
        super.onCreate()
        worker = HandlerThread("asr-worker")
        worker.start()
        messenger = Messenger(object : Handler(worker.looper) {
            override fun handleMessage(msg: Message) { handle(msg) }
        })
    }

    override fun onBind(intent: Intent?): IBinder? = messenger.binder

    override fun onDestroy() {
        for (e in engines.values) { try { e.release() } catch (x: Throwable) { } }
        engines.clear()
        worker.quitSafely()
        super.onDestroy()
    }

    private fun engine(kind: String): OfflineAsr {
        engines[kind]?.let { return it }
        val cls = if (kind == "parakeet") "com.babelo.app.tt.ParakeetImpl" else "com.babelo.app.tt.WhisperImpl"
        val e = Class.forName(cls).getDeclaredConstructor().newInstance() as OfflineAsr
        engines[kind] = e
        return e
    }

    private fun reply(msg: Message, text: String, err: String?, ms: Long) {
        val r = Message.obtain(null, 10, msg.arg1, 0)
        val b = Bundle()
        b.putString("text", text)
        if (err != null) b.putString("err", err)
        b.putLong("ms", ms)
        r.data = b
        try { msg.replyTo?.send(r) } catch (e: Exception) { }
    }

    private fun handle(msg: Message) {
        val t0 = System.currentTimeMillis()
        val d = msg.data
        try {
            when (msg.what) {
                1 -> {
                    val kind = d.getString("engine") ?: "whisper"
                    // освобождаем память от другого движка
                    for ((k, v) in engines) { if (k != kind) { try { v.release() } catch (e: Throwable) { } } }
                    val ok = engine(kind).load(d.getString("dir") ?: "", d.getString("lang") ?: "", d.getInt("max", 1))
                    reply(msg, "", if (ok) null else "файлы модели не найдены или повреждены (скачайте модель заново)", System.currentTimeMillis() - t0)
                }
                2 -> {
                    val bytes = File(d.getString("path") ?: "").readBytes()
                    val fb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
                    val samples = FloatArray(fb.remaining())
                    fb.get(samples)
                    val text = engine(d.getString("engine") ?: "whisper").transcribe(samples, d.getString("lang") ?: "")
                    reply(msg, text, null, System.currentTimeMillis() - t0)
                }
                3 -> {
                    for (v in engines.values) { try { v.release() } catch (e: Throwable) { } }
                    reply(msg, "", null, 0L)
                }
            }
        } catch (e: Throwable) {
            reply(msg, "", e.javaClass.simpleName + ": " + e.message, System.currentTimeMillis() - t0)
        }
    }
}
