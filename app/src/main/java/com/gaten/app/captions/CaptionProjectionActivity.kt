package com.gaten.app.captions

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat

class CaptionProjectionActivity : ComponentActivity() {

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            requestProjection()
        } else {
            CaptionBus.update {
                it.copy(
                    sessionState = CaptionSessionState.ERROR,
                    interimText = "",
                    silenceDetected = false,
                    errorMessage = PERMISSION_DENIED_MESSAGE
                )
            }
            finish()
        }
    }

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) {
            LiveCaptionService.startMediaProjection(this, result.resultCode, data)
        } else {
            resetToIdle()
        }
        finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) return
        if (hasAudioCapturePermission()) {
            requestProjection()
        } else {
            permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    private fun hasAudioCapturePermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    private fun requestProjection() {
        val manager = getSystemService(MediaProjectionManager::class.java)
        if (manager == null) {
            resetToIdle()
            finish()
            return
        }
        try {
            projectionLauncher.launch(manager.createScreenCaptureIntent())
        } catch (_: ActivityNotFoundException) {
            resetToIdle()
            finish()
        }
    }

    private fun resetToIdle() {
        CaptionBus.update {
            it.copy(
                sessionState = CaptionSessionState.IDLE,
                interimText = "",
                silenceDetected = false,
                errorMessage = null
            )
        }
    }

    companion object {
        private const val PERMISSION_DENIED_MESSAGE = "Microphone permission is required for audio capture"

        fun launchStart(context: Context) {
            val intent = Intent(context, CaptionProjectionActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        }
    }
}
