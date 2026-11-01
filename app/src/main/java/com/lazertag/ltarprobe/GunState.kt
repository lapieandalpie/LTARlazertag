package com.lazertag.ltarprobe

import android.os.Handler
import android.os.Looper
import android.util.Log

/**
 * In-process bridge between MainActivity's decode loop (which owns the real
 * Smart Device link) and CameraTestActivity's HUD (which has no link of its
 * own). MainActivity calls the update-/on-prefixed functions from onBlockReceived;
 * CameraTestActivity registers as `listener` to react on the main thread.
 *
 * Field semantics come straight from this project's own live-tested findings
 * (CLAUDE_DISCOVERED.md TAGGER-STATUS sections) - not guessed:
 *  - b2 = health, b3 = ammo, b6 = shield pool, b1 bit2 (0x04) = shield active.
 *  - A "hit" is inferred from b2 decreasing between ticks - a real landed hit
 *    produces NO discrete event block of its own, only this field change.
 *  - Likewise, a "fired" event is inferred from b3 (ammo) decreasing between
 *    ticks. PRIORITY-UPDATE [0x20,0x81] was originally used for this
 *    ("own trigger fired", confirmed 2026-09-03) but a 2026-09-07 live
 *    block-diff session found its exact byte1 value isn't stable ([20,01]
 *    and [08,01] both seen for real trigger pulls in the same session) and
 *    it sometimes doesn't appear at all for a confirmed shot - see the
 *    comment on `fired` in updateFromTaggerStatus below.
 *  - Team number is NOT reliably readable from TAGGER-STATUS's b0 alone (only
 *    one data point, b0=0x10 for a Team 2 game, never confirmed against
 *    Team 1/3) - so team is fetched properly via READ-VARIABLE [19] once a
 *    game start is detected, mirroring the real confirmed working query.
 */
object GunState {

    @Volatile var health: Int = 10
        private set
    @Volatile var ammo: Int = 10
        private set
    @Volatile var shieldPool: Int = 0
        private set
    @Volatile var shieldActive: Boolean = false
        private set

    const val TEAM_UNKNOWN = -1
    const val TEAM_SYNCING = -2
    // Polled but got no VARIABLE-CONTENTS[19,..] reply within the timeout - the
    // observed real-world case for a solo/no-team game (2026-09-04 live test).
    // Distinct from TEAM_UNKNOWN so a caller can tell "never asked" from
    // "asked and got silence", and distinct from TEAM_SYNCING so the HUD
    // doesn't hang on "SYNCING..." forever.
    const val TEAM_NONE = -3
    @Volatile var team: Int = TEAM_UNKNOWN
        private set

    enum class GameState {
        /** No game: the LTAR sits in setup. The HUD offers "Start Game". */
        IDLE,

        /** The app wrote its game and started it (or a countdown is running); waiting for the LTAR's "playing". */
        STARTING,
        PLAYING,

        /** Health ran out (or the game ended): the HUD shows "Game over". The player is still "in" until "Leave Game". */
        OVER,
    }

    @Volatile var gameState: GameState = GameState.IDLE
        private set

    /** The audio link to a recognised LTAR is up and authenticated: commands will be answered. */
    @Volatile var linkReady: Boolean = false
        private set

    const val TEAM_NOT_CHOSEN = -1

    /** FREE_FOR_ALL is team 0; 1-3 are the teams. */
    const val FREE_FOR_ALL = 0

    /**
     * What the player picked with the HUD's team button: [TEAM_NOT_CHOSEN] ("Choose Team"), [FREE_FOR_ALL] or 1-3.
     * It is what a game starts with, and it is written to the LTAR as soon as it is picked. The number the tagger
     * reports ([team]) is only read, never shown as the choice.
     */
    @Volatile var chosenTeam: Int = TEAM_NOT_CHOSEN
        private set

    /** The button's next pick: Choose Team -> Team 1 -> Team 2 -> Team 3 -> Free for all -> Team 1 ... Returns it. */
    fun cycleTeam(): Int {
        val next = when (chosenTeam) {
            TEAM_NOT_CHOSEN -> 1
            1, 2 -> chosenTeam + 1
            3 -> FREE_FOR_ALL
            else -> 1
        }
        chosenTeam = next
        mainHandler.post { listener?.onGameStateChanged() }
        return next
    }

    /** Text of the HUD's team button. */
    fun teamLabel(): String = when (chosenTeam) {
        TEAM_NOT_CHOSEN -> "Choose Team"
        FREE_FOR_ALL -> "Free for all"
        else -> "Team $chosenTeam"
    }

    const val MODE_UNKNOWN = -1
    const val MODE_SETUP = 2

    /**
     * The LTAR's own mode (high nibble of the last MODE-CHANGED / GAME-MODE it sent), or [MODE_UNKNOWN] until it has
     * reported one. The app asks (READ-MODE) as soon as the link is up: the LTAR sends no TAGGER-STATUS in setup, so
     * health cannot tell (measured 2026-10-31: no status at all before a game starts).
     */
    @Volatile var lastMode: Int = MODE_UNKNOWN
        private set

    /**
     * "Start Game" is offered only while the LTAR itself sits in setup. A player who left or died stays in mode 6
     * (tagged out) until the LTAR is switched off and on - and the LTAR keeps that, so the lock needs no state of its
     * own: it survives unplugging and restarting the app, and it ends exactly with a power cycle.
     */
    val canStartGame: Boolean
        get() = linkReady && lastMode == MODE_SETUP

    fun setLinkReady(ready: Boolean) {
        if (linkReady == ready) return
        linkReady = ready
        // what the LTAR last reported is stale once the link is gone: ask again when it is back
        if (!ready) lastMode = MODE_UNKNOWN
        mainHandler.post { listener?.onGameStateChanged() }
    }

    fun setGameState(state: GameState) {
        if (gameState == state) return
        Log.i("LtarProbe", "GAME state $gameState -> $state (health=$health ammo=$ammo)")
        gameState = state
        // a new game must not see the last game's numbers as "changes" (a stale 0 health is not a fresh death)
        if (state == GameState.STARTING) {
            lastHealth = null
            lastHealthForGameOver = null
            lastAmmo = null
        }
        mainHandler.post { listener?.onGameStateChanged() }
    }

    /**
     * Follows the LTAR's own MODE-CHANGED block (byte 0: mode in the high nibble). Modes from the Lazerswarm wiki:
     * 0 sleep, 2 setup, 4 countdown, 5 play, 6 tagged out, 7 game over, 8 debrief.
     */
    fun onModeChanged(data: List<Int>) {
        if (data.isEmpty()) return
        val mode = data[0] shr 4
        val modeChanged = mode != lastMode
        // an LTAR that is "out" is asked again every few seconds: only a real change is worth a log line
        if (modeChanged || gameState == GameState.STARTING) {
            Log.i("LtarProbe", "GAME mode %s (state %s)".format(data.joinToString(" ") { "%02X".format(it) }, gameState))
        }
        lastMode = mode
        when (mode) {
            0 -> setGameState(GameState.IDLE)
            // a stray setup block while our own start is under way is not "game left"
            2 -> if (gameState != GameState.STARTING) setGameState(GameState.IDLE)
            4 -> if (gameState == GameState.IDLE) setGameState(GameState.STARTING)
            5 -> setGameState(GameState.PLAYING)
            // also when the app meets an LTAR that is already out: it shows "Game over", not a Start Game it cannot use
            6, 7, 8 -> if (gameState == GameState.PLAYING || gameState == GameState.IDLE) setGameState(GameState.OVER)
        }
        // the Start Game button depends on the mode (canStartGame) even when the game state itself stayed the same
        if (modeChanged) mainHandler.post { listener?.onGameStateChanged() }
    }

    private var lastHealth: Int? = null
    private var lastHealthForGameOver: Int? = null
    private var lastAmmo: Int? = null
    private var lastTeamPollMs = 0L
    private var pollGeneration = 0
    // This link has repeatedly shown real command replies taking 10-30+s to
    // come back (documented command-injection sessions, e.g. FIRE-TAG's
    // ~30s TX queue delay) - a short timeout here was confirmed live
    // 2026-09-04 to fire before a real "TEAM 2" reply arrived, showing
    // "NO TEAM" for an actual team-2 game. 15s trades a slower fallback for
    // not calling a real answer "no team" prematurely; a reply that arrives
    // even after this fires still corrects the display (onTeamConfirmed
    // always overwrites current state, doesn't check pollGeneration).
    private const val TEAM_POLL_TIMEOUT_MS = 15000L
    private val mainHandler = Handler(Looper.getMainLooper())

    var listener: GunStateListener? = null

    fun updateFromTaggerStatus(data: List<Int>) {
        if (data.size < 7) return
        val b1 = data[1]
        val b2 = data[2]
        val b3 = data[3]
        val b6 = data[6]

        val hit = lastHealth != null && b2 < lastHealth!!
        // Sole trigger for the fire-bolt animation, as of 2026-09-07. Was
        // previously PRIORITY-UPDATE [0x20,0x81] only ("own trigger fired");
        // a live block-diff session (chasing the open-space trigger-lockup
        // bug) showed that code is NOT stable - same real trigger pulls
        // produced [20,01] in one game and [08,01] at a reload in the same
        // session, and a later burst of confirmed ammo-dropping shots
        // produced NO PRIORITY-UPDATE at all ("now NO laser animations are
        // triggering" - live-reported same session). A 2026-09-06 attempt to
        // run ammo-drop detection ALONGSIDE the PRIORITY-UPDATE trigger
        // caused a visible double-fire on the ticks where both landed for
        // the same shot ("the double lasers isn't great") - so this replaces
        // that trigger rather than adding to it. Ammo (b3) dropping is the
        // one signal that has been reliable every session so far - it's what
        // already drives the HUD's own ammo readout.
        val fired = lastAmmo != null && b3 < lastAmmo!!
        lastHealth = b2
        lastAmmo = b3
        health = b2
        ammo = b3
        shieldActive = (b1 and 0x04) != 0
        shieldPool = b6

        // Game over: health went from above 0 to 0 while playing. Needs the observed drop (not just "is 0"): the status
        // right after a start can still carry the last game's 0.
        val before = lastHealthForGameOver
        lastHealthForGameOver = b2
        if (gameState == GameState.PLAYING && before != null && before > 0 && b2 == 0) {
            setGameState(GameState.OVER)
        }

        mainHandler.post {
            listener?.onStatsUpdated(hit)
            if (fired) listener?.onFired()
        }
    }

    // History: disabled 2026-09-04 for a control test isolating it from the
    // ONE-shot-then-stuck trigger-lockup investigation (confirmed NOT a
    // factor for that bug - identical lockup still occurred with this off,
    // traced instead to a floating phone ground when untethered). Disabled
    // again 2026-09-06 alongside CHANGE-MODE's auto-send while isolating the
    // premature-~30s-game-over regression - that regression was confirmed
    // fixed by disabling CHANGE-MODE's auto-send specifically (live-tested,
    // "all working fine"), so this flag was never actually confirmed guilty
    // for that symptom, just disabled out of caution during the isolation.
    // Briefly re-enabled 2026-09-06 (continued) at user request to test
    // whether it was really an issue, then reverted back off same session
    // ("no. leave it off") before any test actually ran - user is instead
    // homing in on a live trigger-lockup-in-open-space reproduction (see the
    // IR-bounce section below) and didn't want this variable moving during
    // that test. Stays off until asked again. The trigger it would ride
    // (MODE-CHANGED[50,10], see onGameStartDetected call site in
    // MainActivity) already only fires once the start-game sequence
    // completes - i.e. after the countdown is over - so whenever this does
    // get re-tested, no separate "wait for countdown" gate is needed.
    @Volatile var autoTeamPollEnabled = false

    /** Returns true if this call should actually trigger a READ-VARIABLE [19] send (debounced). */
    fun onGameStartDetected(): Boolean {
        if (!autoTeamPollEnabled) return false
        val now = System.currentTimeMillis()
        if (now - lastTeamPollMs < 3000L) return false
        lastTeamPollMs = now
        team = TEAM_SYNCING
        lastHealth = null
        lastAmmo = null
        val myGen = ++pollGeneration
        mainHandler.post { listener?.onTeamSyncing() }
        mainHandler.postDelayed({
            // Only fires if nothing (a newer poll, a real reply) has moved the
            // state on since this specific poll was issued - confirmed live
            // 2026-09-04: a solo/no-team game never replies to READ-VARIABLE[19]
            // at all, so without this the HUD hung on "SYNCING..." forever.
            if (pollGeneration == myGen && team == TEAM_SYNCING) {
                team = TEAM_NONE
                listener?.onTeamTimeout()
            }
        }, TEAM_POLL_TIMEOUT_MS)
        return true
    }

    fun onTeamConfirmed(value: Int) {
        pollGeneration++ // invalidate any pending timeout from this or an earlier poll
        team = value
        mainHandler.post { listener?.onTeamConfirmed(value) }
    }
}

interface GunStateListener {
    fun onStatsUpdated(hit: Boolean)
    fun onFired()
    fun onTeamSyncing()
    fun onTeamConfirmed(team: Int)
    fun onTeamTimeout()

    /** The game state ([GunState.gameState]) or the link ([GunState.linkReady]) changed; always on the main thread. */
    fun onGameStateChanged() {}
}
