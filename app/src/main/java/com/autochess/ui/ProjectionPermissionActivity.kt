package com.autochess.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.autochess.service.AutoPlayRuntime
import com.autochess.service.ScreenCaptureService

/**
 * Transparent 1-frame activity used to request Android's MediaProjection full-display capture
 * consent cleanly right on top of Chess.com when the user taps "Yes, Auto-Play".
 */
class ProjectionPermissionActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_START_AUTO_PLAY = "start_auto_play"
    }

    private var startAutoPlayImmediately = true

    private val captureLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            AutoPlayRuntime.isAwaitingProjectionConsent = false
            val data: Intent? = result.data
            if (result.resultCode == Activity.RESULT_OK && data != null) {
                ScreenCaptureService.initProjection(
                    context = this,
                    resultCode = result.resultCode,
                    data = data,
                    startImmediately = startAutoPlayImmediately
                )
            }
            finish()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        startAutoPlayImmediately = intent.getBooleanExtra(EXTRA_START_AUTO_PLAY, true)
        AutoPlayRuntime.isAwaitingProjectionConsent = true

        val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val captureIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            // Request default full-display capture so capture coordinates map 1:1 to display touch space.
            mgr.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            mgr.createScreenCaptureIntent()
        }
        captureLauncher.launch(captureIntent)
    }

    override fun onDestroy() {
        AutoPlayRuntime.isAwaitingProjectionConsent = false
        super.onDestroy()
    }
}
