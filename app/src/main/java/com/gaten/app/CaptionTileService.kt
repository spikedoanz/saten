package com.gaten.app

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.text.TextUtils
import android.widget.Toast
import com.gaten.app.captions.CaptionBus
import com.gaten.app.captions.CaptionProjectionActivity
import com.gaten.app.captions.CaptionSessionState
import com.gaten.app.captions.LiveCaptionService

class CaptionTileService : TileService() {

    override fun onTileAdded() {
        super.onTileAdded()
        setTileAdded(this, true)
    }

    override fun onTileRemoved() {
        super.onTileRemoved()
        setTileAdded(this, false)
    }

    override fun onClick() {
        super.onClick()
        if (LiveCaptionService.isRunning()) {
            LiveCaptionService.stop(this)
            updateTileState()
            return
        }
        if (!isAccessibilityServiceEnabled(this)) {
            Toast.makeText(
                this,
                getString(R.string.toast_turn_on_caption_accessibility),
                Toast.LENGTH_LONG
            ).show()
            openCaptionSettings()
            return
        }
        launchCaptionStart()
    }

    override fun onStartListening() {
        super.onStartListening()
        setTileAdded(this, true)
        updateTileState()
    }

    private fun launchCaptionStart() {
        val intent = Intent(this, CaptionProjectionActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        launchAndCollapse(intent, REQUEST_START)
    }

    private fun openCaptionSettings() {
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            putExtra(MainActivity.EXTRA_SETTINGS_PAGE, SETTINGS_PAGE_CAPTIONS)
        }
        launchAndCollapse(intent, REQUEST_SETTINGS)
    }

    private fun launchAndCollapse(intent: Intent, requestCode: Int) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pendingIntent = PendingIntent.getActivity(
                this,
                requestCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            startActivityAndCollapse(pendingIntent)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }

    private fun updateTileState() {
        val tile = qsTile ?: return
        val running = LiveCaptionService.isRunning()
        val accessibilityEnabled = isAccessibilityServiceEnabled(this)

        tile.state = if (running) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = getString(R.string.caption_tile_label)
        tile.subtitle = getString(
            when {
                running && CaptionBus.state.value.sessionState == CaptionSessionState.PAUSED ->
                    R.string.caption_tile_subtitle_paused
                running -> R.string.caption_tile_subtitle_active
                accessibilityEnabled -> R.string.tile_subtitle_ready
                else -> R.string.tile_subtitle_setup_needed
            }
        )
        tile.updateTile()
    }

    companion object {
        private const val PREFS_NAME = "gaten_settings"
        private const val KEY_CAPTION_TILE_ADDED = "caption_tile_added"
        private const val SETTINGS_PAGE_CAPTIONS = "captions"
        private const val REQUEST_START = 101
        private const val REQUEST_SETTINGS = 102

        fun isTileAdded(context: Context): Boolean =
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_CAPTION_TILE_ADDED, false)

        fun setTileAdded(context: Context, added: Boolean) {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_CAPTION_TILE_ADDED, added)
                .apply()
        }

        fun isAccessibilityServiceEnabled(context: Context): Boolean {
            val expected = ComponentName(context, GatenAccessibilityService::class.java)
            val enabled = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: return false
            val services = TextUtils.SimpleStringSplitter(':')
            services.setString(enabled)
            while (services.hasNext()) {
                if (ComponentName.unflattenFromString(services.next()) == expected) return true
            }
            return false
        }
    }
}
