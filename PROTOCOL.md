# LTAR Smart Device Protocol - Field Notes

> **Work in progress - parts of this are probably wrong.**
>
> These are findings from reverse-engineering one hobby project against two
> real LTAR guns and two Android phones (a Vodafone Smart Mini 7 and a Samsung
> Galaxy A3), collected in August-October 2026. The October findings (square
> wave, recognition, game control) were cross-checked against NovaCoil's notes
> (`docs/ltar.md`, branch `feature/ltar`), which reached the same results on
> two LTARs and two Galaxy A8. Several earlier conclusions in this project turned
> out to be wrong and were later overturned. The ones known to be wrong have
> been left out, but anything here could be next. Treat it as a starting point
> for your own testing, not a specification.
>
> Every finding is labelled with how well it is backed up:
>
> | Label | Meaning |
> |-------|---------|
> | **Tested** | Observed on real hardware, usually more than once. Still only one phone and a handful of sessions. |
> | **Reference** | Taken from the [SmartDeviceDebugger](https://github.com/astrospark/SmartDeviceDebugger) source or the [Lazerswarm wiki](https://wiki.lazerswarm.com/wiki/Smart_Device_Protocol), not independently re-tested here unless stated. |
> | **Unconfirmed** | A working theory, a single observation, or a community tip that hasn't been tested. |
>
> Corrections are very welcome.

The README has the summary. This file has the detail behind it.

## 1. Physical layer

| Finding | Label |
|---------|-------|
| The link is the phone's 3.5mm TRRS jack (CTIA wiring: Tip = Left, Ring1 = Right, Ring2 = Ground, Sleeve = Mic). | Tested |
| **Left** channel = data from the phone to the gun. **Right** channel = audio played through the gun's speaker. | Tested |
| **Mic** (Sleeve) = data from the gun to the phone. | Tested |
| The gun sends no data blocks until the phone plays a carrier tone on the Left channel. Without it, the gun stays silent (apart from the idle tone below), even during a game. | Tested |
| When the phone has nothing to send, it plays continuous "mark" (2000 Hz). The gun's own idle output is the same. | Reference + Tested |
| **A switched-on gun puts a strong 2 kHz idle tone on the mic line by itself, before the phone plays anything.** Measured per 0.1 s window at 48 kHz with a Goertzel filter, relative to full scale: 2 kHz 0.63-0.81, 4 kHz 0.0003-0.0005 (peak about 28000). A switched-off gun and headphones give 0.0000. This is how the app recognises an LTAR without ever transmitting; threshold 2 kHz >= 0.05 and 20x stronger than 4 kHz. NovaCoil measured 0.21 on a Galaxy A8. | Tested (A3) + Reference (NovaCoil) |
| **The phone must transmit a square wave at full level on the Left channel.** A sine, a lower level, or data on both channels is not understood (NovaCoil). Here, with a sine, one reply came back to 17 keep-alives, 10 team reads and 9 WRITE-GAMEs in one session; with the square wave every keep-alive, read, team write and WRITE-GAME was answered, within about 0.3-0.5 s. | Tested (A3, A/B in one afternoon) + Reference (NovaCoil) |
| **Phone volume matters a lot.** On the test phone, commands were only reliably accepted at full media volume (15/15). At 14/15 the gun still talked, but stopped answering commands. | Tested (one phone) |
| Android's "safe headphone volume" limiter can silently cap volume at 10/15 on the headset route. On the test phone it had to be dismissed through the phone's own volume warning before full volume stuck. | Tested (one phone) |
| At full volume, the phone's receiver can pick up clean copies of its own transmissions. A phone-to-gun block type showing up on the receive side is probably echo, not a reply. | Tested |
| One other phone (a Moto G34 5G) detected the cradle as a "line" device with no microphone, so no app could receive the gun's data at all. See "Phone compatibility" below. | Tested (detection) |

### Phone compatibility: how phones decide what was plugged in

The wiring order is probably not the problem. The LTAR was designed around
the iPhone 4/4S, which uses the same CTIA order listed above, and the mic was
never on the Tip. Some older phones (many Nokia, Sony and Samsung models) used
the other common order, OMTP, which swaps Ground and Mic (Tip = Left,
Ring1 = Right, Ring2 = Mic, Sleeve = Ground). The cradle would not work on
those without an adapter. *Reference (general 3.5 mm standards), not tested
with the gun.*

What has changed is **accessory detection**. Current Android phones are built
to Google's
[3.5 mm headset jack device specification](https://source.android.com/docs/core/interaction/accessories/headset/jack-headset-spec),
which makes the phone classify the plug before it opens the mic path:

- Resistance between the 3rd and 4th contacts of at least 100 ohms means a
  4-contact plug (possible mic). Under 100 ohms means a 3-contact plug with no
  mic.
- A load on the audio outputs below 1 kOhm counts as **headphones**. Above
  5 kOhm counts as **line in**, which Android reports as a line-out device
  with no microphone.
- The CTIA order is required, and OMTP support is optional.
- The matching
  [accessory specification](https://source.android.com/docs/core/interaction/accessories/headset/plug-headset-spec)
  expects the mic itself to measure at least 1 kOhm DC, against a 1.8-2.9 V
  mic bias.

The gun isn't a headset. Its input on Left is probably a high-impedance
receiver rather than a speaker, and its output on the Mic contact is an audio
signal rather than an electret capsule that draws bias current. So a phone
that follows these rules strictly can decide it's a line device and never
offer a microphone. That would fit the Moto G34's "line" result. The test
phone (Android 6.0, MediaTek) did accept it as a headset with a mic. Phones
from the LTAR's era, before this specification, may have used looser checks,
but that hasn't been verified. *Reference (spec) / Unconfirmed (that this
explains the Moto G34).*

Possible fixes for a phone that reports "line", none tested:
- A resistor from Sleeve (Mic) to Ground, roughly 2.2 kOhm, so the mic contact
  draws bias current like a real capsule.
- A load from Left to Ground below 1 kOhm, so the phone sees "headphones"
  instead of "line in". This would also lower the signal level reaching the
  gun, and commands were already marginal below full volume.

## 2. Modulation and framing

| Finding | Label |
|---------|-------|
| AFSK: bit 1 (mark) = 2000 Hz, bit 0 (space) = 4000 Hz. | Reference + Tested |
| Each bit is exactly one full cycle of its tone, so the signal clocks itself. | Reference + Tested |
| Each byte: start bit (0), 8 data bits LSB-first, stop bit (1), plus one extra spacer bit (1) - 11 cycles per byte. | Reference + Tested |
| After a block's last byte, the sender adds 20 more mark cycles as a gap. | Reference + Tested |
| Receiver rule: after a stop bit, a new start bit within 10 mark bits continues the same block; 14 mark bits in a row ends the block. | Reference |
| Decoder tolerances used here (zero-crossing, 48 kHz sampling): mark = 9-48 samples per half-cycle, space = 2-8 samples per half-cycle, two matching half-cycles per bit. | Reference + Tested |
| The transmitter builds one precomputed cycle per tone: a square wave (+32767 for the first half, -32768 for the second) on the Left channel, silence on the Right. | Tested |

## 3. Blocks

A block is `[type] [0 or more data bytes] [checksum]`.

- **Checksum** = `(type + all data bytes) XOR 0xFF`, keeping the low 8 bits.
  Example: `A0 19` -> `0xA0 + 0x19 = 0xB9`, `0xB9 XOR 0xFF = 0x46`, so the
  block is `A0 19 46`. *Reference + Tested.*
- **Direction:** type `0x00-0x7F` = gun to phone, `0x80-0xFF` = phone to gun.
  The full name table (90 types) is in
  [`BlockTypeName.kt`](app/src/main/java/com/lazertag/ltarprobe/BlockTypeName.kt),
  ported from SmartDeviceDebugger. *Reference.* Many of these have never been
  seen in this project's traffic.

## 4. Connecting and staying connected

| Finding | Label |
|---------|-------|
| The gun always speaks first. Once it hears the carrier, it sends `CHALLENGE-CODE` (`0x4F`) with a 2-byte challenge. | Reference + Tested |
| The phone replies with `CHALLENGE-RESPONSE` (`0xEF`) and a 2-byte answer computed by a fixed bit-shuffle (not real encryption); see [`AuthenticationCode.kt`](app/src/main/java/com/lazertag/ltarprobe/AuthenticationCode.kt). | Reference + Tested |
| The first challenge came 17-25 s after the carrier started. The gun repeats the challenge every 15-90 seconds or so; answer each one. | Tested |
| **The gun answers commands long before the first challenge.** The keep-alive sent every 3 s from the start of the carrier was answered with `VARIABLE-CONTENTS [22 00]` on the first try (about 0.4 s, 1.4 s after recognition). The app counts that as "link up" and sends the keep-alive every 3 s only until then (NovaCoil does the same), then every 30 s. Waiting for the first challenge instead made the link look dead for 25 s. | Tested |
| Commands sent before the first challenge was answered - team write, `WRITE-GAME`, `CHANGE-MODE [41 10]` - worked and did not shut the gun down (16:00:26-27, the first challenge came at 16:00:30). An older note in this project said `CHANGE-MODE` before the handshake shuts the gun down; that was seen with the sine and has not been reproduced. | Tested |
| Keepalive: every 30 s, send `WRITE-VARIABLE` setting variable `0x22` (DeadMan Timer) to 0: `C0 22 00 1D`. The gun replies `VARIABLE-CONTENTS [22 00]`. | Reference + Tested |
| `WRITE-GAME` is only sent from setup (as NovaCoil does); it has not been tried with the square wave while a game is running. The nine unanswered attempts of the first session were all made with the sine, three of them in setup, so they say nothing about a running game. The earlier note that a game can only be started in a short window after power-on was made with the sine and has not held up: with the square wave three games were started from the phone in a row, with the gun left to setup in between (16:02-16:05). | Tested |

## 5. What the gun reports

### `TAGGER-STATUS` (`0x02`) - sent about once a second, 9 data bytes

| Byte | Meaning | Label |
|------|---------|-------|
| `b0` | Packed team/player: bits 3-4 = team (1-based), bits 0-2 = player (0-based), bits 5-6 = number of teams (0 = free-for-all "Grab & Go"), bit 7 = hunt-the-prey. Seen: `0x08` / `0x10` / `0x18` in team 1 / 2 / 3 games. | Reference (wiki) + Tested |
| `b1` | Flags: bits 0-1 = weapon mode, bits 2-3 = shield state, bit 6 = neutralized. Seen: `0x81` shield down, `0x85` shield up, `0x8D` shield cooling down. `0x8D` doesn't quite match the wiki's numbering (it gives 2 for cooldown; `0x8D` decodes to 3), so treat the exact values as unconfirmed. | Reference (wiki) + Tested |
| `b2` | Health. Drops only when you're hit. | Tested |
| `b3` | Loaded ammo. Drops on real trigger pulls, stops at 0. Max was 10 in the games tested. | Tested |
| `b4-b5` | Reload ammo (low byte, high byte). | Reference (wiki) |
| `b6` | Shield time remaining, in seconds. Counts down 1 per second while the shield is held up. | Tested |
| `b7` | Game clock, minutes. | Reference (wiki) + Tested |
| `b8` | Game clock, seconds (counts up in Grab & Go games). | Reference (wiki) + Tested |

Earlier notes in this project described `b7` and `b8` as an event counter and a
free-running tick. The wiki's game-clock reading replaced that and matched a
recorded session log exactly.

**Shield wind-down:** when the shield is lowered, `b6` plays a fixed
`4, 3, 2, 1` countdown before the shield bit clears, regardless of how much
time was left. *Tested, but the "always exactly 4" part hasn't been checked
with timed holds.*

**Status only during a game.** In setup (after power-on, before any game) no `TAGGER-STATUS` arrived in any of this October's sessions; the first one came with `MODE-CHANGED [50 10]`. Health and ammo can therefore not be read before a game - ask `READ-MODE` for the state instead (section 5, `GAME-MODE`). *Tested.*

**Status of a game started from the phone** (section 7): `b0` = `0x08` for a team-1 game and `0x18` for a team-3 game (the player ID that was written, team << 3), `b2` = 10 (the health that was written), `b3` = 10, `b4 b5` = `FF FF` (unlimited reloads), `b6` = `0x1E` (the shield seconds that were written). `b1` bit 7 (`0x80`) was set in most statuses and clear in some; no pattern found. Team 2 and free for all have not been started in a game yet. *Tested.*

### `PRIORITY-UPDATE` (`0x01`) - sent immediately when something happens

| Data | Meaning | Label |
|------|---------|-------|
| `[20 81]` | You fired (a real trigger pull, or a remote `FIRE-TAG`). | Tested |
| `[08 81]` | Ammo or shield was changed by something other than normal use (a reload, a forced shield drop). | Tested |
| `[40 81 04]` | You were hit, shield down. Health drops on the next status update. | Tested |
| `[40 85 84]` | You were hit with the shield up. Health doesn't drop. The `0x80` bit may mean "blocked". | Tested (event) / Unconfirmed (meaning of last byte) |

The second byte matches `TAGGER-STATUS` `b1`. In the first byte, bit 6 = hit
received, bit 5 = firing, bit 3 = reloading. *Reference (wiki).*

`TOOK-HIT` (`0x06`) has never been seen, despite its name. Being hit
showed up as the `PRIORITY-UPDATE [40 ...]` above. NovaCoil reports that it
appears once all reports are switched on (`ENABLE-REPORTS`, `E2`); this app has
never sent that. *Tested (absence) / Reference.*

In a game against a second LTAR, a hit came as `PRIORITY-UPDATE [40 80 08]`
(shield down) and cost exactly 1 health (10 -> 0 in ten hits). While the other
gun was within range, `PROXIMITY-DETECT` (`0x04`) `[22 62]` and `LOCKED-ON`
(`0x05`) `[22 62]` arrived about every 0.5 s - the LTAR's "danger" blocks, which
earlier sessions had not seen. *Tested.*

### `MODE-CHANGED` (`0x19`)

Byte 0 = mode (high 4 bits) and state (low 4 bits). Byte 1 = game-type
flags (`0x10` = Grab & Go). *Reference (wiki) + Tested.*

| Seen | Meaning |
|------|---------|
| `[20 00]` | Setup (seen at boot and before every trigger-started countdown) |
| `[40 10]`, `[41 10]`, `[42 10]` | Countdown start / running / end |
| `[50 10]` | Playing |
| `[61 12]` | Tagged out (health 0) |
| `[00 00]` | Sleep (gun going off) |

The high nibble of byte 0 is the mode: 0 sleep, 1 wake-up, 2 setup, 3 join (LTAR),
4 countdown, 5 play, 6 tagged out, 7 game over, 8 debrief, 9 join (LTTO)
(Lazerswarm wiki, "Mode Changed Block"). Seen here: 2, 4, 5 and 6.
`[60 12]` comes when the health reaches 0, `[61 12]` about 2 s later. A tagged-out
LTAR stayed in that mode for at least 35 s (it kept reporting health 0) and left
it only through a power cycle (a truncated status, then `MODE-CHANGED [20 00]`
about 2 s later) or through our own `CHANGE-MODE [20 00]`. *Tested.*

The game countdown also arrives as `COUNT-DOWN` (`0x18`). In a trigger-started
game it counts 10 to 0 once a second; after `CHANGE-MODE [41 10]` from the phone
only `[00 00 00 00]` comes, and `[42 10]`, `[50 10]` follow within 2 s. *Tested.*

### `GAME-MODE` (`0x40`) - the LTAR's answer to a mode command

The LTAR answers `CHANGE-MODE` and `READ-MODE` (`0xF0`) with `GAME-MODE`, the mode
it is in now (same byte layout as `MODE-CHANGED`): `[41 10]` after the start,
`[20 00]` after `CHANGE-MODE [20 00]` and in answer to `READ-MODE` in setup. The
`[20 00]` after `CHANGE-MODE [20 00]` came *without* a `MODE-CHANGED`, so a
listener must follow both block types. `READ-MODE` is answered in about 0.3 s.
*Tested.*

### `COMMAND-RESULT` (`0x50`) - the gun's answer to a phone command

Data = `[command type, result]`. Result `01` = OK and `05` = wrong data length
were both seen, and `03` came back for `LOWER-SHIELD` with the shield already
down (NovaCoil calls it "wrong state"; the community answer said "Error").
`02` Busy, `04` Invalid block type and `06` Invalid parameter come from a
community answer and haven't been checked against the wiki.
*Tested (01, 03, 05) / Unconfirmed (rest).*

Some commands get no `COMMAND-RESULT` at all when their data is wrong; they
are just ignored.

## 6. Commands the phone can send

Each command was tested during free-for-all games started from the gun's own
trigger. The **same command sometimes got no reply** - see "Unreliable
replies" below - so don't treat one silent attempt as proof that something
doesn't work.

| Command | Data | Result | Label |
|---------|------|--------|-------|
| `READ-VARIABLE` `0xA0` | `[variable]` | Replies `VARIABLE-CONTENTS` `0x20 [variable, value]`. `A0 19 46` read the team number (2) correctly once; later repeats sometimes got no reply (sine). With the square wave every read was answered in about 0.35 s; in setup the team variable reads 0 until something is written. | Tested |
| `WRITE-VARIABLE` `0xC0` | `[variable, value]` | Replies `VARIABLE-CONTENTS` with the new value. Worked for `0x22` (keepalive) and `0x08` = 1 (Host ID). `0x08` = `0x2A` never got a reply. Writing team `0x19` mid-game had no visible effect. In setup, `C0 19 t` was answered with `VARIABLE-CONTENTS [19 t]` for t = 0, 1, 2 and 3 (several rounds of each) and a read returned t; written during a countdown it was not taken (the read-back stayed 0). | Tested |
| `FIRE-TAG` `0x97` | `[01]` (exactly 1 byte) | The gun fires (sound, light and the `[20 81]` event) but **ammo doesn't go down**, so it's not the same as pulling the trigger. Fast bursts trigger a short "mega shot" sound. | Tested |
| `TAKE-HIT` `0x86` | `[00 01]` (exactly 2 bytes) | Hit sound and health drops by 2. `[00 00]`, `[00 02]` and `[01 01]` were ignored. Byte 0 might be a team or attacker ID; only `00` was tried in a team game. With the square wave `[00 01]` was answered `COMMAND-RESULT [86 01]` every time and took 2 health per hit (3 -> 1 -> 0); the last hit made the gun report tagged out (`MODE-CHANGED [60 12]`). | Tested / Unconfirmed (byte meanings) |
| `RAISE-SHIELD` `0x94` | `[01]` | Raises the shield for real; it drains as usual. | Tested |
| `LOWER-SHIELD` `0x95` | `[01]` | With the shield already down: `COMMAND-RESULT [95 03]` (03 = wrong state). Not tested with the shield up. | Tested (down) / Unconfirmed (up) |
| `LOAD-AMMO` `0x96` | `[count]` | **Sets** ammo to that number (it doesn't add to it). `01` and `05` worked every time. `0A` (10, the max) worked once, then failed three times (sine, no reload rounds in the game). With reload rounds in the game (`FF FF`, unlimited) and the square wave, `0A` after each start and `00` (empty the clip) were answered `COMMAND-RESULT [96 01]` every time, more than five times. NovaCoil: without reload rounds the answer is `50 96 03`. | Tested |
| `ENABLE-WRITE` `0xC8` | `[4B DF]` | Unlocks a single `WRITE-LOCATION` (`0xDF`) only. Not needed for `WRITE-VARIABLE`. The gun reports success whatever two bytes you send. | Reference (wiki) |
| `CHANGE-MODE` `0xE0` | `[01]` | Sometimes kept the gun from timing out for 20+ minutes, once failed after ~70 s. Sending it automatically on every connection coincided with trigger lockups and games ending early, so this app no longer sends it. | Tested (with a caveat - see below) |
| `CHANGE-MODE` `0xE0` | `[02]` | **Turns the gun off.** Avoid it. | Tested |
| `CHANGE-MODE` `0xE0` | `[40 44]` | Community tip: "start a countdown, LTAR individual game". Checksum checks out (`E0 40 44 9B`). One attempt was inconclusive because the gun had probably already timed out. | Unconfirmed |
| `CHANGE-MODE` `0xE0` | `[41 10]` | **Starts the game that was written with `WRITE-GAME`, at once.** Mode 4 (countdown) state 1, flags `0x10` (free-for-all). Answered `GAME-MODE [41 10]`, `COUNT-DOWN [00 00 00 00]`, then `MODE-CHANGED [42 10]` and `[50 10]` within 2 s. From NovaCoil; confirmed here seven times out of seven (each answered by `GAME-MODE [41 10]` and ended in `[50 10]`). Never send it without a written game: NovaCoil says an empty game starts with 0 health. | Tested + Reference |
| `CHANGE-MODE` `0xE0` | `[20 00]` | **Back to setup** (mode 2): answered `GAME-MODE [20 00]`, the game ends and the next `WRITE-GAME` is taken. Also lifts a tagged-out gun. With the sine it got no answer at all. The app does not use it for "Leave Game" any more: after it, the next game started with full health again. | Tested |
| `READ-MODE` `0xF0` | none | Answered `GAME-MODE` with the current mode in about 0.3 s, also in setup (where no status is sent). The app asks right after the link is up, and again every 4 s while the gun reports tagged out. | Tested |
| `WRITE-GAME` `0xC2` | 17 bytes, section 7 | Answered `GAME-CONTENTS` (`0x22`) with the same 17 bytes in about 0.5 s. | Tested |

The wiki's mode table suggests `CHANGE-MODE [01]` really means "Sleep mode,
wake up", and `[02]` an undocumented Sleep state, which would explain both
results. *Unconfirmed.*

The link between automatic `CHANGE-MODE` and the lockups is weaker than it
first looked. That comparison didn't control which way the gun was pointing,
which turned out to matter (see Open questions).

### Unreliable replies

Commands that worked often went unanswered on a later try, with the link
clearly still up: `READ-VARIABLE [19]` repeats, `LOAD-AMMO [0A]`, and
`WRITE-VARIABLE` Host ID `0x2A`. The cause isn't known. Candidates include
signal level (see the volume notes), several sends queued close together, or
some state inside the gun.

## 7. Hosting a game from the phone

This works since the phone transmits a square wave (section 1). The earlier
"not working" result came from the sine: the gun did not answer `WRITE-GAME` at
all. The one `COMMAND-RESULT [C2 06]` of that time was most likely caused by the
player ID `0x01` that was sent (NovaCoil: a player number in that byte is
refused); that was not tried again.

**The sequence** (seven starts out of seven, from setup):

1. Optional: `WRITE-VARIABLE [19 t]` with the team (0 = free for all, 1-3); the
   gun confirms with `VARIABLE-CONTENTS [19 t]`.
2. `WRITE-GAME` with the 17 bytes below -> `GAME-CONTENTS` with the same bytes
   after about 0.5 s. If nothing comes back, send it again (the app waits 4 s,
   three attempts) - but do **not** start without an answer: NovaCoil reports
   that an empty game starts with 0 health.
3. `CHANGE-MODE [41 10]` -> `GAME-MODE [41 10]`, `COUNT-DOWN [00 00 00 00]`,
   `MODE-CHANGED [42 10]`, `MODE-CHANGED [50 10]` within about 2 s. There is no
   countdown.
4. `LOAD-AMMO [0A]` once `[50 10]` is in -> `COMMAND-RESULT [96 01]`. The status
   already showed ammo 10 at that point, so it has not been shown to be needed;
   NovaCoil sends it too.

**The 17 `WRITE-GAME` bytes**, as the app sends them (they are what NovaCoil
reads back from a trigger-started LTAR, with the health changed from 25 to 10):

| Byte | Value | Meaning |
|------|-------|---------|
| 0 | `00` | game type (unclear) |
| 1 | `FF` | game time; `FF` = unlimited |
| 2 | `0A` | health. NovaCoil used `19` (25) so that the LTAR never takes its own player out; 10 is accepted here and matches the HUD's ten hearts. |
| 3-4 | `FF FF` | reload rounds, low byte first; `FF FF` = unlimited. `LOAD-AMMO` needs reload rounds. |
| 5 | `1E` | shield seconds (30) |
| 6-8 | `00 00 00` | not understood |
| 9 | `01` | not understood |
| 10-11 | `0A 0A` | clip size / starting ammo, roles not told apart |
| 12 | team << 3 | **player ID**: `08` team 1, `10` team 2, `18` team 3. A player *number* in it is refused (`COMMAND-RESULT [C2 06]`). |
| 13 | `00` | countdown seconds |
| 14-16 | `00 00 00` | team bitmasks, none |

Team 1 (status `b0` = `0x08`) and team 3 (`b0` = `0x18`) were started in a game.
Team 2 has not. Free for all is played in slot 1, as NovaCoil does; the
`WRITE-VARIABLE [19 00]` is the only thing that says "free for all" to the gun.
*Tested (1, 3) / Unconfirmed (2, free for all).*

**Leaving a game.** `CHANGE-MODE [20 00]` ends the game and puts the gun back in
setup - and the next `WRITE-GAME` then starts with full health again, so a player
could heal by leaving and re-entering. The app therefore takes the player *out*
instead: `LOAD-AMMO [00]`, `LOWER-SHIELD`, then `TAKE-HIT [00 01]` until the
status shows health 0 (three hits from 3 health). The gun reports `MODE-CHANGED
[60 12]` (tagged out) and says "You're out". It stays in mode 6 until it is
switched off and on, and the app offers "Start Game" only while `READ-MODE`
reports setup (mode 2) - so the lock survives unplugging and restarting the
app, and ends with the power cycle (checked: after switching the gun off and on,
`MODE-CHANGED [20 00]` came and the next game started). *Tested.*

`READ-GAME` (`0xA2`) is answered promptly with `GAME-CONTENTS` (`0x22`). On a
freshly connected gun it came back all zeros. *Tested (earlier session).*

## 8. Open questions

**Trigger lockup (the big one).** With the phone connected, firing into open
space can lock the trigger after one shot.
- Firing at a wall about 300 mm away doesn't lock up.
- Any infrared the gun receives - a shot or proximity signal from another
  gun, or presumably its own shot bouncing back - unlocks it.
- It happens even with the app **not running**, and unplugging the phone
  releases it straight away.
- A standalone gun never does this. A receive-only ammo-counter add-on (from
  the Lazerswarm community) that never transmits doesn't cause it either.

So the phone's electrical presence on the jack seems to be enough. Grounding
and every app-side cause tested so far have been ruled out. The leading
suspects are the phone's microphone bias voltage on the gun's output line,
or the load the phone's headphone amplifier puts on the gun's input line.
Nobody has checked whether the original iPhone setup had the same problem.
The next tests are pure hardware: a TRRS extension with one wire cut at a
time, and voltage measurements on each contact. *Tested (symptoms) /
Unconfirmed (cause).*

Other open items:
- What `b1`'s shield-state value `0x8D` means exactly, and why bit 7 (`0x80`)
  is set in some statuses of games started from the phone and clear in others.
- What byte 0 of `TAKE-HIT` is, and whether other values or a bigger damage
  work (the app sends `[00 01]` repeatedly).
- Whether team 2 and "free for all" start as expected, and what the unexplained
  `WRITE-GAME` bytes (6-11, 13) do.
- Whether `WRITE-GAME` is answered while a game is running.
- Why replies were intermittent: with the sine, almost none came back; with the
  square wave nearly all did. Corrupted blocks (`BAD` checksum) still show up
  now and then, so a reply can still be lost.
- Whether the trigger lockup above also happens with the square wave. Every
  October test used it, but nobody fired into open space on purpose.
- What `PROXIMITY-DETECT` / `LOCKED-ON` `[22 62]` encode (probably the other
  gun's team and ID).

## 9. Sources

- [astrospark/SmartDeviceDebugger](https://github.com/astrospark/SmartDeviceDebugger)
  (GPL-3.0) - Windows reference implementation. The source code was more
  reliable than any written description found.
- [Lazerswarm wiki](https://wiki.lazerswarm.com/wiki/Smart_Device_Protocol) -
  per-block pages, especially Tagger Status, Mode Changed, Priority Update,
  Enable Write, Write/Read Variable and Countdown.
- [izzy84075/sigrok-decoders](https://github.com/izzy84075/sigrok-decoders) -
  `ltar_smartdevice` decoder, which confirms the byte framing.
- Lazerswarm forum, "LTAR TRRS Protocol" thread, and community members who
  shared the `GAME-CONTENTS` byte names, the `CHANGE-MODE [40 44]` packet and
  their receive-only ammo-counter design.
- NovaCoil, branch `feature/ltar`, `docs/ltar.md` - an independent Android
  implementation, tested on two LTARs and two Galaxy A8. Source of the
  square-wave requirement, the idle-tone recognition, the 17 `WRITE-GAME`
  bytes, `CHANGE-MODE [41 10]` and the "empty game starts with 0 health"
  warning. Where this file says "NovaCoil" the point was read there; whatever
  is labelled *Tested* was repeated on this project's hardware.
- Lazerswarm wiki, "Mode Changed Block" - the mode table (sleep, setup,
  countdown, play, tagged out, game over, debrief).
