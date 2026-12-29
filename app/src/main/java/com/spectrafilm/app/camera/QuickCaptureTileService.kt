/*
 * Spektrafilm for Android — Quick Settings Tile for instant camera capture. GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * Launches MainActivity directly into CameraScreen (skipping the Lightbox home screen on both
 * cold start and warm resume) while preserving LightboxRoute beneath CameraRoute so Back still
 * returns to the Lightbox cleanly.
 */
package com.spectrafilm.app.camera

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.spectrafilm.app.LauncherShortcut
import com.spectrafilm.app.MainActivity
import com.spectrafilm.app.R

class QuickCaptureTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        val tile = qsTile ?: return
        tile.state = Tile.STATE_INACTIVE
        tile.label = getString(R.string.qs_tile_quick_capture_label)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = getString(R.string.qs_tile_quick_capture_subtitle)
        }
        tile.updateTile()
    }

    override fun onClick() {
        super.onClick()
        val launch = Runnable { launchQuickCapture() }
        if (isLocked) {
            unlockAndRun(launch)
        } else {
            launch.run()
        }
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    private fun launchQuickCapture() {
        val intent = Intent(this, MainActivity::class.java).apply {
            action = LauncherShortcut.QUICK_CAPTURE.action
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pendingIntent = PendingIntent.getActivity(
                this,
                REQUEST_CODE_QUICK_CAPTURE,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            startActivityAndCollapse(pendingIntent)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }

    companion object {
        private const val REQUEST_CODE_QUICK_CAPTURE = 0x4752
    }
}
