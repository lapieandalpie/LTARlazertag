package com.lazertag.ltarprobe

import android.os.Handler
import android.os.Looper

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

    private var lastHealth: Int? = null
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
}
