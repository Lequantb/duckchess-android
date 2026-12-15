package com.duckchess.live.service

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle

/**
 * Translucent trampoline Activity that acquires a fresh MediaProjection token
 * (can be launched from LiveMainActivity OR directly from FloatingHudView over another app).
 */
class ProjectionRequestActivity : Activity() {
    private var requestLaunched = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestLaunched = savedInstanceState?.getBoolean(KEY_REQUEST_LAUNCHED, false) ?: false
        if (requestLaunched) {
            return
        }
        val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
        if (mgr == null) {
            finish()
            return
        }
        val captureIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            mgr.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            mgr.createScreenCaptureIntent()
        }
        requestLaunched = true
        @Suppress("DEPRECATION")
        startActivityForResult(captureIntent, REQ_CAPTURE)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_REQUEST_LAUNCHED, requestLaunched)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_CAPTURE && resultCode == RESULT_OK && data != null) {
            val svc = Intent(this, LiveAnalyzerService::class.java).apply {
                action = LiveAnalyzerService.ACTION_START_PROJECTION
                putExtra(LiveAnalyzerService.EXTRA_RESULT_CODE, resultCode)
                putExtra(LiveAnalyzerService.EXTRA_RESULT_DATA, data)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(svc)
            } else {
                startService(svc)
            }
        }
        finish()
    }

    companion object {
        private const val REQ_CAPTURE = 4102
        private const val KEY_REQUEST_LAUNCHED = "key_projection_request_launched"

        fun launch(context: Context) {
            val i = Intent(context, ProjectionRequestActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(i)
        }
    }
}
