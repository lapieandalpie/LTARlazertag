package com.lazertag.ltarprobe

import android.Manifest
import android.animation.ValueAnimator
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.concurrent.thread
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sin

// Live AFSK RX/TX probe for the LTAR "Smart Device" protocol - see CLAUDE_DISCOVERED.md
// for the reverse-engineered spec this is built against. Two independent halves: Live
// Decode (RX, needs RECORD_AUDIO) turns the mic input into framed blocks via
// AfskDecoder + SmartDeviceProtocolDecoder; TX Idle Tone plays a continuous mark
// carrier on the LEFT channel (confirmed 2026-08-30 to be the gun's real data-in
// channel - RIGHT drives its speaker instead) and is what makes the gun proactively
// start talking at all - see CLAUDE_CHANGES.md for the full breakthrough writeup.
// decodeLoop() auto-detects a CHALLENGE-CODE block and transmits the correct
// CHALLENGE-RESPONSE back, completing the real auth handshake.
class MainActivity : Activity() {

    private val sampleRate = 48000
    private val channelConfig = AudioFormat.CHANNEL_IN_MONO
    private val audioFormat = AudioFormat.ENCODING_PCM_16BIT

    @Volatile private var decoding = false
    private var decodeThread: Thread? = null

    @Volatile private var transmitting = false
    private var txThread: Thread? = null
    private val txQueueLock = Object()
    private val txQueue = ArrayDeque<Int>() // pending bits (0/1); empty = send idle mark
    private val txStatsLock = Object()
    private var txFramesWritten = 0L
    private var txLastLatencyLogMs = 0L
    private var previousMusicVolume: Int? = null
    @Volatile private var keepAliveEnabled = true
    @Volatile private var autoAuthEnabled = true
    @Volatile private var armedHostGameData: List<Int>? = null
    @Volatile private var armedHostGameAfterWarmupData: List<Int>? = null
    @Volatile private var armedBlockAfterAuth: List<Int>? = null
    // Set by sendHostGameData() right after WRITE-GAME; cleared (and CHANGE-MODE
    // [40 44] sent) on the first GAME-CONTENTS (0x22) reply to the follow-up
    // READ-GAME - see the 2026-09-07 forum-lead section in CLAUDE_DISCOVERED.md.
    @Volatile private var pendingGameContentsConfirm = false
    @Volatile private var lastTaggerStatusData: List<Int>? = null
    private val hostGameSweepLock = Object()
    private val armedHostGameSweepData = ArrayDeque<List<Int>>()
    @Volatile private var verboseByteLogging = false
    private var wakeLock: PowerManager.WakeLock? = null
    @Volatile private var sessionFileLoggingEnabled = false
    // Gates the raw-capture ring buffers, peak/stats readout, and in-memory
    // logText rebuild - all real per-sample/per-call overhead on the decode
    // hot path that only ever fed debug UI now hidden by default. Off for
    // lean live-gameplay operation; flip on for a future debugging session
    // that needs CAPTURE_START or the on-screen log/level meter.
    @Volatile private var debugUiEnabled = false
    // Square wave at full level is the default: NovaCoil found that an LTAR decodes ONLY that on the left channel (a sine or
    // a lower level is "not understood"). With the old sine default this app got 1 reply to 17 keep-alives, 10 team
    // reads and 9 WRITE-GAMEs in one test, 2026-10-31. ACTION_DISABLE_SQUARE_WAVE still switches back to the sine.
    @Volatile private var squareWaveEnabled = true
    @Volatile private var autoLaunchedHud = false
    @Volatile private var autoSentChangeMode = false
    @Volatile private var autoChangeModeEnabled = false
    private val uiHandler = Handler(Looper.getMainLooper())
    private var connectStartMs = 0L
    private var connectTicker: Runnable? = null
    private var connectPulse: ValueAnimator? = null
    private var sessionLogWriter: java.io.FileWriter? = null
    private val sessionLogLock = Object()
    @Volatile private var sessionWarmupEnabled = false
    @Volatile private var sessionWarmupAuthenticated = false
    @Volatile private var sessionWarmupLastMs = 0L
    @Volatile private var sessionWarmupSuspendUntilMs = 0L
    private var sessionWarmupUser0 = 0x00

    // --- Synchronized TX/RX raw PCM capture (diagnostic only, adb-triggered) ---
    // Ring buffers hold the last CAPTURE_BEFORE_SEC continuously (updated whenever
    // Live Decode / TX are running, capture armed or not) so CAPTURE_START gets "before"
    // data for free; the "after" buffers are only allocated while a capture is armed.
    // See CLAUDE_CHANGES.md 2026-09-01 for why (isolating whether replies are being
    // missed due to TX/RX self-interference vs never arriving at all).
    private val captureLock = Object()
    @Volatile private var captureActive = false
    private var captureStartWallMs = 0L
    private var activeRecord: AudioRecord? = null
    private var activeTrack: AudioTrack? = null

    private val rxRing = ShortArray((sampleRate * CAPTURE_BEFORE_SEC).toInt())
    private var rxRingPos = 0
    private var rxRingCount = 0L
    private val txRing = ShortArray((sampleRate * CAPTURE_BEFORE_SEC).toInt() * 2)
    private var txRingPos = 0
    private var txRingCount = 0L

    private var rxAfter: ShortArray? = null
    private var rxAfterPos = 0
    private var txAfter: ShortArray? = null
    private var txAfterPos = 0

    private lateinit var jackDetector: LtarDetector
    @Volatile private var jackState = JackState.NONE

    // Game control from the HUD. Nothing is sent to the LTAR before it has been authenticated: CHANGE-MODE before the
    // challenge handshake makes the gun shut down (see CLAUDE_DISCOVERED.md).
    @Volatile private var authenticated = false
    @Volatile private var awaitingGameWrite = false
    @Volatile private var loadAmmoOnPlaying = false
    @Volatile private var teamPollTries = 0

    private lateinit var statusText: TextView
    private lateinit var levelText: TextView
    private lateinit var decodeToggleButton: Button
    private lateinit var statsText: TextView
    private lateinit var logScrollView: ScrollView
    private lateinit var logText: TextView
    private lateinit var txToggleButton: Button
    private lateinit var commandInput: EditText
    private lateinit var sendCommandButton: Button

    private val commandReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                ACTION_SEND_BLOCK -> {
                    val hex = intent.getStringExtra("hex") ?: return
                    val bytes = parseHexBytes(hex)
                    if (bytes.isNullOrEmpty()) {
                        appendLogLine("TX  invalid hex from broadcast: \"$hex\"")
                    } else {
                        sendBlock(bytes[0], bytes.drop(1))
                    }
                }
                ACTION_START_TX -> if (!transmitting) startTx()
                ACTION_STOP_TX -> if (transmitting) stopTx()
                ACTION_START_DECODE -> if (!decoding) requestPermissionAndStartDecode()
                ACTION_STOP_DECODE -> if (decoding) stopLiveDecode()
                ACTION_CAPTURE_START -> {
                    // Ring buffers only fill while debugUiEnabled is on (see the
                    // decode/TX loops) - a capture with it off would just save
                    // empty/stale data, so make sure it's on before starting.
                    debugUiEnabled = true
                    startCapture()
                }
                ACTION_PAUSE_KEEPALIVE -> setKeepAliveEnabled(false)
                ACTION_RESUME_KEEPALIVE -> setKeepAliveEnabled(true)
                ACTION_PAUSE_AUTO_AUTH -> setAutoAuthEnabled(false)
                ACTION_RESUME_AUTO_AUTH -> setAutoAuthEnabled(true)
                ACTION_START_SESSION_WARMUP -> setSessionWarmupEnabled(true)
                ACTION_STOP_SESSION_WARMUP -> setSessionWarmupEnabled(false)
                ACTION_ARM_HOST_GAME -> armHostGame(intent.getStringExtra("game"))
                ACTION_ARM_HOST_GAME_AFTER_WARMUP_ACK -> armHostGameAfterWarmupAck(intent.getStringExtra("game"))
                ACTION_ARM_HOST_GAME_BDATA12_SWEEP -> armHostGameBData12Sweep()
                ACTION_DISARM_HOST_GAME -> disarmHostGame()
                ACTION_SEND_HOST_GAME -> sendHostGame(intent.getStringExtra("game"))
                ACTION_ARM_BLOCK_AFTER_AUTH -> armBlockAfterAuth(intent.getStringExtra("hex"))
                ACTION_ENABLE_VERBOSE_DECODE_LOG -> { verboseByteLogging = true; appendLogLine("TX  verbose BYTE/FRAMING ERROR logging enabled") }
                ACTION_DISABLE_VERBOSE_DECODE_LOG -> { verboseByteLogging = false; appendLogLine("TX  verbose BYTE/FRAMING ERROR logging disabled") }
                ACTION_ENABLE_SESSION_FILE_LOG -> { sessionFileLoggingEnabled = true; appendLogLine("TX  session_log.txt file logging enabled") }
                ACTION_DISABLE_SESSION_FILE_LOG -> { appendLogLine("TX  session_log.txt file logging disabled"); sessionFileLoggingEnabled = false }
                ACTION_ENABLE_DEBUG_UI -> { debugUiEnabled = true; appendLogLine("TX  debug UI (log/level/capture) enabled") }
                ACTION_DISABLE_DEBUG_UI -> { appendLogLine("TX  debug UI (log/level/capture) disabled"); debugUiEnabled = false }
                ACTION_ENABLE_SQUARE_WAVE -> { squareWaveEnabled = true; appendLogLine("TX  square wave enabled"); restartTxIfRunning() }
                ACTION_DISABLE_SQUARE_WAVE -> { squareWaveEnabled = false; appendLogLine("TX  square wave disabled (back to sine)"); restartTxIfRunning() }
                ACTION_START_GAME -> startGame(intent.getIntExtra("team", GunState.TEAM_NOT_CHOSEN))
                ACTION_LEAVE_GAME -> leaveGame()
                ACTION_SET_TEAM -> writeTeam(intent.getIntExtra("team", GunState.TEAM_NOT_CHOSEN))
                ACTION_ENABLE_AUTO_CHANGE_MODE -> { autoChangeModeEnabled = true; appendLogLine("TX  auto CHANGE-MODE=01 enabled") }
                ACTION_DISABLE_AUTO_CHANGE_MODE -> { appendLogLine("TX  auto CHANGE-MODE=01 disabled"); autoChangeModeEnabled = false }
            }
        }
    }

    companion object {
        private const val RECORD_AUDIO_REQUEST_CODE = 42
        private const val TAG = "LtarProbe"
        private const val MAX_LOG_LINES = 200
        private const val KEEP_ALIVE_INTERVAL_MS = 30_000L
        private const val SESSION_WARMUP_INTERVAL_MS = 10_000L
        private const val CAPTURE_BEFORE_SEC = 1.0
        private const val CAPTURE_AFTER_MS = 90000L

        // adb-triggerable hooks, e.g.:
        //   adb shell am broadcast -a com.lazertag.ltarprobe.SEND_BLOCK --es hex "E0 01"
        //   adb shell am broadcast -a com.lazertag.ltarprobe.START_TX
        //   adb shell am broadcast -a com.lazertag.ltarprobe.STOP_TX
        //   adb shell am broadcast -a com.lazertag.ltarprobe.START_DECODE
        //   adb shell am broadcast -a com.lazertag.ltarprobe.STOP_DECODE
        //   adb shell am broadcast -a com.lazertag.ltarprobe.CAPTURE_START
        //   adb shell am broadcast -a com.lazertag.ltarprobe.PAUSE_KEEPALIVE
        //   adb shell am broadcast -a com.lazertag.ltarprobe.RESUME_KEEPALIVE
        //   adb shell am broadcast -a com.lazertag.ltarprobe.PAUSE_AUTO_AUTH
        //   adb shell am broadcast -a com.lazertag.ltarprobe.RESUME_AUTO_AUTH
        //   adb shell am broadcast -a com.lazertag.ltarprobe.START_SESSION_WARMUP
        //   adb shell am broadcast -a com.lazertag.ltarprobe.STOP_SESSION_WARMUP
        //   adb shell am broadcast -a com.lazertag.ltarprobe.ARM_HOST_GAME
        //   adb shell am broadcast -a com.lazertag.ltarprobe.ARM_HOST_GAME_AFTER_WARMUP_ACK
        //   adb shell am broadcast -a com.lazertag.ltarprobe.ARM_HOST_GAME_BDATA12_SWEEP
        //   adb shell am broadcast -a com.lazertag.ltarprobe.DISARM_HOST_GAME
        //   adb shell am broadcast -a com.lazertag.ltarprobe.SEND_HOST_GAME
        //   adb shell am broadcast -a com.lazertag.ltarprobe.SEND_HOST_GAME --es game "01050AFFFF0A000001001E000000000000"
        //   adb shell am broadcast -a com.lazertag.ltarprobe.ARM_BLOCK_AFTER_AUTH --es hex "E0 01"
        // Lets automation drive the app directly instead of simulating UI taps.
        private const val ACTION_SEND_BLOCK = "com.lazertag.ltarprobe.SEND_BLOCK"
        private const val ACTION_START_TX = "com.lazertag.ltarprobe.START_TX"
        private const val ACTION_STOP_TX = "com.lazertag.ltarprobe.STOP_TX"
        private const val ACTION_START_DECODE = "com.lazertag.ltarprobe.START_DECODE"
        private const val ACTION_STOP_DECODE = "com.lazertag.ltarprobe.STOP_DECODE"
        private const val ACTION_CAPTURE_START = "com.lazertag.ltarprobe.CAPTURE_START"
        private const val ACTION_PAUSE_KEEPALIVE = "com.lazertag.ltarprobe.PAUSE_KEEPALIVE"
        private const val ACTION_RESUME_KEEPALIVE = "com.lazertag.ltarprobe.RESUME_KEEPALIVE"
        private const val ACTION_PAUSE_AUTO_AUTH = "com.lazertag.ltarprobe.PAUSE_AUTO_AUTH"
        private const val ACTION_RESUME_AUTO_AUTH = "com.lazertag.ltarprobe.RESUME_AUTO_AUTH"
        private const val ACTION_START_SESSION_WARMUP = "com.lazertag.ltarprobe.START_SESSION_WARMUP"
        private const val ACTION_STOP_SESSION_WARMUP = "com.lazertag.ltarprobe.STOP_SESSION_WARMUP"
        private const val ACTION_ARM_HOST_GAME = "com.lazertag.ltarprobe.ARM_HOST_GAME"
        private const val ACTION_ARM_HOST_GAME_AFTER_WARMUP_ACK = "com.lazertag.ltarprobe.ARM_HOST_GAME_AFTER_WARMUP_ACK"
        private const val ACTION_ARM_HOST_GAME_BDATA12_SWEEP = "com.lazertag.ltarprobe.ARM_HOST_GAME_BDATA12_SWEEP"
        private const val ACTION_DISARM_HOST_GAME = "com.lazertag.ltarprobe.DISARM_HOST_GAME"
        private const val ACTION_SEND_HOST_GAME = "com.lazertag.ltarprobe.SEND_HOST_GAME"
        private const val ACTION_ARM_BLOCK_AFTER_AUTH = "com.lazertag.ltarprobe.ARM_BLOCK_AFTER_AUTH"
        private const val ACTION_ENABLE_VERBOSE_DECODE_LOG = "com.lazertag.ltarprobe.ENABLE_VERBOSE_DECODE_LOG"
        private const val ACTION_DISABLE_VERBOSE_DECODE_LOG = "com.lazertag.ltarprobe.DISABLE_VERBOSE_DECODE_LOG"
        private const val ACTION_ENABLE_SESSION_FILE_LOG = "com.lazertag.ltarprobe.ENABLE_SESSION_FILE_LOG"
        private const val ACTION_DISABLE_SESSION_FILE_LOG = "com.lazertag.ltarprobe.DISABLE_SESSION_FILE_LOG"
        private const val ACTION_ENABLE_DEBUG_UI = "com.lazertag.ltarprobe.ENABLE_DEBUG_UI"
        private const val ACTION_DISABLE_DEBUG_UI = "com.lazertag.ltarprobe.DISABLE_DEBUG_UI"
        private const val ACTION_ENABLE_SQUARE_WAVE = "com.lazertag.ltarprobe.ENABLE_SQUARE_WAVE"
        private const val ACTION_DISABLE_SQUARE_WAVE = "com.lazertag.ltarprobe.DISABLE_SQUARE_WAVE"
        private const val ACTION_ENABLE_AUTO_CHANGE_MODE = "com.lazertag.ltarprobe.ENABLE_AUTO_CHANGE_MODE"
        private const val ACTION_DISABLE_AUTO_CHANGE_MODE = "com.lazertag.ltarprobe.DISABLE_AUTO_CHANGE_MODE"

        /**
         * Lets CameraTestActivity (which has no TX pipeline of its own) request a
         * team poll via the same broadcast mechanism used for adb automation,
         * rather than only relying on the one-shot MODE-CHANGED [50 10] game-start
         * detection - that block only fires during an actual start-game sequence,
         * so a HUD screen opened against an already-in-progress game (confirmed
         * live 2026-09-04: "team sync never happened") would otherwise never poll.
         */
        fun pollTeam(context: Context) {
            val intent = Intent(ACTION_SEND_BLOCK).apply {
                putExtra("hex", "A0 19")
                `package` = context.packageName
            }
            context.sendBroadcast(intent)
        }

        /** HUD "Start Game": the LTAR plays a game for [team] (1-3). */
        fun requestStartGame(context: Context, team: Int) {
            context.sendBroadcast(Intent(ACTION_START_GAME).apply {
                putExtra("team", team)
                `package` = context.packageName
            })
        }

        /** HUD "Leave Game". */
        fun requestLeaveGame(context: Context) {
            context.sendBroadcast(Intent(ACTION_LEAVE_GAME).apply { `package` = context.packageName })
        }

        /** HUD team button: write the picked team (0 = free for all, 1-3) to the LTAR. */
        fun requestSetTeam(context: Context, team: Int) {
            context.sendBroadcast(Intent(ACTION_SET_TEAM).apply {
                putExtra("team", team)
                `package` = context.packageName
            })
        }

        private const val ACTION_START_GAME = "com.lazertag.ltarprobe.START_GAME"
        private const val ACTION_LEAVE_GAME = "com.lazertag.ltarprobe.LEAVE_GAME"
        private const val ACTION_SET_TEAM = "com.lazertag.ltarprobe.SET_TEAM"

        /**
         * WRITE-GAME is sent again when the LTAR has not answered after this long, up to this many times: replies on this
         * link are not reliable (an unanswered challenge silences the LTAR for ~20 s, NovaCoil found), and the start only
         * follows an answer - starting without one would start an EMPTY game with 0 health (NovaCoil docs/ltar.md).
         */
        private const val GAME_WRITE_RETRY_MS = 4_000L
        private const val GAME_WRITE_MAX_ATTEMPTS = 3

        /** After the start command: how long to wait for the LTAR to report "playing" before giving up. */
        private const val START_TIMEOUT_MS = 15_000L
        private const val MODE_POLL_FIRST_MS = 500L
        private const val MODE_POLL_MS = 4_000L
        private const val TAKE_OUT_STEP_MS = 700L
        private const val TAKE_OUT_MAX_HITS = 8
        private const val WAKE_ASK_FIRST_MS = 1_000L
        private const val WAKE_ASK_MS = 3_000L
        private const val TEAM_POLL_FIRST_MS = 1_500L
        private const val TEAM_POLL_EVERY_MS = 4_000L
        private const val TEAM_POLL_MAX_TRIES = 8

        /**
         * The 17 WRITE-GAME bytes of a game the LTAR accepts, copied from what NovaCoil reads back from a trigger-started
         * LTAR (docs/ltar.md there): free-for-all, unlimited time (FF), 10 health, unlimited reloads (FF FF), 30 s shield,
         * clip 10. The player ID is team << 3 - a player number in it is refused (our old default sent 0x01 and got
         * COMMAND-RESULT [C2 06]). No countdown, no team masks.
         */
        private fun gameBytes(team: Int): List<Int> {
            // Free for all (0) is played in slot 1, as NovaCoil does ("free-for-all plays as team 1"): the one setup known to start.
            val slot = if (team in 1..3) team else 1
            return listOf(
                0x00, 0xFF, 0x0A, 0xFF, 0xFF, 0x1E, 0x00, 0x00, 0x00, 0x01, 0x0A, 0x0A,
                slot shl 3, 0x00, 0x00, 0x00, 0x00,
            )
        }

        /** CHANGE-MODE data: start the written game at once (mode 4 / state 1, flags 0x10 = free-for-all). */
        private val START_MODE = listOf(0x41, 0x10)

        // Not used any more: CHANGE-MODE [20 00] does take the LTAR back to setup (GAME-MODE [20 00], measured 2026-10-31), but
        // "Leave Game" must not do that - see leaveGame(). (E0 02 switches the LTAR off: never send it.)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        // Without this, the screen times out while docked in the cradle (nothing
        // touches the touchscreen mid-game), and Android's foreground-only
        // RECORD_AUDIO app-op then silences the mic even though the decode loop
        // (held alive by the PARTIAL_WAKE_LOCK below) keeps running - confirmed
        // via "App op 27 missing, silencing record" in logcat, 2026-09-06.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        statusText = findViewById(R.id.statusText)
        levelText = findViewById(R.id.levelText)
        decodeToggleButton = findViewById(R.id.decodeToggleButton)
        statsText = findViewById(R.id.statsText)
        logScrollView = findViewById(R.id.logScrollView)
        logText = findViewById(R.id.logText)
        txToggleButton = findViewById(R.id.txToggleButton)
        commandInput = findViewById(R.id.commandInput)
        sendCommandButton = findViewById(R.id.sendCommandButton)

        // after "Close" in the HUD, tapping the status text brings it back
        statusText.setOnClickListener { if (jackState == JackState.LTAR) launchHud() }
        decodeToggleButton.setOnClickListener {
            if (decoding) stopLiveDecode() else requestPermissionAndStartDecode()
        }
        txToggleButton.setOnClickListener {
            if (transmitting) stopTx() else startTx()
        }
        sendCommandButton.setOnClickListener {
            val bytes = parseHexBytes(commandInput.text.toString())
            if (bytes.isNullOrEmpty()) {
                appendLogLine("TX  invalid hex - enter e.g. \"C0 08 01\" (type, then data bytes)")
            } else {
                sendBlock(bytes[0], bytes.drop(1))
            }
        }
        val filter = IntentFilter().apply {
            addAction(ACTION_SEND_BLOCK)
            addAction(ACTION_START_TX)
            addAction(ACTION_STOP_TX)
            addAction(ACTION_START_DECODE)
            addAction(ACTION_STOP_DECODE)
            addAction(ACTION_CAPTURE_START)
            addAction(ACTION_PAUSE_KEEPALIVE)
            addAction(ACTION_RESUME_KEEPALIVE)
            addAction(ACTION_PAUSE_AUTO_AUTH)
            addAction(ACTION_RESUME_AUTO_AUTH)
            addAction(ACTION_START_SESSION_WARMUP)
            addAction(ACTION_STOP_SESSION_WARMUP)
            addAction(ACTION_ARM_HOST_GAME)
            addAction(ACTION_ARM_HOST_GAME_AFTER_WARMUP_ACK)
            addAction(ACTION_ARM_HOST_GAME_BDATA12_SWEEP)
            addAction(ACTION_DISARM_HOST_GAME)
            addAction(ACTION_SEND_HOST_GAME)
            addAction(ACTION_ARM_BLOCK_AFTER_AUTH)
            addAction(ACTION_ENABLE_VERBOSE_DECODE_LOG)
            addAction(ACTION_DISABLE_VERBOSE_DECODE_LOG)
            addAction(ACTION_ENABLE_SESSION_FILE_LOG)
            addAction(ACTION_DISABLE_SESSION_FILE_LOG)
            addAction(ACTION_ENABLE_DEBUG_UI)
            addAction(ACTION_DISABLE_DEBUG_UI)
            addAction(ACTION_ENABLE_SQUARE_WAVE)
            addAction(ACTION_DISABLE_SQUARE_WAVE)
            addAction(ACTION_ENABLE_AUTO_CHANGE_MODE)
            addAction(ACTION_DISABLE_AUTO_CHANGE_MODE)
            addAction(ACTION_START_GAME)
            addAction(ACTION_LEAVE_GAME)
            addAction(ACTION_SET_TEAM)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(commandReceiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(commandReceiver, filter)
        }

        // Hold the CPU at a consistent clock speed for the life of the app.
        // Originally added 2026-09-04 to test whether CPU governor throttling
        // off USB explained a trigger-lockup bug - ruled out (root cause was a
        // floating phone ground/TX signal margin issue, see
        // CLAUDE_DISCOVERED.md), but kept anyway since it's a reasonable thing
        // for a real-time audio app to hold regardless.
        val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "LtarProbe:decodeWakeLock"
        ).apply { acquire() }

        // The TX carrier and the decoder start by themselves - but only once an LTAR has
        // been recognised on the jack (LtarDetector listens, it never plays anything).
        // Before, the carrier started unconditionally at app start, at full media
        // volume: harmless with the gun, a loud tone in the ears with headphones.
        // Plug in + switch on is all the player does; unplugging stops everything again.
        // (ACTION_START_TX/ACTION_START_DECODE still force them by hand for debugging.)
        jackDetector = LtarDetector(this) { state -> onJackState(state) }
        jackDetector.start()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), RECORD_AUDIO_REQUEST_CODE)
        }
    }

    /** Called on the main thread whenever [LtarDetector] sees something new on the jack. */
    private fun onJackState(state: JackState) {
        jackState = state
        appendLogLine("JACK $state")
        if (state == JackState.LTAR) {
            if (!transmitting) startTx()
            if (!decoding) requestPermissionAndStartDecode()
            // the HUD is the app's screen: team, Start Game, crosshair. It opens as soon as the LTAR is found.
            autoLaunchedHud = true
            launchHud()
            uiHandler.removeCallbacks(wakeAsk)
            uiHandler.postDelayed(wakeAsk, WAKE_ASK_FIRST_MS)
        } else {
            if (transmitting) stopTx()
            if (decoding) stopLiveDecode()
            resetGameLink()
        }
        updateConnectingText()
    }

    /**
     * Until the LTAR answers, the keep-alive (DeadMan timer to 0) is sent every [WAKE_ASK_MS] instead of every 30 s, as
     * NovaCoil does: the first challenge alone took 25 s to come in a test, and the HUD could not offer Start Game before.
     * The LTAR may still be switched off (its idle tone is there anyway); it is asked until it answers, however long.
     */
    private val wakeAsk = object : Runnable {
        override fun run() {
            if (!transmitting || authenticated || jackState != JackState.LTAR) return
            sendBlock(0xC0, listOf(0x22, 0x00))
            uiHandler.postDelayed(this, WAKE_ASK_MS)
        }
    }

    /** The LTAR answered a command or sent its challenge: the link is up. Called on the decode thread, once per link. */
    @Synchronized
    private fun onLinkAnswered() {
        if (authenticated) return
        authenticated = true
        GunState.setLinkReady(true)
        gameLog("link up: the LTAR answered")
        uiHandler.removeCallbacks(wakeAsk)
        uiHandler.post {
            startTeamPolling()
            startModePolling()
        }
        // a team picked before the link was up goes to the LTAR now
        val picked = GunState.chosenTeam
        if (picked != GunState.TEAM_NOT_CHOSEN) writeTeam(picked)
    }

    /** The link is gone (unplugged, or being re-checked): nothing of a game or an answered challenge carries over. */
    private fun resetGameLink() {
        authenticated = false
        awaitingGameWrite = false
        loadAmmoOnPlaying = false
        takingOut = false
        uiHandler.removeCallbacks(takeOutStep)
        uiHandler.removeCallbacks(wakeAsk)
        uiHandler.removeCallbacks(teamPoll)
        uiHandler.removeCallbacks(modePoll)
        GunState.setLinkReady(false)
        GunState.setGameState(GunState.GameState.IDLE)
    }

    private fun launchHud() {
        runOnUiThread {
            stopConnectingUi()
            // singleTop: a HUD that is already on screen is reused, not stacked
            startActivity(Intent(this, CameraTestActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP))
        }
    }

    // --- game control from the HUD ---

    /** Asks the tagger for its team number (READ-VARIABLE [19]) until it answers; replies on this link are not reliable. */
    private val teamPoll = object : Runnable {
        override fun run() {
            if (!transmitting || !authenticated) return
            if (GunState.team in 1..3 || teamPollTries >= TEAM_POLL_MAX_TRIES) return
            teamPollTries++
            sendBlock(0xA0, listOf(0x19))
            uiHandler.postDelayed(this, TEAM_POLL_EVERY_MS)
        }
    }

    private fun startTeamPolling() {
        teamPollTries = 0
        uiHandler.removeCallbacks(teamPoll)
        uiHandler.postDelayed(teamPoll, TEAM_POLL_FIRST_MS)
    }

    /**
     * Asks the LTAR for its mode (READ-MODE, answered with GAME-MODE) once the link is up, and again every [MODE_POLL_MS]
     * while it is unknown or the LTAR sits "out" (mode 6-8): "Start Game" is free only in setup (GunState.canStartGame),
     * and a power cycle - which ends being out - must be noticed even if the LTAR announces nothing when it boots.
     */
    private val modePoll = object : Runnable {
        override fun run() {
            if (!transmitting || !authenticated) return
            val mode = GunState.lastMode
            if (mode != GunState.MODE_UNKNOWN && mode !in 6..8) return
            sendBlock(0xF0, emptyList())
            uiHandler.postDelayed(this, MODE_POLL_MS)
        }
    }

    private fun startModePolling() {
        uiHandler.removeCallbacks(modePoll)
        uiHandler.postDelayed(modePoll, MODE_POLL_FIRST_MS)
    }

    /** "Start Game": writes the app's game for [team] into the LTAR; the start follows its answer (see the block handler). */
    private fun startGame(team: Int) {
        if (!transmitting || !authenticated) {
            gameLog("start refused: the link to the LTAR is not up yet")
            return
        }
        if (team !in GunState.FREE_FOR_ALL..3) {
            gameLog("start refused: no team chosen")
            return
        }
        if (GunState.gameState != GunState.GameState.IDLE) return
        GunState.setGameState(GunState.GameState.STARTING)
        loadAmmoOnPlaying = true
        gameLog("start: team $team (0 = free for all)")
        writeGameAttempt(team, 1)
    }

    /**
     * One WRITE-GAME. If no answer has come after [GAME_WRITE_RETRY_MS] it is sent again, up to [GAME_WRITE_MAX_ATTEMPTS]
     * times; then the start is given up (the HUD offers "Start Game" again).
     */
    private fun writeGameAttempt(team: Int, attempt: Int) {
        awaitingGameWrite = true
        gameLog("WRITE-GAME attempt $attempt of $GAME_WRITE_MAX_ATTEMPTS")
        sendBlock(0xC2, gameBytes(team))
        uiHandler.postDelayed({
            if (!awaitingGameWrite || GunState.gameState != GunState.GameState.STARTING) return@postDelayed
            if (attempt < GAME_WRITE_MAX_ATTEMPTS) {
                writeGameAttempt(team, attempt + 1)
            } else {
                gameLog("WRITE-GAME was never answered - start given up")
                awaitingGameWrite = false
                loadAmmoOnPlaying = false
                GunState.setGameState(GunState.GameState.IDLE)
            }
        }, GAME_WRITE_RETRY_MS)
    }

    /** The picked team goes to the LTAR as its Team variable (0x19): free for all = 0. */
    private fun writeTeam(team: Int) {
        if (team !in GunState.FREE_FOR_ALL..3) return
        if (!transmitting || !authenticated) {
            gameLog("team $team picked - it is written when the link is up")
            return
        }
        gameLog("team $team -> WRITE-VARIABLE [19 %02X]".format(team))
        sendBlock(0xC0, listOf(0x19, team))
    }

    /** Game control events also go to logcat (Log.i): the plain TX/BLOCK debug lines drown in the TX latency spam. */
    private fun gameLog(message: String) {
        Log.i(TAG, "GAME $message")
        appendLogLine("GAME $message")
    }

    /** "Leave Game": the player is taken out of the running game (ammo 0, health 0), see below. */
    private fun leaveGame() {
        awaitingGameWrite = false
        loadAmmoOnPlaying = false
        if (!transmitting || !authenticated) {
            // no link: there is nothing to tell the LTAR
            GunState.setGameState(GunState.GameState.IDLE)
            return
        }
        if (takingOut || GunState.gameState != GunState.GameState.PLAYING) return
        // Leaving takes the player OUT instead of back to setup: with E0 [20 00] the LTAR went to setup and a new game
        // brought the health back to 10 at once - a way to heal. Out means ammo 0 and health 0: the LTAR says "You're out",
        // reports tagged out (the HUD shows "Game over"), and keeps reporting health 0 until it is switched off and on,
        // which is what locks "Start Game" (GunState.canStartGame).
        takingOut = true
        takeOutHits = 0
        gameLog("leave: taking the player out (ammo 0, health 0)")
        sendBlock(0x96, listOf(0x00)) // LOAD-AMMO 0
        sendBlock(0x95, listOf(0x01)) // LOWER-SHIELD: a raised shield blocks hits
        uiHandler.postDelayed(takeOutStep, TAKE_OUT_STEP_MS)
    }

    @Volatile private var takingOut = false
    private var takeOutHits = 0

    /**
     * TAKE-HIT [00 01] takes 2 health per hit (tested earlier; other values were ignored). Hits go out until the LTAR itself
     * reports health 0 - the status comes once a second, so one or two hits too many may be sent, which does no harm.
     */
    private val takeOutStep = object : Runnable {
        override fun run() {
            if (!takingOut) return
            if (GunState.health <= 0) {
                takingOut = false
                gameLog("the player is out")
                return
            }
            if (takeOutHits >= TAKE_OUT_MAX_HITS) {
                takingOut = false
                gameLog("could not take the player out after $takeOutHits hits")
                Toast.makeText(this@MainActivity, "Could not take the player out", Toast.LENGTH_LONG).show()
                return
            }
            takeOutHits++
            sendBlock(0x86, listOf(0x00, 0x01)) // TAKE-HIT
            uiHandler.postDelayed(this, TAKE_OUT_STEP_MS)
        }
    }

    /** The launcher icon was tapped again: the single instance comes forward, and the HUD with it. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (jackState == JackState.LTAR) launchHud()
    }

    private fun connectingText(elapsedSeconds: Long): String = when (jackState) {
        JackState.NONE -> "Plug the LTAR into the headphone jack,\nthen switch it on."
        JackState.CHECKING -> "Checking what is plugged in..."
        JackState.HEADPHONES -> "No LTAR heard yet.\nSwitch it on (headphones are ignored)."
        JackState.NO_MICROPHONE -> "Microphone permission is needed to find the LTAR."
        JackState.LTAR -> "LTAR found. Start a game on the LTAR...\n(${elapsedSeconds}s)"
    }

    private fun updateConnectingText() {
        if (debugUiEnabled) return
        statusText.text = connectingText((System.currentTimeMillis() - connectStartMs) / 1000)
    }

    override fun onDestroy() {
        super.onDestroy()
        jackDetector.stop()
        unregisterReceiver(commandReceiver)
        wakeLock?.let { if (it.isHeld) it.release() }
        synchronized(sessionLogLock) {
            try { sessionLogWriter?.close() } catch (_: Exception) {}
        }
    }

    override fun onResume() {
        super.onResume()
        // Every time this screen becomes visible - including right after
        // closing the HUD - go back to actively waiting rather than sitting on
        // a stale message, even though we know we connected before this
        // session (confirmed 2026-09-05 per user request). Re-arming both
        // flags means the next real COUNT-DOWN auto-relaunches the HUD, and
        // CHANGE-MODE=01 gets resent on the next auth cycle too.
        autoLaunchedHud = false
        autoSentChangeMode = false
        startConnectingUi()
        // an LTAR that stayed silent for the whole listening time is looked for again
        jackDetector.refresh()
    }

    override fun onPause() {
        super.onPause()
        stopConnectingUi()
    }

    private fun startConnectingUi() {
        connectStartMs = System.currentTimeMillis()
        val ticker = object : Runnable {
            override fun run() {
                val elapsed = (System.currentTimeMillis() - connectStartMs) / 1000
                if (!debugUiEnabled) statusText.text = connectingText(elapsed)
                uiHandler.postDelayed(this, 1000)
            }
        }
        connectTicker = ticker
        uiHandler.post(ticker)

        connectPulse?.cancel()
        connectPulse = ValueAnimator.ofFloat(1f, 0.4f).apply {
            duration = 900
            repeatMode = ValueAnimator.REVERSE
            repeatCount = ValueAnimator.INFINITE
            addUpdateListener { statusText.alpha = it.animatedValue as Float }
            start()
        }
    }

    private fun stopConnectingUi() {
        connectTicker?.let { uiHandler.removeCallbacks(it) }
        connectTicker = null
        connectPulse?.cancel()
        connectPulse = null
        statusText.alpha = 1f
    }

    private fun parseHexBytes(text: String): List<Int>? {
        val trimmed = text.trim()
        val compact = trimmed.removePrefix("0x").removePrefix("0X")
        if (
            !trimmed.contains(Regex("[\\s,]")) &&
            compact.length > 2 &&
            compact.length % 2 == 0 &&
            compact.matches(Regex("[0-9a-fA-F]+"))
        ) {
            return try {
                compact.chunked(2).map { it.toInt(16) and 0xFF }
            } catch (e: NumberFormatException) {
                null
            }
        }

        val parts = trimmed.split(Regex("[\\s,]+")).filter { it.isNotEmpty() }
        if (parts.isEmpty()) return null
        return try {
            parts.map { it.removePrefix("0x").removePrefix("0X").toInt(16) and 0xFF }
        } catch (e: NumberFormatException) {
            null
        }
    }

    /** Queues [blockType]+[data] for transmission (checksum computed here) - used both
     *  by the manual command box and the auto CHALLENGE-RESPONSE handler. Requires TX
     *  to already be running (it's what makes the gun listen at all - see
     *  CLAUDE_DISCOVERED.md's BREAKTHROUGH section). */
    private fun sendBlock(blockType: Int, data: List<Int>) {
        val checksum = Block.calculateChecksum(blockType, data)
        val hex = data.joinToString(" ") { "%02X".format(it) }
        val name = BlockTypeName.get(blockType) ?: "UNKNOWN"
        if (transmitting) {
            val bits = BlockEncoder.bitsForBlock(blockType, data)
            val latency = txLatencySnapshot()
            val commandFrames = framesForBits(bits)
            val commandMs = commandFrames * 1000 / sampleRate
            synchronized(txQueueLock) { txQueue.addAll(bits) }
            Log.d(
                TAG,
                "TX %02X %s [%s] checksum=%02X queuedBits=%d commandFrames=%d commandMs=%d %s".format(
                    blockType,
                    name,
                    hex,
                    checksum,
                    bits.size,
                    commandFrames,
                    commandMs,
                    latency
                )
            )
            appendLogLine(
                "TX  %02X %s [%s] (%02X) queued, %s".format(
                    blockType,
                    name,
                    hex,
                    checksum,
                    latency
                )
            )
        } else {
            appendLogLine("TX  cannot send %02X %s - TX not running".format(blockType, name))
        }
    }

    private fun requestPermissionAndStartDecode() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            startLiveDecode()
        } else {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), RECORD_AUDIO_REQUEST_CODE)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == RECORD_AUDIO_REQUEST_CODE) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                // now the jack can be listened to; the detector starts the decoder itself once it hears an LTAR
                jackDetector.refresh(force = true)
                if (jackState == JackState.LTAR && !decoding) startLiveDecode()
            } else {
                statusText.text = "RECORD_AUDIO permission denied - cannot decode."
            }
        }
    }

    // --- Live AFSK bit/byte decode (logs bytes to screen + logcat as they're framed) ---

    private fun startLiveDecode() {
        val minBuf = AudioRecord.getMinBufferSize(sampleRate, channelConfig, audioFormat)
        if (minBuf <= 0) {
            statusText.text = "AudioRecord.getMinBufferSize failed ($minBuf) - unsupported config on this device."
            return
        }
        val bufferSize = max(minBuf, 4096)

        val record = AudioRecord(
            MediaRecorder.AudioSource.MIC,
            sampleRate,
            channelConfig,
            audioFormat,
            bufferSize
        )
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            statusText.text = "AudioRecord failed to initialize on this device."
            record.release()
            return
        }

        decoding = true
        activeRecord = record
        decodeToggleButton.text = "Stop Live Decode"
        // statusText now doubles as the splash/connect message - don't clobber
        // "Turn on your LTAR, then start game..." with routine decode status
        // unless debug UI is on.
        if (debugUiEnabled) statusText.text = "Live decoding..."
        logText.text = ""

        decodeThread = thread(start = true) {
            decodeLoop(record, bufferSize)
        }
    }

    private fun decodeLoop(record: AudioRecord, bufferSize: Int) {
        val blockDecoder = SmartDeviceProtocolDecoder(object : SmartDeviceProtocolDecoder.Listener {
            override fun onBlockReceived(block: Block) {
                // TAGGER-STATUS is a continuous ~1/sec heartbeat - keeping it out of the
                // on-screen log (still counted in the stats line above, still on logcat)
                // stops it from pushing a rare reply like VARIABLE-CONTENTS/COMMAND-RESULT
                // out of the MAX_LOG_LINES window before it's ever seen. See
                // CLAUDE_CHANGES.md 2026-09-01: this is exactly how a real reply to the
                // C0 22 00 keepalive could go unnoticed.
                if (block.blockType == 0x02) {
                    // Log only on change, not every ~1/sec repeat - lets us catch every
                    // real field transition (health/ammo/shield/etc.) for manual
                    // correlation against physical actions without flooding logcat.
                    // See CLAUDE_CHANGES.md 2026-09-02 "map the incoming commands" session.
                    // Last byte is a free-running ~1/sec tick counter (confirmed live
                    // 2026-09-02) - exclude it from change detection or every single
                    // update "changes" and floods logcat again.
                    val meaningful = block.data.dropLast(1)
                    if (meaningful != lastTaggerStatusData) {
                        lastTaggerStatusData = meaningful
                        Log.d(TAG, "TAGGER-STATUS changed: $block")
                        appendLogLine("TAGGER-STATUS changed: $block")
                    }
                    // Only a status that checks out: a corrupted one (seen in the log, "BAD") could carry a health of 0 and
                    // end the game, or lock Start Game, for nothing.
                    if (block.checksumValid) GunState.updateFromTaggerStatus(block.data)
                    return
                }
                // HUD auto-launch keyed off COUNT-DOWN (0x18) rather than the auth
                // handshake or CHANGE-MODE - decided 2026-09-06 after CHANGE-MODE=01
                // proved unreliable (documented weeks earlier as "not
                // deterministic", re-confirmed live this session) as a gate for
                // anything user-facing. COUNT-DOWN only appears once a real game
                // has actually started (trigger pulled), which is both the moment
                // the HUD becomes useful AND something we can observe directly,
                // sidestepping CHANGE-MODE's reliability question entirely for
                // this purpose. CHANGE-MODE=01 is still sent as a best-effort (see
                // sendChangeModeOnceAfterAuth below) since it does help some of the
                // time, just no longer gates the UI.
                //
                // REVERTED same day: an earlier attempt fired this on MODE-CHANGED
                // [20 00] (gun boot) instead, to skip waiting for the first
                // CHALLENGE-CODE - confirmed live and reliably reproducible that
                // sending CHANGE-MODE before the auth handshake completes causes
                // the gun to shut down immediately. See CLAUDE_DISCOVERED.md.
                if (block.blockType == 0x18) {
                    maybeAutoLaunchHud()
                }
                // MODE-CHANGED [50 10] is the confirmed "game now active" state reached
                // at the end of the start-game sequence (40,10 -> 41,10 -> 42,10 -> 50,10,
                // see CLAUDE_DISCOVERED.md's stable-mode re-verification session) - use it
                // to auto-fire the same READ-VARIABLE [19] Team Number query confirmed
                // working live 2026-09-03/04, so the camera HUD can show team without a
                // manual poll button.
                if (block.blockType == 0x19 && block.data == listOf(0x50, 0x10)) {
                    if (GunState.onGameStartDetected()) {
                        sendBlock(0xA0, listOf(0x19))
                    }
                }
                // GAME-MODE (0x40) is the LTAR's answer to our CHANGE-MODE: it reports the mode it is in now. Seen 2026-10-31:
                // [41 10] after the start, [20 00] after "Leave Game" - the latter came WITHOUT a MODE-CHANGED [20 00].
                if (block.blockType == 0x40 && block.checksumValid) {
                    GunState.onModeChanged(block.data)
                }
                if (block.blockType == 0x19 && block.checksumValid) {
                    // the HUD's game state (Start Game / Leave Game / Game over) follows the LTAR's own mode
                    GunState.onModeChanged(block.data)
                    if (loadAmmoOnPlaying && block.data.firstOrNull()?.shr(4) == 5) {
                        // a game started from the HUD: fill the clip, as NovaCoil does after its start
                        loadAmmoOnPlaying = false
                        sendBlock(0x96, listOf(0x0A))
                    }
                }
                // any VARIABLE-CONTENTS means the LTAR hears us and answers: that is "link up" (like NovaCoil)
                if (block.blockType == 0x20 && block.checksumValid) onLinkAnswered()
                if (block.blockType == 0x20 && block.data.size >= 2 && block.data[0] == 0x19) {
                    GunState.onTeamConfirmed(block.data[1])
                    teamPollTries = TEAM_POLL_MAX_TRIES // answered: stop asking
                }
                // The answer to our WRITE-GAME is GAME-CONTENTS (0x22), or COMMAND-RESULT [C2 06] if the game was refused.
                // Only then is the game started (CHANGE-MODE [41 10]); one shot, whichever answer comes first.
                if (awaitingGameWrite && block.checksumValid) {
                    val accepted = block.blockType == 0x22 ||
                        (block.blockType == 0x50 && block.data.size >= 2 && block.data[0] == 0xC2 && block.data[1] == 0x01)
                    val refused = block.blockType == 0x50 && block.data.size >= 2 &&
                        block.data[0] == 0xC2 && block.data[1] != 0x01
                    if (accepted) {
                        awaitingGameWrite = false
                        gameLog("game written, answer $block - starting (CHANGE-MODE [41 10])")
                        sendBlock(0xE0, START_MODE)
                        // the start must show up as "playing" soon, or it is given up
                        uiHandler.postDelayed({
                            if (GunState.gameState == GunState.GameState.STARTING) {
                                gameLog("no playing mode reported after the start - given up")
                                loadAmmoOnPlaying = false
                                GunState.setGameState(GunState.GameState.IDLE)
                            }
                        }, START_TIMEOUT_MS)
                    } else if (refused) {
                        awaitingGameWrite = false
                        loadAmmoOnPlaying = false
                        gameLog("game refused by the LTAR: $block")
                        GunState.setGameState(GunState.GameState.IDLE)
                    }
                }
                // Informational only - CHANGE-MODE is sent on a fixed timer in
                // sendHostGameData() regardless of whether this reply ever arrives
                // (see the comment there for why it's not gated on this anymore).
                if (block.blockType == 0x22 && block.checksumValid && pendingGameContentsConfirm) {
                    pendingGameContentsConfirm = false
                    val contentsHex = block.data.joinToString(" ") { "%02X".format(it) }
                    appendLogLine("TX  GAME-CONTENTS confirmed [$contentsHex]")
                    Log.d(TAG, "TX GAME-CONTENTS confirmed [$contentsHex]")
                }
                val marker = when {
                    block.blockType == 0x4F -> " <<< CHALLENGE-CODE"
                    block.blockType == 0x20 -> " <<< VARIABLE-CONTENTS"
                    block.blockType == 0x50 -> " <<< COMMAND-RESULT"
                    // Correlates with the gun timing out/shutting down (2026-09-02 live
                    // testing, user-confirmed several times) - not proven to ALWAYS mean
                    // this (hence "?"), but distinct enough from every other observed
                    // MODE-CHANGED data value ([20 00] at boot, [40/41/42/50 10] during
                    // game-start countdown) that it's worth flagging explicitly instead of
                    // relying on eyeballing scrolling logs. See CLAUDE_DISCOVERED.md.
                    block.blockType == 0x19 && block.data == listOf(0x00, 0x00) -> " <<< GUN-OFF?"
                    else -> ""
                }
                val echoMarker = if (isDeviceToTaggerBlock(block.blockType)) " <<< TX-ECHO?" else ""
                Log.d(TAG, "BLOCK $block$marker$echoMarker")
                appendLogLine("$block$marker$echoMarker")

                if (block.blockType == 0x4F && block.checksumValid && block.data.size >= 2) {
                    val challenge = (block.data[0] shl 8) or block.data[1]
                    val response = AuthenticationCode.generateResponse(challenge)
                    if (autoAuthEnabled) {
                        sendBlock(0xEF, listOf((response shr 8) and 0xFF, response and 0xFF))
                        onLinkAnswered()
                        noteSessionWarmupAuthenticated()
                        maybeSendArmedHostGameAfterAuth(block)
                        maybeSendArmedBlockAfterAuth(block)
                        sendChangeModeOnceAfterAuth()
                    } else {
                        appendLogLine("TX  auto-auth paused; not replying to challenge %04X".format(challenge))
                    }
                }
                maybeSendArmedHostGameAfterWarmupAck(block)
            }
        })
        val decoder = AfskDecoder(object : AfskDecoder.Listener {
            override fun onBit(bit: Int) {
                blockDecoder.decodeBit(bit)
            }

            override fun onByte(value: Int) {
                // Off by default - this fires on every decoded byte, synchronously
                // inside the same read-loop that's supposed to be doing real-time
                // AFSK demodulation (decodeLoop's record.read() -> processSamples()
                // -> here). Log.d is a binder call to logd, and with adb logcat
                // actively attached (routine for this project) that overhead is
                // real on this device's weak triple-core hardware - suspected
                // 2026-09-04 of contributing to delayed hit/reply registration on
                // top of the inherent ~1s TAGGER-STATUS heartbeat latency. Turn on
                // with ACTION_ENABLE_VERBOSE_DECODE_LOG only when actually needed.
                if (verboseByteLogging) Log.d(TAG, "BYTE 0x%02X".format(value))
            }

            override fun onFramingError(partialValue: Int) {
                if (verboseByteLogging) Log.d(TAG, "FRAMING ERROR partial=0x%02X".format(partialValue))
            }
        })

        val buffer = ShortArray(bufferSize / 2)
        record.startRecording()
        var lastUiUpdate = 0L

        while (decoding) {
            val read = record.read(buffer, 0, buffer.size)
            if (read > 0) {
                // Raw-capture ring buffers and the peak/stats readout both feed
                // debug-only UI that's hidden by default now (levelText/statsText
                // gone; CAPTURE_START is a manual diagnostic action) - skip the
                // per-sample work entirely on the live-gameplay decode path unless
                // deliberately re-enabled. Real fire/hit/team decode logic below
                // (decoder.processSamples) always runs regardless.
                if (debugUiEnabled) {
                    onRxSamples(buffer, read)
                    var peak = 0
                    for (i in 0 until read) {
                        val v = abs(buffer[i].toInt())
                        if (v > peak) peak = v
                    }
                    decoder.processSamples(buffer, read)

                    val now = System.currentTimeMillis()
                    if (now - lastUiUpdate > 150) {
                        lastUiUpdate = now
                        val peakPct = peak * 100 / 32768
                        val stats = "mark=${decoder.markHalfCycles} space=${decoder.spaceHalfCycles} " +
                            "noise=${decoder.noiseHalfCycles} bits=${decoder.totalBits} " +
                            "bytes=${decoder.validBytes} err=${decoder.framingErrors}\n" +
                            "blocks=${blockDecoder.blocksReceived} okCk=${blockDecoder.checksumOk} " +
                            "badCk=${blockDecoder.checksumBad}"
                        runOnUiThread {
                            levelText.text = "peak: $peak / 32767 ($peakPct%)"
                            statsText.text = stats
                        }
                    }
                } else {
                    decoder.processSamples(buffer, read)
                }
            }
        }

        record.stop()
        record.release()
        activeRecord = null

        if (debugUiEnabled) {
            runOnUiThread {
                statusText.text = "Live decode stopped."
            }
        }
    }

    private fun appendLogLine(line: String) {
        // Persists every logged line (with a wall-clock timestamp) to a file on
        // disk - added 2026-09-04 to investigate the untethered trigger-lockup
        // bug (root cause found: a floating phone ground/TX signal margin
        // issue, not anything software-side - see CLAUDE_DISCOVERED.md). Off
        // by default now since that investigation is done and this does real
        // synchronous disk I/O (with flush()) right on the decode/TX threads -
        // re-enable via ACTION_ENABLE_SESSION_FILE_LOG only for a future
        // investigation that specifically needs data from an untethered run.
        if (sessionFileLoggingEnabled) {
            synchronized(sessionLogLock) {
                try {
                    if (sessionLogWriter == null) {
                        sessionLogWriter = java.io.FileWriter(File(getExternalFilesDir(null), "session_log.txt"), true)
                        sessionLogWriter?.write("\n===== session file logging enabled ${System.currentTimeMillis()} =====\n")
                    }
                    sessionLogWriter?.let {
                        it.write("${System.currentTimeMillis()} $line\n")
                        it.flush()
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "session log write failed", e)
                }
            }
        }
        // logText is hidden by default now (visibility="gone") - skip rebuilding
        // and re-trimming the whole in-memory log string on every single call
        // when nobody can see it. Re-shows automatically (set visibility back
        // to visible in activity_main.xml) for a future debug session.
        if (!debugUiEnabled) return
        runOnUiThread {
            // Only auto-follow if the user was already at (or near) the bottom - a fast
            // flood of real block traffic otherwise yanks the view back down on every
            // line and makes the Stop buttons above unreachable mid-capture.
            val child = logScrollView.getChildAt(0)
            val wasNearBottom = child == null ||
                logScrollView.scrollY + logScrollView.height >= child.height - 150

            val current = logText.text.toString()
            val lines = (current.split("\n") + line).filter { it.isNotEmpty() }
            val trimmed = if (lines.size > MAX_LOG_LINES) lines.takeLast(MAX_LOG_LINES) else lines
            logText.text = trimmed.joinToString("\n")

            if (wasNearBottom) {
                logScrollView.post { logScrollView.fullScroll(android.view.View.FOCUS_DOWN) }
            }
        }
    }

    private fun stopLiveDecode() {
        decoding = false
        decodeThread?.join(2000)
        decodeThread = null
        decodeToggleButton.text = "Start Live Decode"
    }

    // --- TX: idle-mark carrier by default, real framed blocks when queued ---
    //
    // Mirrors the reference PC app's AudioFrequencyShiftKeying Encoder.cs: continuously
    // sends mark (2000Hz) whenever [txQueue] is empty, and drains queued bits (fed by
    // decodeLoop's CHALLENGE-CODE handler via BlockEncoder) as real framed AFSK data
    // when there's something to send. Confirmed 2026-08-30: TX idle tone on LEFT +
    // Live Decode running is what makes the gun proactively start talking at all -
    // see CLAUDE_CHANGES.md for the full breakthrough writeup.
    //
    // Genuinely stereo output, hardcoded to LEFT channel only - confirmed 2026-08-30
    // that RIGHT is audible through the gun's own speaker (real audio channel) and
    // LEFT is silent (the gun's real data-in channel); no longer need the channel
    // selector now that this is settled.
    //
    // Mark/space cycle buffers are precomputed once per TX session (not per-bit) to
    // avoid GC pressure / audio dropouts from repeated sin() + allocation on this old,
    // low-RAM phone - each bit's cycle is a fixed-length buffer picked by value, not
    // recomputed.

    private fun buildStereoCycle(freqHz: Int): ShortArray {
        val samplesPerCycle = sampleRate / freqHz
        val stereo = ShortArray(samplesPerCycle * 2)
        for (i in 0 until samplesPerCycle) {
            // Both waveforms already hit the full 16-bit ceiling (Short.MAX_VALUE) -
            // there's no digital "louder" available without clipping. Square wave is
            // an experiment (2026-09-04, investigating the TX signal-margin issue -
            // see CLAUDE_DISCOVERED.md) to see whether more RMS energy at the same
            // peak amplitude (square wave RMS = peak; sine wave RMS ≈ 71% of peak)
            // helps the gun's receiver, at the cost of harmonics a pure sine tone
            // doesn't have - genuinely untested against the real gun either way.
            val sample = if (squareWaveEnabled) {
                if (i < samplesPerCycle / 2) Short.MAX_VALUE else Short.MIN_VALUE
            } else {
                (Short.MAX_VALUE * sin(2.0 * PI * i / samplesPerCycle)).toInt().toShort()
            }
            stereo[i * 2] = sample // left: data channel
            stereo[i * 2 + 1] = 0  // right: audio channel, silent while transmitting data
        }
        return stereo
    }

    private fun nextTxBit(): Int {
        synchronized(txQueueLock) {
            return if (txQueue.isNotEmpty()) txQueue.removeFirst() else 1 // idle default: mark
        }
    }

    private fun startTx() {
        val markCycle = buildStereoCycle(2000)
        val spaceCycle = buildStereoCycle(4000)

        val minBuf = AudioTrack.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_OUT_STEREO, audioFormat)
        if (minBuf <= 0) {
            statusText.text = "AudioTrack.getMinBufferSize failed ($minBuf) - unsupported config on this device."
            return
        }

        val track = AudioTrack(
            AudioManager.STREAM_MUSIC,
            sampleRate,
            AudioFormat.CHANNEL_OUT_STEREO,
            audioFormat,
            max(minBuf, markCycle.size * 2 * 4),
            AudioTrack.MODE_STREAM
        )
        if (track.state != AudioTrack.STATE_INITIALIZED) {
            statusText.text = "AudioTrack failed to initialize on this device."
            track.release()
            return
        }

        forceMusicVolumeForTx()

        synchronized(txQueueLock) { txQueue.clear() }
        synchronized(txStatsLock) {
            txFramesWritten = 0L
            txLastLatencyLogMs = 0L
        }
        sessionWarmupAuthenticated = false
        sessionWarmupLastMs = 0L
        sessionWarmupSuspendUntilMs = 0L
        transmitting = true
        activeTrack = track
        txToggleButton.text = "Stop TX Idle Tone"
        if (debugUiEnabled) statusText.text = "Transmitting on LEFT..."
        track.play()
        Log.d(TAG, "TX started minBufBytes=$minBuf actualBufBytes=${max(minBuf, markCycle.size * 2 * 4)}")

        txThread = thread(start = true) {
            var lastKeepAlive = System.currentTimeMillis()
            while (transmitting) {
                val buf = if (nextTxBit() == 1) markCycle else spaceCycle
                if (debugUiEnabled) onTxSamples(buf)
                val written = track.write(buf, 0, buf.size)
                if (written > 0) {
                    synchronized(txStatsLock) {
                        txFramesWritten += written / 2
                    }
                    if (written != buf.size) {
                        Log.w(TAG, "TX short write requestedShorts=${buf.size} writtenShorts=$written ${txLatencySnapshot()}")
                    }
                } else {
                    Log.w(TAG, "TX write failed result=$written ${txLatencySnapshot()}")
                }

                val now = System.currentTimeMillis()
                if (now - txLastLatencyLogMs >= 1000L) {
                    txLastLatencyLogMs = now
                    Log.d(TAG, "TX latency ${txLatencySnapshot()}")
                }
                if (keepAliveEnabled && now - lastKeepAlive >= KEEP_ALIVE_INTERVAL_MS) {
                    lastKeepAlive = now
                    // WRITE-VARIABLE DeadMan Timer Minutes(0x22)=0 - matches the
                    // reference app's keepalive exactly (MainForm.cs keepAliveTimer,
                    // 30s interval). Without this the gun times out the connection
                    // and needs a power cycle to reconnect - confirmed 2026-08-30.
                    sendBlock(0xC0, listOf(0x22, 0x00))
                    // Log actual current headset STREAM_MUSIC volume alongside the
                    // keepalive - added 2026-09-04 to investigate a real live bug
                    // (trigger stops registering after one shot, gun-side confirmed
                    // via TAGGER-STATUS ammo staying flat) that only reproduces with
                    // USB unplugged. This project has repeatedly seen Android's safe
                    // media volume silently re-clamp headset output; forceMusicVolumeForTx()
                    // only sets volume once at TX start and would never see a later
                    // silent clamp. Logging the real value every 30s to catch that.
                    try {
                        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
                        appendLogLine("VOL  STREAM_MUSIC=${am.getStreamVolume(AudioManager.STREAM_MUSIC)}/${am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)}")
                    } catch (e: Exception) {
                        Log.w(TAG, "volume check failed", e)
                    }
                }
                if (
                    sessionWarmupEnabled &&
                    sessionWarmupAuthenticated &&
                    now >= sessionWarmupSuspendUntilMs &&
                    now - sessionWarmupLastMs >= SESSION_WARMUP_INTERVAL_MS
                ) {
                    sendSessionWarmup("periodic")
                }
            }
            track.stop()
            track.release()
            activeTrack = null
            restoreMusicVolumeAfterTx()
            Log.d(TAG, "TX stopped")
        }
    }

    private fun restartTxIfRunning() {
        // squareWaveEnabled is only read once, when markCycle/spaceCycle are
        // built at TX start - toggling it needs a restart to actually take
        // effect on the wire.
        if (transmitting) {
            stopTx()
            startTx()
        }
    }

    private fun stopTx() {
        transmitting = false
        txThread?.join(2000)
        txThread = null
        txToggleButton.text = "Start TX Idle Tone"
    }

    private fun setKeepAliveEnabled(enabled: Boolean) {
        keepAliveEnabled = enabled
        appendLogLine("TX  keepalive ${if (enabled) "resumed" else "paused"}")
        Log.d(TAG, "TX keepalive ${if (enabled) "resumed" else "paused"}")
    }

    private fun setAutoAuthEnabled(enabled: Boolean) {
        autoAuthEnabled = enabled
        appendLogLine("TX  auto-auth ${if (enabled) "resumed" else "paused"}")
        Log.d(TAG, "TX auto-auth ${if (enabled) "resumed" else "paused"}")
    }

    private fun setSessionWarmupEnabled(enabled: Boolean) {
        sessionWarmupEnabled = enabled
        if (enabled) {
            keepAliveEnabled = false
            appendLogLine("TX  session warmup enabled; 30s keepalive paused")
            Log.d(TAG, "TX session warmup enabled")
            if (sessionWarmupAuthenticated) sendSessionWarmup("manual-enable")
        } else {
            appendLogLine("TX  session warmup stopped")
            Log.d(TAG, "TX session warmup stopped")
        }
    }

    private fun noteSessionWarmupAuthenticated() {
        sessionWarmupAuthenticated = true
        if (sessionWarmupEnabled) sendSessionWarmup("after-auth")
    }

    private fun sendSessionWarmup(reason: String) {
        if (!transmitting) {
            appendLogLine("TX  cannot send session warmup - TX not running")
            return
        }

        sessionWarmupLastMs = System.currentTimeMillis()
        val user0 = sessionWarmupUser0 and 0xFF
        sessionWarmupUser0 = (sessionWarmupUser0 + 1) and 0xFF
        appendLogLine("TX  session warmup $reason: C0 22 00")
        Log.d(TAG, "TX session warmup reason=$reason user0=%02X".format(user0))
        sendBlock(0xC0, listOf(0x22, 0x00))
        thread(start = true) {
            Thread.sleep(350)
            // Bug fixed 2026-09-02: this guard used to check only transmitting/
            // sessionWarmupEnabled, not the suspend window - so a warmup pair already
            // in flight when maybeSendArmedHostGameAfterWarmupAck() suspends warmup
            // would still fire its second half right before/during the C2 WRITE-GAME
            // send. That's a real gap a longer suspend duration alone can't close,
            // since it only stops *new* pairs from starting, not ones already sleeping
            // here. See CLAUDE_CHANGES.md for the collision this caused.
            if (!transmitting || !sessionWarmupEnabled || System.currentTimeMillis() < sessionWarmupSuspendUntilMs) return@thread
            appendLogLine("TX  session warmup $reason: C0 00 %02X".format(user0))
            sendBlock(0xC0, listOf(0x00, user0))
        }
    }

    private fun armHostGame(gameHex: String?) {
        val data = parseHostGameData(gameHex) ?: return
        armedHostGameData = data
        val payloadHex = data.joinToString(" ") { "%02X".format(it) }
        appendLogLine("TX  armed SEND_HOST_GAME after next CHALLENGE-RESPONSE payload=[$payloadHex]")
        Log.d(TAG, "TX armed SEND_HOST_GAME payload=[$payloadHex]")
    }

    private fun disarmHostGame() {
        armedHostGameData = null
        armedHostGameAfterWarmupData = null
        armedBlockAfterAuth = null
        synchronized(hostGameSweepLock) { armedHostGameSweepData.clear() }
        appendLogLine("TX  disarmed SEND_HOST_GAME")
        Log.d(TAG, "TX disarmed SEND_HOST_GAME")
    }

    private fun maybeSendArmedHostGameAfterAuth(block: Block) {
        val data = armedHostGameData ?: return
        if (!block.checksumValid || block.blockType != 0x4F) return

        armedHostGameData = null
        appendLogLine("TX  armed SEND_HOST_GAME triggered after EF for challenge %02X".format(block.blockType))
        Log.d(TAG, "TX armed SEND_HOST_GAME triggered after EF for blockType=%02X".format(block.blockType))
        sendHostGameData(data)
    }

    /** Generic version of the above for probing block types other than WRITE-GAME -
     *  e.g. testing whether CHANGE-MODE (0xE0) right after auth is what actually claims
     *  the "managed by a Smart Device" state, since our WRITE-VARIABLE-based warmup
     *  provably does NOT prevent the gun falling back to MODE-CHANGED [00 00] (see
     *  CLAUDE_DISCOVERED.md 2026-09-02). [hex] is type byte + data bytes, same format as
     *  SEND_BLOCK, e.g. "E0 01". Fires once, synchronously, in the same onBlockReceived
     *  call as the EF response - no scheduling/delay, so no warmup-collision risk. */
    private fun armBlockAfterAuth(hex: String?) {
        val bytes = parseHexBytes(hex ?: "")
        if (bytes.isNullOrEmpty()) {
            appendLogLine("TX  invalid ARM_BLOCK_AFTER_AUTH hex: \"$hex\"")
            return
        }
        armedBlockAfterAuth = bytes
        val payloadHex = bytes.joinToString(" ") { "%02X".format(it) }
        appendLogLine("TX  armed block after next CHALLENGE-RESPONSE: [$payloadHex]")
        Log.d(TAG, "TX armed block after auth: [$payloadHex]")
    }

    private fun maybeSendArmedBlockAfterAuth(block: Block) {
        val bytes = armedBlockAfterAuth ?: return
        if (!block.checksumValid || block.blockType != 0x4F) return

        armedBlockAfterAuth = null
        val payloadHex = bytes.joinToString(" ") { "%02X".format(it) }
        appendLogLine("TX  armed block triggered after EF: [$payloadHex]")
        Log.d(TAG, "TX armed block triggered after EF: [$payloadHex]")
        sendBlock(bytes[0], bytes.drop(1))
    }

    /**
     * Fires once per app session, right after the first real handshake
     * completes - the only thing we can actually observe as "the gun is here
     * and talking to us", since CHANGE-MODE itself gets zero acknowledgment
     * of any kind (confirmed live weeks ago, see CLAUDE_DISCOVERED.md - no
     * COMMAND-RESULT, no reply, nothing to wait for there). Sends
     * CHANGE-MODE=01 as a best-effort (matches the project's long-standing
     * "send it right after auth" pattern) even though we can't confirm it
     * lands and it's known not to always work - it no longer gates anything
     * user-facing (see maybeAutoLaunchHud below), just still worth sending
     * since it does help some of the time.
     *
     * Off by default as of 2026-09-06: the pre-camera-interface build never
     * sent CHANGE-MODE automatically at all (purely a manual ADB-armed debug
     * feature), and the user did a clean A/B test - that old build had no
     * lockups/premature endings, this one (which auto-sends it every session)
     * did, including active games ending near the ~30s mark on their own,
     * which the user directly confirmed a standalone gun never does. Given
     * CHANGE-MODE=01 was already known unreliable, always-on auto-send may
     * just be exposing that same problem on every single run instead of only
     * occasional manual tests. Toggle back on via ACTION_ENABLE_AUTO_CHANGE_MODE.
     */
    private fun sendChangeModeOnceAfterAuth() {
        if (!autoChangeModeEnabled) return
        if (autoSentChangeMode) return
        autoSentChangeMode = true
        sendBlock(0xE0, listOf(0x01))
        appendLogLine("TX  connected - auto-sent CHANGE-MODE=01")
    }

    /**
     * Fires once per app-visible-session, on the first real COUNT-DOWN (0x18)
     * block - i.e. the moment a real game actually starts (trigger pulled).
     * That's both when the HUD becomes useful and something we can observe
     * directly, unlike CHANGE-MODE's silent, unreliable "did it work" question -
     * decided 2026-09-06 specifically to stop gating the UI on that.
     */
    private fun maybeAutoLaunchHud() {
        if (autoLaunchedHud) return
        autoLaunchedHud = true
        appendLogLine("TX  countdown detected - launching HUD")
        runOnUiThread { statusText.text = "Starting..." }
        launchHud()
    }

    /** Real `20 VARIABLE-CONTENTS` warmup ACKs and how long to wait before sending the
     *  queued WRITE-GAME after seeing one - null if [block] isn't a recognized ACK.
     *  `[00 xx]` (User0) is the ACK from the *second* half of the same warmup pair that
     *  already completed by the time it arrives, so 500ms is plenty. `[22 00]`
     *  (DeadMan Timer) is the ACK from the *first* half - the second half (`C0 00 xx`)
     *  is still ~350ms away at that point (see the suspend-check fix above), so wait
     *  longer to let it clear before sending WRITE-GAME. */
    private fun warmupAckDelayMs(block: Block): Long? {
        if (block.blockType != 0x20 || !block.checksumValid || block.data.size < 2) return null
        return when {
            block.data[0] == 0x00 -> 500L
            block.data[0] == 0x22 && block.data[1] == 0x00 -> 900L
            else -> null
        }
    }

    private fun armHostGameAfterWarmupAck(gameHex: String?) {
        val data = parseHostGameData(gameHex) ?: return
        armedHostGameAfterWarmupData = data
        val payloadHex = data.joinToString(" ") { "%02X".format(it) }
        appendLogLine("TX  armed SEND_HOST_GAME after next User0 warmup ACK payload=[$payloadHex]")
        Log.d(TAG, "TX armed SEND_HOST_GAME after User0 warmup ACK payload=[$payloadHex]")
    }

    private fun maybeSendArmedHostGameAfterWarmupAck(block: Block) {
        val delayMs = warmupAckDelayMs(block) ?: return

        val data = armedHostGameAfterWarmupData ?: nextHostGameSweepPayload() ?: return

        armedHostGameAfterWarmupData = null
        val ackHex = block.data.joinToString(" ") { "%02X".format(it) }
        val label = "BData12=%02X".format(data[12])
        // 4s suspend (was 2s): still only stops *new* warmup pairs from starting, not
        // one already sleeping in sendSessionWarmup()'s delayed thread - that's what
        // the suspend-check fix above actually closes. This is defense in depth, not
        // the fix itself.
        sessionWarmupSuspendUntilMs = System.currentTimeMillis() + 4_000L
        appendLogLine("TX  warmup ACK [$ackHex]; SEND_HOST_GAME ($label) in ${delayMs}ms")
        Log.d(TAG, "TX warmup ACK [$ackHex]; scheduled SEND_HOST_GAME ($label) in ${delayMs}ms")
        thread(start = true) {
            Thread.sleep(delayMs)
            sendHostGameData(data, label)
        }
    }

    private fun armHostGameBData12Sweep() {
        val candidates = listOf(0x01, 0x02, 0x03)
        synchronized(hostGameSweepLock) {
            armedHostGameSweepData.clear()
            for (candidate in candidates) {
                armedHostGameSweepData.addLast(defaultHostGameData().toMutableList().also {
                    it[12] = candidate
                })
            }
        }
        val labels = candidates.joinToString(" ") { "%02X".format(it) }
        appendLogLine("TX  armed BData12 sweep after User0 warmup ACKs values=[$labels]")
        Log.d(TAG, "TX armed BData12 sweep values=[$labels]")
    }

    private fun nextHostGameSweepPayload(): List<Int>? {
        synchronized(hostGameSweepLock) {
            if (armedHostGameSweepData.isEmpty()) return null
            val data = armedHostGameSweepData.removeFirst()
            Log.d(
                TAG,
                "TX BData12 sweep next=%02X remaining=%d".format(data[12], armedHostGameSweepData.size)
            )
            appendLogLine(
                "TX  BData12 sweep next=%02X remaining=%d".format(data[12], armedHostGameSweepData.size)
            )
            return data
        }
    }

    private fun sendHostGame(gameHex: String?) {
        val data = parseHostGameData(gameHex) ?: return
        sendHostGameData(data)
    }

    private fun sendHostGameData(data: List<Int>, label: String? = null) {
        if (!transmitting) {
            appendLogLine("TX  cannot send SEND_HOST_GAME - TX not running")
            return
        }
        keepAliveEnabled = false
        sessionWarmupSuspendUntilMs = System.currentTimeMillis() + 4_000L
        val payloadHex = data.joinToString(" ") { "%02X".format(it) }
        val labelSuffix = if (label != null) " ($label)" else ""
        appendLogLine("TX  keepalive paused for SEND_HOST_GAME$labelSuffix")
        appendLogLine("TX  SEND_HOST_GAME WRITE-GAME payload=[$payloadHex]$labelSuffix")
        Log.d(TAG, "TX SEND_HOST_GAME WRITE-GAME payload=[$payloadHex]$labelSuffix")
        sendBlock(0xC2, data)

        // Forum-lead sequence (CLAUDE_DISCOVERED.md 2026-09-07): READ-GAME is sent
        // as an informational check (onBlockReceived logs the GAME-CONTENTS reply
        // if one arrives), but CHANGE-MODE is sent unconditionally on a fixed
        // timer rather than gated on that reply - the real gun only gives you a
        // ~30s link before it times out with no keepalive running, and waiting on
        // a round-trip confirm burned that window with nothing sent at all
        // (confirmed live 2026-09-07: gun went back to MODE-CHANGED [20 00] before
        // any GAME-CONTENTS reply ever arrived). The dev's own steer was to send a
        // correctly-formed WRITE-GAME (already carries the mode-relevant flags/
        // BData) and CHANGE-MODE, not to gate one behind the other.
        pendingGameContentsConfirm = true
        thread(start = true) {
            Thread.sleep(400)
            if (!transmitting) return@thread
            appendLogLine("TX  SEND_HOST_GAME READ-GAME (informational)")
            Log.d(TAG, "TX SEND_HOST_GAME READ-GAME (informational)")
            sendBlock(0xA2, emptyList())

            Thread.sleep(400)
            if (!transmitting) return@thread
            pendingGameContentsConfirm = false
            appendLogLine("TX  SEND_HOST_GAME CHANGE-MODE [40 44]")
            Log.d(TAG, "TX SEND_HOST_GAME CHANGE-MODE [40 44]")
            sendBlock(0xE0, listOf(0x40, 0x44))
        }
    }

    private fun parseHostGameData(gameHex: String?): List<Int>? {
        if (gameHex.isNullOrBlank()) return defaultHostGameData()

        val parsed = parseHexBytes(gameHex)
        if (parsed == null || parsed.size != 17) {
            appendLogLine("TX  invalid SEND_HOST_GAME payload - expected exactly 17 data bytes")
            Log.w(TAG, "Invalid SEND_HOST_GAME payload: $gameHex")
            return null
        }
        return parsed
    }

    private fun defaultHostGameData(): List<Int> {
        return listOf(
            0x01,       // Game ID
            0x05,       // Game length minutes
            0x0A,       // Health tags
            0xFF, 0xFF, // Reload ammo, LSB/MSB; unlimited
            0x0A,       // Shields seconds
            0x00,       // Mega-Tags
            0x00,       // Flags1: no special modes
            0x01,       // Flags2: minimal valid Number-of-Teams field; no zone options
            0x00,       // Flags3: no optional beacons/full-auto flags
            0x1E,       // Starting ammo
            0x00,       // Sleep timeout disabled
            // BData12-16 named by a 2026-09-07 forum lead (CLAUDE_DISCOVERED.md) -
            // unverified against real hardware until this test sequence runs.
            0x01,       // BData12: Player ID
            0x05,       // BData13: Countdown Seconds
            0x01,       // BData14: Group1 Players Bitmask - this device is player 1
            0x00,       // BData15: Group2 Players Bitmask - no players
            0x00        // BData16: Group3 Players Bitmask - no players
        )
    }

    private fun isDeviceToTaggerBlock(blockType: Int): Boolean {
        return blockType in 0x80..0xFF
    }

    private fun forceMusicVolumeForTx() {
        val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val current = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        val maxVolume = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        if (previousMusicVolume == null) previousMusicVolume = current

        try {
            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, maxVolume, 0)
            val after = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
            Log.d(TAG, "TX volume STREAM_MUSIC before=$current max=$maxVolume after=$after")
            appendLogLine("TX  volume media before=$current max=$maxVolume after=$after")
        } catch (e: SecurityException) {
            Log.w(TAG, "TX volume set failed before=$current max=$maxVolume", e)
            appendLogLine("TX  volume set failed; media before=$current max=$maxVolume")
        }
    }

    private fun restoreMusicVolumeAfterTx() {
        val previous = previousMusicVolume ?: return
        previousMusicVolume = null
        val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        try {
            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, previous, 0)
            Log.d(TAG, "TX volume restored STREAM_MUSIC=$previous")
        } catch (e: SecurityException) {
            Log.w(TAG, "TX volume restore failed target=$previous", e)
        }
    }

    private fun framesForBits(bits: List<Int>): Int {
        var frames = 0
        for (bit in bits) frames += if (bit == 1) sampleRate / 2000 else sampleRate / 4000
        return frames
    }

    private fun txLatencySnapshot(): String {
        val track = activeTrack ?: return "txLatency=unavailable"
        val playbackHead = track.playbackHeadPosition.toLong()
        val written = synchronized(txStatsLock) { txFramesWritten }
        val queuedFrames = max(0L, written - playbackHead)
        val queuedMs = queuedFrames * 1000 / sampleRate
        return "txWrittenFrames=$written playbackHeadFrames=$playbackHead queuedFrames=$queuedFrames queuedMs=$queuedMs"
    }

    // --- Synchronized TX/RX raw PCM capture (diagnostic only) ---
    //
    // Goal: distinguish "gun never replies" from "gun replies but our own TX is
    // corrupting reception right when it would arrive" without trusting the existing
    // AFSK decoder, by dumping raw samples for offline inspection (same pattern as the
    // one-off analyze_wav.py scripts used earlier this project, not saved in-repo).
    // Ring buffers always run while RX/TX are active so a capture gets "before" data for
    // free; only the "after" buffers need to be armed. Not synchronized to hardware frame
    // position (AudioRecord.getTimestamp() needs API 24, this phone is API 23) - offline
    // analysis should locate the actual A2/5D burst by re-running zero-crossing detection
    // against the dumped samples themselves, using the logged wall-clock time of the
    // "TX A2 READ-GAME" line (already in logcat) only as an approximate search anchor.

    private fun onRxSamples(buffer: ShortArray, read: Int) {
        var shouldFinish = false
        synchronized(captureLock) {
            for (i in 0 until read) {
                rxRing[rxRingPos] = buffer[i]
                rxRingPos = (rxRingPos + 1) % rxRing.size
                rxRingCount++
            }
            val after = rxAfter
            if (captureActive && after != null) {
                val n = minOf(read, after.size - rxAfterPos)
                if (n > 0) {
                    System.arraycopy(buffer, 0, after, rxAfterPos, n)
                    rxAfterPos += n
                }
            }
            shouldFinish = captureActive && System.currentTimeMillis() - captureStartWallMs >= CAPTURE_AFTER_MS
        }
        if (shouldFinish) finishCapture()
    }

    private fun onTxSamples(buf: ShortArray) {
        var shouldFinish = false
        synchronized(captureLock) {
            for (i in buf.indices) {
                txRing[txRingPos] = buf[i]
                txRingPos = (txRingPos + 1) % txRing.size
                txRingCount++
            }
            val after = txAfter
            if (captureActive && after != null) {
                val n = minOf(buf.size, after.size - txAfterPos)
                if (n > 0) {
                    System.arraycopy(buf, 0, after, txAfterPos, n)
                    txAfterPos += n
                }
            }
            shouldFinish = captureActive && System.currentTimeMillis() - captureStartWallMs >= CAPTURE_AFTER_MS
        }
        if (shouldFinish) finishCapture()
    }

    private fun snapshotRing(ring: ShortArray, pos: Int, count: Long): ShortArray {
        if (count < ring.size) return ring.copyOfRange(0, pos)
        val out = ShortArray(ring.size)
        System.arraycopy(ring, pos, out, 0, ring.size - pos)
        System.arraycopy(ring, 0, out, ring.size - pos, pos)
        return out
    }

    private fun audioTrackTimestampString(): String {
        val ts = AudioTimestamp()
        val ok = activeTrack?.getTimestamp(ts) ?: false
        return if (ok) "framePosition=${ts.framePosition} nanoTime=${ts.nanoTime}" else "unavailable"
    }

    private fun audioRecordTimestampString(): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return "unavailable (needs API 24, this device is API ${Build.VERSION.SDK_INT})"
        val ts = AudioTimestamp()
        val result = activeRecord?.getTimestamp(ts, AudioTimestamp.TIMEBASE_MONOTONIC) ?: -1
        return if (result == 0) "framePosition=${ts.framePosition} nanoTime=${ts.nanoTime}" else "unavailable (result=$result)"
    }

    private fun startCapture() {
        Log.d(TAG, "CAPTURE_START received, decoding=$decoding transmitting=$transmitting")
        if (!decoding || !transmitting) {
            Log.d(TAG, "CAPTURE requires both Live Decode and TX running")
            appendLogLine("CAPTURE requires both Live Decode and TX running")
            return
        }
        val trackTsStart: String
        synchronized(captureLock) {
            if (captureActive) {
                Log.d(TAG, "CAPTURE already running")
                appendLogLine("CAPTURE already running")
                return
            }
            captureStartWallMs = System.currentTimeMillis()
            rxAfter = ShortArray((sampleRate * CAPTURE_AFTER_MS / 1000).toInt())
            rxAfterPos = 0
            txAfter = ShortArray((sampleRate * CAPTURE_AFTER_MS / 1000).toInt() * 2)
            txAfterPos = 0
            captureActive = true
            trackTsStart = audioTrackTimestampString()
        }
        Log.d(TAG, "CAPTURE started wallMs=$captureStartWallMs trackTs=$trackTsStart")
        appendLogLine("CAPTURE started - ${CAPTURE_AFTER_MS}ms forward, ~${CAPTURE_BEFORE_SEC}s back - send your probe block now")
    }

    private fun finishCapture() {
        val rxBefore: ShortArray
        val txBefore: ShortArray
        val rxAfterData: ShortArray
        val txAfterData: ShortArray
        val trackTsEnd: String
        val recordTsEnd: String
        synchronized(captureLock) {
            if (!captureActive) return
            captureActive = false
            rxBefore = snapshotRing(rxRing, rxRingPos, rxRingCount)
            txBefore = snapshotRing(txRing, txRingPos, txRingCount)
            rxAfterData = rxAfter?.copyOf(rxAfterPos) ?: ShortArray(0)
            txAfterData = txAfter?.copyOf(txAfterPos) ?: ShortArray(0)
            rxAfter = null
            txAfter = null
            trackTsEnd = audioTrackTimestampString()
            recordTsEnd = audioRecordTimestampString()
        }

        val stamp = captureStartWallMs
        val rxFull = rxBefore + rxAfterData
        val txFull = txBefore + txAfterData
        writeRawPcm("rx_capture_$stamp.raw", rxFull)
        writeRawPcm("tx_capture_$stamp.raw", txFull)

        val metadata = """
            sampleRate=$sampleRate
            rxFormat=mono,16-bit signed little-endian
            txFormat=stereo interleaved (left=data channel, right=silent while transmitting),16-bit signed little-endian
            rxBeforeSamples=${rxBefore.size}
            rxAfterSamples=${rxAfterData.size}
            txBeforeSamples=${txBefore.size}
            txAfterSamples=${txAfterData.size}
            captureStartWallClockMs=$stamp
            audioTrackTimestampAtEnd=$trackTsEnd
            audioRecordTimestampAtEnd=$recordTsEnd
            note=locate the probe block by cross-referencing the "TX A2 READ-GAME" logcat line's wall-clock time against captureStartWallClockMs, then re-run zero-crossing bit detection against the dumped samples directly - not synchronized to hardware frame position on this API 23 device
        """.trimIndent()
        File(getExternalFilesDir(null), "capture_$stamp.txt").writeText(metadata)

        Log.d(TAG, "CAPTURE finished rx=${rxFull.size} tx=${txFull.size}")
        appendLogLine("CAPTURE saved: rx_capture_$stamp.raw tx_capture_$stamp.raw capture_$stamp.txt")
    }

    private fun writeRawPcm(name: String, samples: ShortArray) {
        val bytes = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (s in samples) bytes.putShort(s)
        FileOutputStream(File(getExternalFilesDir(null), name)).use { it.write(bytes.array()) }
    }
}
