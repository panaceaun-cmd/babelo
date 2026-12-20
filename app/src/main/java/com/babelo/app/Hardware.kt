package com.babelo.app

import android.app.ActivityManager
import android.content.Context
import android.os.Build

/** Проверка оборудования и подбор модели распознавания речи, которую телефон «потянет». */
object Hardware {
    class Info(val ramGb: Double, val cores: Int, val model: String, val whisper: String, val threads: Int, val why: String)

    fun check(c: Context): Info {
        val mi = ActivityManager.MemoryInfo()
        c.getSystemService(ActivityManager::class.java).getMemoryInfo(mi)
        val ram = mi.totalMem / 1073741824.0
        val cores = Runtime.getRuntime().availableProcessors()
        val (w, why) = when {
            ram < 3.0 || cores < 4 -> "tiny" to "мало памяти или ядер: нужна самая лёгкая модель"
            ram < 4.5 || cores < 6 -> "base" to "средний телефон: быстрая модель"
            ram < 11.0 || cores < 8 -> "small" to "хороший баланс точности и скорости"
            else -> "turbo" to "мощный телефон: можно максимальную точность"
        }
        val threads = (cores / 2).coerceIn(2, 6)
        return Info(ram, cores, Build.MANUFACTURER + " " + Build.MODEL, w, threads, why)
    }

    fun label(w: String) = when (w) { "tiny" -> "tiny"; "base" -> "base"; "small" -> "small"; else -> "large-v3-turbo" }

    fun text(i: Info) = "Устройство: ${i.model}\nПамять: %.1f ГБ, ядер: ${i.cores}\nРекомендуемая модель: ${label(i.whisper)} (${i.why}), потоков: ${i.threads}".format(i.ramGb)

    /** Первый запуск: ставит рекомендованную модель, если пользователь ещё не выбирал сам. Возвращает true, если применено. */
    fun firstRun(c: Context): Boolean {
        val p = Cfg.p(c)
        if (p.getBoolean("hw_done", false)) return false
        val i = check(c)
        val e = p.edit().putBoolean("hw_done", true)
        if (!p.contains("whisper")) e.putString("whisper", i.whisper)
        if (!p.contains("threads")) e.putInt("threads", i.threads)
        e.apply(); return true
    }

    fun apply(c: Context): Info {
        val i = check(c)
        Cfg.p(c).edit().putString("whisper", i.whisper).putInt("threads", i.threads).putBoolean("hw_done", true).apply()
        return i
    }
}
