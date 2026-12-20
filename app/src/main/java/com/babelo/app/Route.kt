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
        1 -> AudioAttributes.USAGE_ALARM
        2 -> if (best(ctx) != null) AudioAttributes.USAGE_ALARM else AudioAttributes.USAGE_VOICE_COMMUNICATION
        else -> AudioAttributes.USAGE_MEDIA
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
