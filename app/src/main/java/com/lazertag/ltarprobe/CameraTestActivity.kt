package com.lazertag.ltarprobe

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.util.Log
import android.view.WindowManager
import android.widget.Button
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat

/**
 * Standalone camera-HUD prototype, deliberately kept separate from MainActivity.
 * Launched from MainActivity's "Camera HUD Test" button WITHOUT finishing
 * MainActivity, so its TX/decode threads (plain Kotlin threads, not tied to
 * Activity lifecycle) keep running underneath while this screen is open -
 * that's the whole point: watch `adb logcat -s LtarProbe:D` for TX latency /
 * decode errors while this is on screen to see whether the camera preview
 * causes any real interference on this device's weak triple-core hardware -
 * confirmed clean 2026-09-04 (real fire/shield/ammo activity, zero glitches).
 *
 * Registers as the sole GunState.listener while visible so the overlay
 * reflects the real link (health/ammo/shield/team/fire), not simulated data.
 */
class CameraTestActivity : ComponentActivity(), GunStateListener {

    private lateinit var previewView: PreviewView
    private lateinit var statusText: TextView
    private lateinit var overlay: ReticleOverlayView

    private val requestCameraPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) startCamera() else {
            statusText.text = "camera: permission denied"
            Log.w(TAG, "CAMERA permission denied")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_camera_test)

        // Same reasoning as MainActivity: this is the screen that's actually up
        // during a real game, so it's the one that most needs to survive a
        // screen timeout without the mic getting silenced.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        previewView = findViewById(R.id.previewView)
        statusText = findViewById(R.id.cameraStatusText)
        overlay = findViewById(R.id.reticleOverlay)
        findViewById<Button>(R.id.cameraCloseButton).setOnClickListener { finish() }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            == PackageManager.PERMISSION_GRANTED
        ) {
            startCamera()
        } else {
            requestCameraPermission.launch(Manifest.permission.CAMERA)
        }

        // Prime the overlay with whatever GunState already has (e.g. reopening
        // this screen mid-game shouldn't reset to a blank HUD).
        overlay.updateStats(GunState.health, GunState.ammo, GunState.shieldActive, GunState.shieldPool, hit = false)

        // Retry the team poll on every open, not just when team is still
        // completely unknown - confirmed live 2026-09-04 that once a poll goes
        // unanswered (team stuck on SYNCING, or on NONE after the timeout
        // below), closing and reopening this screen never retried it, and a
        // genuinely new game starting didn't visibly help either. GunState's
        // own 3s debounce (in onGameStartDetected) still prevents spamming the
        // link if this fires right after a poll already went out.
        // Sets the overlay directly rather than relying on GunState's posted
        // listener callback, since `listener` isn't assigned until onStart (a
        // moment after this runs) - see onStart below.
        if (GunState.onGameStartDetected()) {
            overlay.setTeamSyncing()
            MainActivity.pollTeam(this)
        } else {
            when (GunState.team) {
                GunState.TEAM_SYNCING -> overlay.setTeamSyncing()
                GunState.TEAM_NONE -> overlay.setTeamNone()
                GunState.TEAM_UNKNOWN -> {}
                else -> overlay.setTeam(GunState.team)
            }
        }
    }

    override fun onStart() {
        super.onStart()
        GunState.listener = this
    }

    override fun onStop() {
        super.onStop()
        if (GunState.listener === this) GunState.listener = null
    }

    override fun onStatsUpdated(hit: Boolean) {
        overlay.updateStats(GunState.health, GunState.ammo, GunState.shieldActive, GunState.shieldPool, hit)
    }

    override fun onFired() {
        overlay.playFire()
    }

    override fun onTeamSyncing() {
        overlay.setTeamSyncing()
    }

    override fun onTeamConfirmed(team: Int) {
        overlay.setTeam(team)
    }

    override fun onTeamTimeout() {
        overlay.setTeamNone()
    }

    private fun startCamera() {
        statusText.text = "camera: starting..."
        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener({
            val provider = providerFuture.get()
            val preview = Preview.Builder().build().also {
                it.setSurfaceProvider(previewView.surfaceProvider)
            }
            // Deliberately rear-only, never front - this is a sight that looks
            // down the gun's barrel, a front camera makes no sense here and
            // must never be added as a toggle/fallback (confirmed by user
            // 2026-09-04).
            val selector = CameraSelector.DEFAULT_BACK_CAMERA
            try {
                provider.unbindAll()
                provider.bindToLifecycle(this, selector, preview)
                statusText.text = "camera: live (rear)"
                Log.d(TAG, "CameraX bound, preview live")
            } catch (e: Exception) {
                statusText.text = "camera: bind failed - ${e.message}"
                Log.e(TAG, "CameraX bind failed", e)
            }
        }, ContextCompat.getMainExecutor(this))
    }

    companion object {
        private const val TAG = "LtarProbe"
    }
}
