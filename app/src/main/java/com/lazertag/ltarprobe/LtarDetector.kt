package com.lazertag.ltarprobe

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import kotlin.concurrent.thread
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sqrt

/** What is plugged into the 3.5 mm jack, as far as this app cares. */
enum class JackState {
    /** Nothing on the jack. */
    NONE,

    /** A headset with a microphone was plugged in; the phone is listening whether it is an LTAR. */
    CHECKING,

    /** An LTAR (switched on) is on the jack. Stays until the plug comes out. */
    LTAR,

    /** Headphones, or a headset that is silent (an LTAR that is still switched off looks the same). */
    HEADPHONES,

    /** A headset is plugged in, but without the microphone permission the phone cannot hear an LTAR. */
    NO_MICROPHONE,
}

/**
 * Recognises an LTAR on the headphone jack: plug it in, switch it on, and [onState] reports [JackState.LTAR].
 *
 * The check only ever LISTENS. A switched-on LTAR puts a strong 2 kHz idle tone (its "mark") on the microphone line by
 * itself; headphones bring near silence. Nothing is played during the check: headphones would get the data tones at full
 * media volume. The carrier and the volume boost start only after [JackState.LTAR] has been reported.
 *
 * An LTAR that is silent when plugged in (still switched off) is listened for again every few seconds for
 * [RELISTEN_FOR_MS], so switching it on afterwards is enough.
 *
 * The approach (listen for the idle tone, never transmit first) follows what NovaCoil found on two LTARs and two Galaxy A8.
 * [onState] is always called on the main thread. Needs the RECORD_AUDIO permission, and Android 6.0 (API 23).
 */
class LtarDetector(
    private val context: Context,
    private val onState: (JackState) -> Unit,
) {
    private val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val main = Handler(Looper.getMainLooper())
    private val probeLock = Object()

    @Volatile var state = JackState.NONE
        private set

    /** Bumped (main thread only) to cancel the running check; a check thread whose number is stale gives up. */
    @Volatile private var generation = 0

    /** The generation of the check thread that is running; a check counts as running only while it is still the newest. */
    @Volatile private var activeCheck = -1
    private val checkRunning: Boolean get() = activeCheck == generation
    private var started = false

    private val callback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
            if (addedDevices.any { it.isSink && it.type in JACK_TYPES }) refresh()
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            if (removedDevices.any { it.isSink && it.type in JACK_TYPES }) refresh()
        }
    }

    /** Starts watching the jack. Android reports a device that is already plugged in right away. */
    fun start() {
        if (started) return
        started = true
        audio.registerAudioDeviceCallback(callback, main)
    }

    fun stop() {
        if (!started) return
        started = false
        generation++
        audio.unregisterAudioDeviceCallback(callback)
    }

    /**
     * Looks at what is on the jack now. A plug that is already recognised or being checked is left alone, unless [force] is
     * set (after the microphone permission was granted).
     */
    fun refresh(force: Boolean = false) {
        val sink = jackOutput()
        when {
            sink == null -> {
                generation++
                setState(JackState.NONE)
            }
            sink.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> {
                generation++
                setState(JackState.HEADPHONES)
            }
            !force && (state == JackState.LTAR || checkRunning) -> Unit
            else -> startCheck()
        }
    }

    private fun startCheck() {
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            generation++
            setState(JackState.NO_MICROPHONE)
            return
        }
        val mine = ++generation
        setState(JackState.CHECKING)
        activeCheck = mine
        thread(name = "ltar-detect") {
            try {
                var heard = listen(LISTEN_MS)
                if (mine != generation) return@thread
                post(mine, if (heard) JackState.LTAR else JackState.HEADPHONES)
                val until = SystemClock.elapsedRealtime() + RELISTEN_FOR_MS
                while (!heard && mine == generation && SystemClock.elapsedRealtime() < until) {
                    Thread.sleep(RELISTEN_EVERY_MS)
                    if (mine != generation) return@thread
                    heard = listen(RELISTEN_MS)
                    if (heard) post(mine, JackState.LTAR)
                }
            } finally {
                // a finished or cancelled check must not clear the mark of a newer one
                if (activeCheck == mine) activeCheck = -1
            }
        }
    }

    private fun post(mine: Int, newState: JackState) {
        main.post { if (mine == generation) setState(newState) }
    }

    private fun setState(newState: JackState) {
        if (newState == state) return
        state = newState
        Log.i(TAG, "Jack: $newState")
        onState(newState)
    }

    private fun listen(millis: Long): Boolean = synchronized(probeLock) {
        try {
            probe(millis)
        } catch (e: Exception) {
            Log.w(TAG, "Jack: LTAR check failed", e)
            false
        }
    }

    /** Listens silently at the jack's microphone for [millis]. Plays nothing. True if the LTAR's idle tone is there. */
    private fun probe(millis: Long): Boolean {
        // Android reports the jack's output first and its microphone about 0.15 s later: wait for both
        var output: AudioDeviceInfo? = null
        var input: AudioDeviceInfo? = null
        val waitUntil = SystemClock.elapsedRealtime() + DEVICES_WAIT_MS
        while (SystemClock.elapsedRealtime() < waitUntil) {
            output = jackOutput()
            input = jackInput()
            if (output != null && input != null) break
            Thread.sleep(DEVICES_POLL_MS)
        }
        if (output == null || input == null) {
            Log.i(TAG, "Jack: no headset output and microphone (output=$output, microphone=$input)")
            return false
        }

        val minBuf = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (minBuf <= 0) return false
        val bufferBytes = max(minBuf, RATE / 5 * 2) * 2
        val record = openRecorder(bufferBytes) ?: return false

        var low = 0.0
        var high = 0.0
        var windows = 0
        var peak = 0
        try {
            record.setPreferredDevice(input)
            record.startRecording()
            val heard = ShortArray(RATE / 10)
            val wanted = RATE * millis / 1000
            var frames = 0L
            var failures = 0
            while (frames < wanted && failures < MAX_READ_FAILURES) {
                val read = record.read(heard, 0, heard.size)
                if (read <= 0) {
                    failures++
                    continue
                }
                frames += read
                for (i in 0 until read) peak = max(peak, kotlin.math.abs(heard[i].toInt()))
                low += goertzel(heard, read, LOW_HZ)
                high += goertzel(heard, read, HIGH_HZ)
                windows++
            }
        } finally {
            record.stop()
            record.release()
        }
        if (windows == 0) return false
        val lowAvg = low / windows
        val highAvg = high / windows
        val ltar = lowAvg >= LTAR_IDLE_MIN && lowAvg > highAvg * IDLE_DOMINANCE
        // the numbers matter: they are how the thresholds get tuned for a new phone
        Log.i(
            TAG,
            "Jack: listened %d ms at the microphone, nothing played: 2 kHz %.4f, 4 kHz %.4f, peak %d, windows %d -> %s"
                .format(millis, lowAvg, highAvg, peak, windows, if (ltar) "LTAR" else "silent"),
        )
        return ltar
    }

    /** The unprocessed source keeps the phone's AGC and filters off the tone (API 24+); older phones use the plain mic. */
    private fun openRecorder(bufferBytes: Int): AudioRecord? {
        val sources = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            intArrayOf(MediaRecorder.AudioSource.UNPROCESSED, MediaRecorder.AudioSource.MIC)
        } else {
            intArrayOf(MediaRecorder.AudioSource.MIC)
        }
        for (source in sources) {
            val record = AudioRecord(
                source,
                RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferBytes,
            )
            if (record.state == AudioRecord.STATE_INITIALIZED) return record
            record.release()
        }
        Log.w(TAG, "Jack: AudioRecord did not initialise")
        return null
    }

    /** Strength of one frequency in a block of samples, relative to full scale (Goertzel). */
    private fun goertzel(samples: ShortArray, count: Int, hz: Double): Double {
        val coefficient = 2 * cos(2 * PI * hz / RATE)
        var s1 = 0.0
        var s2 = 0.0
        for (i in 0 until count) {
            val s = samples[i] / SHORT_FULL + coefficient * s1 - s2
            s2 = s1
            s1 = s
        }
        val power = s1 * s1 + s2 * s2 - coefficient * s1 * s2
        return 2 * sqrt(max(power, 0.0)) / count
    }

    private fun jackOutput(): AudioDeviceInfo? {
        val outputs = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).filter { it.type in JACK_TYPES }
        return outputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET } ?: outputs.firstOrNull()
    }

    private fun jackInput(): AudioDeviceInfo? =
        audio.getDevices(AudioManager.GET_DEVICES_INPUTS).firstOrNull { it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET }

    private companion object {
        const val TAG = "LtarProbe"
        const val RATE = 48_000
        const val SHORT_FULL = 32768.0
        const val LOW_HZ = 2_000.0
        const val HIGH_HZ = 4_000.0

        /** First listen after plugging in. */
        const val LISTEN_MS = 1_500L

        /** After silence: listened again this long, this often, for this long (an LTAR switched on after plugging in). */
        const val RELISTEN_MS = 500L
        const val RELISTEN_EVERY_MS = 2_000L
        const val RELISTEN_FOR_MS = 10 * 60_000L

        const val DEVICES_WAIT_MS = 2_000L
        const val DEVICES_POLL_MS = 50L
        const val MAX_READ_FAILURES = 20

        /**
         * The 2 kHz strength (Goertzel, per 0.1 s) from which on the idle tone counts. NovaCoil measured 0.21 for a
         * switched-on LTAR and 0.0000 for headphones on a Galaxy A8; to be re-checked on this app's phones (see the log).
         */
        const val LTAR_IDLE_MIN = 0.05

        /** The idle tone is 2 kHz alone: far stronger than 4 kHz. */
        const val IDLE_DOMINANCE = 20.0

        val JACK_TYPES = setOf(AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES)
    }
}
