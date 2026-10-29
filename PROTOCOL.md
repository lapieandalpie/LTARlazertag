# LTAR Smart Device Protocol - Field Notes

> **Work in progress - parts of this are probably wrong.**
>
> These are findings from reverse-engineering one hobby project against two
> real LTAR guns and one Android phone, collected over a couple of weeks in
> August-September 2026. Several earlier conclusions in this project turned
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
| The gun sends nothing at all until the phone plays a carrier tone on the Left channel. Without it, the gun stays silent even during a game. | Tested |
| When the phone has nothing to send, it plays continuous "mark" (2000 Hz). The gun's own idle output is the same. | Reference + Tested |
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
| The gun repeats the challenge every 15-90 seconds or so; answer each one. | Tested |
| Keepalive: every 30 s, send `WRITE-VARIABLE` setting variable `0x22` (DeadMan Timer) to 0: `C0 22 00 1D`. The gun replies `VARIABLE-CONTENTS [22 00]`. | Reference + Tested |
| There's a limited window after the gun powers on in which a game can be started. After it, the gun stops accepting start/hosting commands; power-cycling the gun reopens it. This is normal behaviour, so don't read a timeout as a failed command. | Tested |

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
showed up as the `PRIORITY-UPDATE [40 ...]` above. Being near another gun
("danger" / proximity alert) didn't produce a reliable block of its own.
*Tested, absence only.*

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

The game countdown also arrives as `COUNT-DOWN` (`0x18`), which this app uses to
open the HUD. *Tested.*

### `COMMAND-RESULT` (`0x50`) - the gun's answer to a phone command

Data = `[command type, result]`. Result `01` = OK and `05` = wrong data length
were both seen. `02` Busy, `03` Error, `04` Invalid block type and `06` Invalid
parameter come from a community answer and haven't been checked against the
wiki. *Tested (01, 05) / Unconfirmed (rest).*

Some commands get no `COMMAND-RESULT` at all when their data is wrong; they
are just ignored.

## 6. Commands the phone can send

Each command was tested during free-for-all games started from the gun's own
trigger. The **same command sometimes got no reply** - see "Unreliable
replies" below - so don't treat one silent attempt as proof that something
doesn't work.

| Command | Data | Result | Label |
|---------|------|--------|-------|
| `READ-VARIABLE` `0xA0` | `[variable]` | Replies `VARIABLE-CONTENTS` `0x20 [variable, value]`. `A0 19 46` read the team number (2) correctly once; later repeats sometimes got no reply. | Tested |
| `WRITE-VARIABLE` `0xC0` | `[variable, value]` | Replies `VARIABLE-CONTENTS` with the new value. Worked for `0x22` (keepalive) and `0x08` = 1 (Host ID). `0x08` = `0x2A` never got a reply. Writing team `0x19` mid-game had no visible effect. | Tested |
| `FIRE-TAG` `0x97` | `[01]` (exactly 1 byte) | The gun fires (sound, light and the `[20 81]` event) but **ammo doesn't go down**, so it's not the same as pulling the trigger. Fast bursts trigger a short "mega shot" sound. | Tested |
| `TAKE-HIT` `0x86` | `[00 01]` (exactly 2 bytes) | Hit sound and health drops by 2. `[00 00]`, `[00 02]` and `[01 01]` were ignored. Byte 0 might be a team or attacker ID; only `00` was tried in a team game. | Tested / Unconfirmed (byte meanings) |
| `RAISE-SHIELD` `0x94` | `[01]` | Raises the shield for real; it drains as usual. | Tested |
| `LOWER-SHIELD` `0x95` | `[01]` | Ignored when the shield was already down; not tested with it up. | Unconfirmed |
| `LOAD-AMMO` `0x96` | `[count]` | **Sets** ammo to that number (it doesn't add to it). `01` and `05` worked every time. `0A` (10, the max) worked once, then failed three times. | Tested |
| `ENABLE-WRITE` `0xC8` | `[4B DF]` | Unlocks a single `WRITE-LOCATION` (`0xDF`) only. Not needed for `WRITE-VARIABLE`. The gun reports success whatever two bytes you send. | Reference (wiki) |
| `CHANGE-MODE` `0xE0` | `[01]` | Sometimes kept the gun from timing out for 20+ minutes, once failed after ~70 s. Sending it automatically on every connection coincided with trigger lockups and games ending early, so this app no longer sends it. | Tested (with a caveat - see below) |
| `CHANGE-MODE` `0xE0` | `[02]` | **Turns the gun off.** Avoid it. | Tested |
| `CHANGE-MODE` `0xE0` | `[40 44]` | Community tip: "start a countdown, LTAR individual game". Checksum checks out (`E0 40 44 9B`). One attempt was inconclusive because the gun had probably already timed out. | Unconfirmed |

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

## 7. Hosting a game from the phone (not working yet)

The original app could set up a game and send it to the gun. That hasn't
worked here yet.

- `WRITE-GAME` (`0xC2`) takes 17 data bytes. The gun does receive it: one
  payload got `COMMAND-RESULT [C2 06]`, probably "invalid parameter".
  *Tested.*
- Byte layout: bytes 0-11 match the IR "Announce Game" message, byte 12 =
  Player ID, byte 13 = countdown seconds, bytes 14-16 = player bitmasks for
  teams 1-3. *Reference (wiki) for 0-11 / Unconfirmed (community tip) for
  12-16.*
- Player ID probably uses the same team/player packing as `TAGGER-STATUS`
  `b0`, so a single-team game would use `0x08`, not the `0x01` this app
  currently sends. *Unconfirmed.*
- `READ-GAME` (`0xA2`) is answered promptly with `GAME-CONTENTS` (`0x22`). On a
  freshly connected gun it came back all zeros. *Tested.*
- Untested plan: `WRITE-GAME` with a full payload, read it back with
  `READ-GAME`, then `CHANGE-MODE [40 44]`, all inside the window right after
  the gun powers on.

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
- What `b1`'s shield-state value `0x8D` means exactly.
- What byte 0 of `TAKE-HIT` is, and whether other values work in a real team
  game.
- Why some commands are only intermittently answered.
- Whether the team number can be changed from the phone at all.
- Anything about hosting games (section 7).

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
