package com.babelo.app

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Онлайн-режим (по умолчанию): распознавание и перевод через Google без своего ключа, ничего скачивать не нужно.
 *  Неофициальный бесплатный доступ: у Google есть лимиты, возможны сбои. */
object Online {
    private const val KEY = "AIzaSyBOti4mM-6x9WDnZIjIeyEU21OpBXqWBgw"   // общедоступный ключ Chromium
    private val STT = mapOf("en" to "en-US", "ru" to "ru-RU", "es" to "es-ES", "de" to "de-DE", "fr" to "fr-FR", "it" to "it-IT",
        "pt" to "pt-BR", "pl" to "pl-PL", "uk" to "uk-UA", "tr" to "tr-TR", "zh" to "zh-CN", "ja" to "ja-JP", "ko" to "ko-KR",
        "ar" to "ar-SA", "hi" to "hi-IN", "nl" to "nl-NL", "cs" to "cs-CZ", "sv" to "sv-SE", "da" to "da-DK", "fi" to "fi-FI",
        "el" to "el-GR", "he" to "he-IL", "hu" to "hu-HU", "id" to "id-ID", "ro" to "ro-RO", "bg" to "bg-BG", "vi" to "vi-VN",
        "th" to "th-TH", "sk" to "sk-SK", "hr" to "hr-HR", "ca" to "ca-ES", "lt" to "lt-LT", "lv" to "lv-LV", "sl" to "sl-SI",
        "et" to "et-EE", "fa" to "fa-IR", "bn" to "bn-BD", "ur" to "ur-PK")
    private val GT = mapOf("zh" to "zh-CN", "he" to "iw")
    private val AUTO = listOf("en", "ru", "es", "de", "fr", "zh", "ja", "ar", "pt", "tr", "uk", "it")
    @Volatile private var last = "en"

    private fun post(url: String, body: ByteArray, type: String): String {
        val c = URL(url).openConnection() as HttpURLConnection
        c.requestMethod = "POST"; c.doOutput = true; c.connectTimeout = 10000; c.readTimeout = 15000
        c.setRequestProperty("Content-Type", type); c.setRequestProperty("User-Agent", "Mozilla/5.0")
        c.outputStream.use { it.write(body) }
        if (c.responseCode != 200) throw IOException("HTTP ${c.responseCode}")
        return c.inputStream.bufferedReader().use { it.readText() }
    }

    fun stt(pcm: ShortArray, lang: String): String = sttc(pcm, lang).first

    /** Text and the recogniser's confidence (0 when it does not report one). */
    fun sttc(pcm: ShortArray, lang: String): Pair<String, Double> {
        val code = STT[lang] ?: throw IOException("язык $lang не поддерживается онлайн-распознаванием")
        val bb = ByteBuffer.allocate(pcm.size * 2).order(ByteOrder.LITTLE_ENDIAN); pcm.forEach { bb.putShort(it) }
        val raw = post("https://www.google.com/speech-api/v2/recognize?client=chromium&lang=$code&key=$KEY&maxresults=1&pFilter=0",
            bb.array(), "audio/l16; rate=16000")
        for (line in raw.lines()) {
            val r = runCatching { JSONObject(line).optJSONArray("result") }.getOrNull() ?: continue
            for (i in 0 until r.length()) {
                val a = r.getJSONObject(i).optJSONArray("alternative")?.optJSONObject(0)
                val t = a?.optString("transcript", "")
                if (!t.isNullOrBlank()) return t.trim() to (a.optDouble("confidence", 0.0))
            }
        }
        return "" to 0.0
    }

    /** «Авто»: the most likely languages are asked AT ONCE (no waiting one after another) and the answer with the best confidence wins. */
    fun transcribe(pcm: ShortArray, hint: String?): Pair<String, String> {
        if (hint != null) return stt(pcm, hint) to hint
        val cands = (listOf(last) + AUTO).distinct().take(4)
        val res = java.util.concurrent.ConcurrentHashMap<String, Pair<String, Double>>()
        val th = cands.map { c -> Thread { runCatching { res[c] = sttc(pcm, c) } }.also { it.start() } }
        th.forEach { it.join(20000) }
        // confidence decides; without confidence the language of the previous phrase is preferred, then the longest text
        val best = cands.filter { res[it]?.first?.isNotEmpty() == true }.maxWithOrNull(compareBy<String>(
            { res[it]!!.second }, { if (it == last) 1 else 0 }, { res[it]!!.first.length }))
        if (best != null) { last = best; return res[best]!!.first to best }
        return "" to last
    }

    fun translate(text: String, from: String, to: String): String {
        val sl = if (from.isEmpty()) "auto" else GT[from] ?: from
        val tl = GT[to] ?: to
        val raw = post("https://translate.googleapis.com/translate_a/single?client=gtx&sl=$sl&tl=$tl&dt=t",
            ("q=" + URLEncoder.encode(text.take(1500), "UTF-8")).toByteArray(), "application/x-www-form-urlencoded")
        val seg: JSONArray = JSONArray(raw).getJSONArray(0)
        return buildString { for (i in 0 until seg.length()) append(seg.getJSONArray(i).optString(0, "")) }.trim()
    }
}

/** Онлайн; если интернет не отвечает, а модели скачаны — работает локально (минуту, потом снова пробует онлайн). */
class FallbackStt(private val ctx: android.content.Context) : Stt {
    @Volatile private var localUntil = 0L
    override suspend fun transcribe(pcm: ShortArray, rate: Int, hint: String?): Pair<String, String> {
        val canLocal = ModelStore.whisperReady(ctx)
        if (!canLocal || System.currentTimeMillis() >= localUntil) {
            try { return withContext(Dispatchers.IO) { Online.transcribe(pcm, hint) } }
            catch (e: Exception) { if (!canLocal) throw e; localUntil = System.currentTimeMillis() + 60000 }
        }
        return Engines.localStt(ctx).transcribe(pcm, rate, hint)
    }
}

class FallbackTranslator(private val ctx: android.content.Context) : Translator {
    @Volatile private var localUntil = 0L
    override suspend fun translate(text: String, from: String, to: String): String {
        if (from == to) return text
        if (System.currentTimeMillis() >= localUntil) {
            try { return withContext(Dispatchers.IO) { Online.translate(text, from, to) } }
            catch (e: Exception) {
                val r = try { Engines.localTranslator().translate(text, from, to) } catch (_: Exception) { throw e }
                localUntil = System.currentTimeMillis() + 60000
                return r
            }
        }
        return try { Engines.localTranslator().translate(text, from, to) } catch (e: Exception) { localUntil = 0; throw e }
    }
}
