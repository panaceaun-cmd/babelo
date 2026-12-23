package com.babelo.app

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper

/** Куда звучит перевод: подключена Bluetooth-гарнитура, наушники или USB-аудио — звук идёт туда автоматически. */
object Route {
    fun best(ctx: Context): AudioDeviceInfo? {
        val outs = ctx.getSystemService(AudioManager::class.java).getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        val order = ArrayList<Int>().apply {
            add(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP)
            if (Build.VERSION.SDK_INT >= 31) add(AudioDeviceInfo.TYPE_BLE_HEADSET)
            add(AudioDeviceInfo.TYPE_WIRED_HEADSET); add(AudioDeviceInfo.TYPE_WIRED_HEADPHONES)
            add(AudioDeviceInfo.TYPE_USB_HEADSET); add(AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
        }
        for (t in order) outs.firstOrNull { it.type == t && it.isSink }?.let { return it }
        return null
    }

    fun name(d: AudioDeviceInfo?): String = d?.let { (it.productName?.toString() ?: "гарнитура") } ?: "динамик телефона"

    /** Канал перевода. Выбранный канал сохраняется (оригинал в «медиа» глушится, перевод идёт отдельным потоком);
     *  с гарнитурой «связь» заменяется на «будильник», а звук направляется в гарнитуру (setPreferredDevice). */
    fun usage(ctx: Context): Int = usageFor(ctx, Cfg.dubChannel(ctx))
    fun usageFor(ctx: Context, ch: Int): Int = when (ch) {
        1 -> if (isBt(best(ctx)) && !Cfg.muteOrig(ctx)) AudioAttributes.USAGE_MEDIA else AudioAttributes.USAGE_ALARM   // Bluetooth: прямо в гарнитуру (A2DP) — слышно всегда; оригинал приглушается фокусом звука
        2 -> if (best(ctx) != null && !isBt(best(ctx))) AudioAttributes.USAGE_ALARM else AudioAttributes.USAGE_VOICE_COMMUNICATION
        else -> AudioAttributes.USAGE_MEDIA
    }

    /** Bluetooth: the volume of A2DP is ONE for all streams (absolute volume), so with the original muted (media = 0) the headset would be silent.
     *  The translation therefore goes through the call channel (SCO / LE audio) of the headset, which has its own volume. */
    fun isBt(d: AudioDeviceInfo?) = d != null && (d.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || d.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
        (Build.VERSION.SDK_INT >= 31 && d.type == AudioDeviceInfo.TYPE_BLE_HEADSET))
    fun commDevice(ctx: Context): AudioDeviceInfo? = if (Build.VERSION.SDK_INT >= 31)
        ctx.getSystemService(AudioManager::class.java).availableCommunicationDevices.firstOrNull {
            it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || it.type == AudioDeviceInfo.TYPE_BLE_HEADSET } else null
    fun target(ctx: Context): AudioDeviceInfo? { val b = best(ctx); return if (isBt(b) && Cfg.dubChannel(ctx) == 2) (commDevice(ctx) ?: b) else b }
    private var commOn = false
    private val hh = Handler(Looper.getMainLooper())
    private var offJob: Runnable? = null
    fun enterComm(ctx: Context) {
        offJob?.let { hh.removeCallbacks(it) }; offJob = null          // between phrases the link stays up (switching takes about a second)
        if (commOn || !isBt(best(ctx))) return
        val am = ctx.getSystemService(AudioManager::class.java)
        runCatching { am.mode = AudioManager.MODE_IN_COMMUNICATION }
        if (Build.VERSION.SDK_INT >= 31) commDevice(ctx)?.let { runCatching { am.setCommunicationDevice(it) } }
        commOn = true
    }
    fun leaveComm(ctx: Context) {
        if (!commOn) return
        offJob?.let { hh.removeCallbacks(it) }
        offJob = Runnable { leaveCommNow(ctx) }.also { hh.postDelayed(it, 30000) }
    }
    fun leaveCommNow(ctx: Context) {
        if (!commOn) return
        val am = ctx.getSystemService(AudioManager::class.java)
        if (Build.VERSION.SDK_INT >= 31) runCatching { am.clearCommunicationDevice() }
        runCatching { am.mode = AudioManager.MODE_NORMAL }
        commOn = false
    }

    fun watch(ctx: Context, onChange: () -> Unit): AudioDeviceCallback {
        val cb = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(d: Array<out AudioDeviceInfo>?) { onChange() }
            override fun onAudioDevicesRemoved(d: Array<out AudioDeviceInfo>?) { onChange() }
        }
        ctx.getSystemService(AudioManager::class.java).registerAudioDeviceCallback(cb, Handler(Looper.getMainLooper()))
        return cb
    }
    fun unwatch(ctx: Context, cb: AudioDeviceCallback?) {
        if (cb != null) runCatching { ctx.getSystemService(AudioManager::class.java).unregisterAudioDeviceCallback(cb) }
    }
}
