package com.lazertag.ltarprobe

import android.Manifest
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.style.RelativeSizeSpan
import android.util.Log
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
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
    private lateinit var teamButton: Button
    private lateinit var teamButtonDefaultColors: ColorStateList
    private lateinit var gameButton: Button
    private lateinit var gameOverPopup: TextView
    private var gameOverDismissed = false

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

        // Team button (top right): "Choose Team" until picked, then "Team 1-3" or "Free for all". Every tap picks the next
        // one and writes it to the LTAR (MainActivity.requestSetTeam).
        teamButton = findViewById(R.id.teamButton)
        teamButtonDefaultColors = teamButton.textColors
        teamButton.setOnClickListener {
            val team = GunState.cycleTeam()
            MainActivity.requestSetTeam(this, team)
            refreshGameUi()
        }

        // the crosshair is where the player last fixed it
        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        overlay.setReticleFraction(prefs.getFloat(KEY_RETICLE_FX, 0.5f), prefs.getFloat(KEY_RETICLE_FY, 0.5f))
        overlay.onReticleFixed = { fx, fy ->
            prefs.edit().putFloat(KEY_RETICLE_FX, fx).putFloat(KEY_RETICLE_FY, fy).apply()
        }

        gameButton = findViewById(R.id.gameButton)
        gameOverPopup = findViewById(R.id.gameOverPopup)
        gameOverPopup.text = SpannableStringBuilder("Game over\nSwitch the LTAR off and on to play again").apply {
            // the hint is smaller than the headline
            setSpan(RelativeSizeSpan(0.4f), "Game over\n".length, length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        gameButton.setOnClickListener {
            if (GunState.gameState == GunState.GameState.IDLE) {
                val team = GunState.chosenTeam
                if (team == GunState.TEAM_NOT_CHOSEN) {
                    Toast.makeText(this, "Choose a team first", Toast.LENGTH_SHORT).show()
                } else {
                    MainActivity.requestStartGame(this, team)
                }
            } else {
                MainActivity.requestLeaveGame(this)
            }
        }
        gameOverPopup.setOnClickListener {
            gameOverDismissed = true
            gameOverPopup.visibility = View.GONE
        }
        refreshGameUi()
    }

    override fun onStart() {
        super.onStart()
        GunState.listener = this
        refreshGameUi() // the state may have moved on while this screen was not listening
    }

    /** "Start Game" / "Starting..." / "Leave Game" and the "Game over" popup, from [GunState]. */
    private fun refreshGameUi() {
        teamButton.text = GunState.teamLabel()
        // "Choose Team" keeps the button's own look; a picked team is shown in its colour, in bold
        val chosen = GunState.chosenTeam
        if (chosen == GunState.TEAM_NOT_CHOSEN) {
            teamButton.setTextColor(teamButtonDefaultColors)
            teamButton.setTypeface(Typeface.DEFAULT, Typeface.NORMAL)
        } else {
            teamButton.setTextColor(teamColor(chosen))
            teamButton.setTypeface(Typeface.DEFAULT, Typeface.BOLD)
        }
        // the team is picked between games only
        teamButton.isEnabled = GunState.gameState == GunState.GameState.IDLE
        when (GunState.gameState) {
            GunState.GameState.IDLE -> {
                gameButton.text = "Start Game"
                // not for a player who is out: his LTAR keeps reporting health 0 until it is switched off and on
                gameButton.isEnabled = GunState.canStartGame
            }
            GunState.GameState.STARTING -> {
                gameButton.text = "Starting..."
                gameButton.isEnabled = false
            }
            GunState.GameState.PLAYING -> {
                gameButton.text = "Leave Game"
                gameButton.isEnabled = true
            }
            GunState.GameState.OVER -> {
                // out of the game: no way back from here, and no Leave Game to press again
                gameButton.text = "Start Game"
                gameButton.isEnabled = false
            }
        }
        if (GunState.gameState != GunState.GameState.OVER) gameOverDismissed = false
        gameOverPopup.visibility =
            if (GunState.gameState == GunState.GameState.OVER && !gameOverDismissed) View.VISIBLE else View.GONE
    }

    override fun onGameStateChanged() {
        refreshGameUi()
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

    // The team the tagger reports is only read; what the HUD shows is the player's pick (the team button).
    override fun onTeamSyncing() {}

    override fun onTeamConfirmed(team: Int) {}

    override fun onTeamTimeout() {}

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

    /** Team 1 red, 2 blue, 3 green (the HUD's team colours), free for all purple. */
    private fun teamColor(team: Int): Int = when (team) {
        1 -> Color.parseColor("#FF4757")
        2 -> Color.parseColor("#3E8DFF")
        3 -> Color.parseColor("#38D97C")
        else -> Color.parseColor("#B05CFF") // free for all
    }

    companion object {
        private const val TAG = "LtarProbe"
        private const val PREFS = "hud"
        private const val KEY_RETICLE_FX = "reticle_fx"
        private const val KEY_RETICLE_FY = "reticle_fy"
    }
}
