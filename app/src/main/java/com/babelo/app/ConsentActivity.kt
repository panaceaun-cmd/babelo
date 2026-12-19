package com.babelo.app

import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle

/**
 * Invisible (transparent) host for Android's own "share screen" window, so that window appears
 * directly over the video with nothing of Super Translation Panacea around it. The window's text and buttons are Android's.
 */
class ConsentActivity : Activity() {
    override fun onCreate(s: Bundle?) {
        super.onCreate(s)
        val mp = getSystemService(MediaProjectionManager::class.java)
        val i = if (Build.VERSION.SDK_INT >= 34) mp.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
                else mp.createScreenCaptureIntent()
        startActivityForResult(i, 1)
    }

    override fun onActivityResult(rq: Int, rc: Int, d: Intent?) {
        if (rc == RESULT_OK) {
            TranslateService.projectionCode = rc; TranslateService.projectionData = d
            startForegroundService(Intent(this, TranslateService::class.java).setAction(TranslateService.ACTION_START))
        }
        finish()
        overridePendingTransition(0, 0)
    }
}
