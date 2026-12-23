package com.babelo.app

import android.app.NotificationManager
import android.content.Context
import android.media.AudioManager
import android.os.Build
import android.provider.Settings

/** One text with everything that decides whether the voice is audible (copy it and send). */
object Diag {
    /** Почему система закрывала программу в последний раз (в том числе сбой в нативной библиотеке). */
    private fun exitReasons(c: Context): String = runCatching {
        val am = c.getSystemService(android.app.ActivityManager::class.java)
        am.getHistoricalProcessExitReasons(c.packageName, 0, 4).joinToString(" | ") { i ->
            val r = when (i.reason) { android.app.ApplicationExitInfo.REASON_CRASH -> "сбой Java"; android.app.ApplicationExitInfo.REASON_CRASH_NATIVE -> "сбой нативной библиотеки"
                android.app.ApplicationExitInfo.REASON_ANR -> "не отвечала"; android.app.ApplicationExitInfo.REASON_LOW_MEMORY -> "мало памяти"
                android.app.ApplicationExitInfo.REASON_SIGNALED -> "сигнал"; android.app.ApplicationExitInfo.REASON_USER_REQUESTED -> "закрыта пользователем"
                android.app.ApplicationExitInfo.REASON_EXIT_SELF -> "вышла сама"; else -> "код ${i.reason}" }
            val t = java.text.SimpleDateFormat("dd.MM HH:mm:ss").format(java.util.Date(i.timestamp))
            var tr = ""
            if (i.reason == android.app.ApplicationExitInfo.REASON_CRASH_NATIVE) tr = runCatching { i.traceInputStream?.bufferedReader()?.readLines()?.filter { it.contains("signal") || it.contains("#00") || it.contains("#01") || it.contains("#02") }?.take(5)?.joinToString("; ") }.getOrNull() ?: ""
            "$t $r ${i.description ?: ""} $tr"
        }.ifEmpty { "—" }
    }.getOrDefault("недоступно")

    fun report(c: Context): String {
        val am = c.getSystemService(AudioManager::class.java); val sp = Cfg.p(c)
        fun st(n: String, s: Int) = "$n ${am.getStreamVolume(s)}/${am.getStreamMaxVolume(s)}"
        val dnd = runCatching { c.getSystemService(NotificationManager::class.java).currentInterruptionFilter }.getOrDefault(-1)
        val engine = runCatching { Settings.Secure.getString(c.contentResolver, "tts_default_synth") }.getOrNull()
        return buildString {
            append("Super Translation Panacea (Android) ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}\n")
            append("режим: ${Cfg.effectiveMode(c)}; канал перевода: ${Cfg.dubChannel(c)}; громкость перевода: ${Cfg.dubVolPct(c)} %\n")
            append("громкость: ${st("медиа", AudioManager.STREAM_MUSIC)}, ${st("будильник", AudioManager.STREAM_ALARM)}, ${st("связь", AudioManager.STREAM_VOICE_CALL)}\n")
            append("режим звонка: ${am.ringerMode}; Не беспокоить (фильтр): $dnd; гарнитура: ${Route.name(Route.best(c))}\n")
            append("гарнитура: тип ${Route.best(c)?.type ?: "нет"}; Bluetooth: ${Route.isBt(Route.best(c))}; устройство связи: ${if (Route.commDevice(c) != null) "есть" else "нет"}; режим аудио: ${am.mode}\n")
            append("синтезатор речи по умолчанию: $engine\n")
            append("перевод идёт: ${TranslateService.running}\n")
            append("сохранено muted_vol=${sp.contains("muted_vol")} saved_alarm=${sp.contains("saved_alarm")}\n")
            append("озвучка: ${sp.getString("dub_info", "—")}\n")
            append("статистика: ${sp.getString("stats", "—")}\n")
            append("последняя фраза: ${sp.getString("last_phrase", "—")}\n")
            append("автоматическая ссылка: ${sp.getString("autolink_info", "—")}\n")
            append("голос с аварией: ${sp.getString("voice_crashed", "—")}\n")
            append("последний сбой (Java): ${sp.getString("last_crash", "—")}\n")
            append("причины закрытия процесса: ${exitReasons(c)}\n")
            append("последняя ошибка: ${sp.getString("last_error", "—")}\n")
        }
    }
}
