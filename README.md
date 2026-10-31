# LTAR Probe

A native Android app (Kotlin) that speaks Hasbro's LTAR "Smart Device" protocol
directly over the headphone jack (AFSK-modulated audio, no extra hardware) and
uses it to drive a live camera-overlay HUD: health, ammo, shield, team, and
fire/hit animations sourced entirely from the real gun's link traffic. The
game itself is run from the phone: pick a team, start a game, leave it.

The LTAR (Lazer Tag Augmented Reality, 2012) is a laser-tag blaster with a
cradle that docks a phone via its 3.5mm TRRS jack. The stock app used the
phone's camera as a sight overlay with live health/ammo/target UI, driven by
data the gun reports over that audio link - this project reimplements that
link and HUD from scratch, reverse-engineered against real hardware.

Note: guns also talk to *each other* over 38kHz infrared for the actual
hit-detection between players - a separate subsystem from the audio-jack link
this app speaks. Don't confuse the two.

## HUD features

- Live camera viewfinder (rear camera only - it's a gun sight) with a
  reticle overlay
- Health (row of hearts) and ammo (row of bullets) read from the gun's own
  status stream, no manual entry
- Shield-active overlay with its remaining-charge countdown
- Fire-bolt and hit-flash animations synced to real trigger pulls and real
  incoming hits
- Opens by itself as soon as an LTAR is plugged in and switched on (see
  [Running it](#running-it)), no manual setup
- **Team button** (top right): "Choose Team", then each tap picks the next of
  Team 1 (red), Team 2 (blue), Team 3 (green), Free for all (purple). The pick
  is written to the gun at once.
- **Start Game / Leave Game** button (bottom right). Start writes a game for
  the picked team into the gun and starts it, with no countdown. Leave takes
  the player *out* of the running game (ammo 0, health 0) instead of resetting
  it: the gun says "You're out" and the HUD shows a **Game over** popup. A
  player who is out cannot start again until the gun is switched off and on -
  otherwise Leave followed by Start would refill the health.
- **Movable crosshair**: press and hold it to loosen it (it turns amber) and
  drag it anywhere; tap it to fix it again. The spot is remembered.

## The Smart Device protocol (confirmed, from source)

Verified by reading the reference implementation's actual source, not just
docs - see References below.

- **Modulation**: AFSK. Mark (bit=1) = 2000Hz, Space (bit=0) = 4000Hz. Each
  bit is exactly one full tone cycle - self-clocking, no separate baud clock.
  The phone must transmit a **square wave at full level** on the left channel
  (at full media volume): with a sine the gun answered about 1 command in 36,
  with the square wave it answers them all.
- **Framing**: 10-bit async UART-style frames (1 start + 8 data bits LSB-first
  + 1 stop bit) riding on the AFSK tones, plus a trailing spacer bit per byte.
- **Blocks**: `[BlockType byte] [0+ data bytes] [checksum byte]`, checksum =
  `(sum(all bytes) XOR 0xFF) & 0xFF`. A 20-cycle idle-mark gap follows each
  block.
- **Handshake**: the gun (Tagger) always initiates - the phone never speaks
  first. The gun sends `CHALLENGE-CODE` (0x4F) with a 2-byte challenge; the
  phone runs a simple deterministic bit-shuffle (not real cryptography) and
  replies with `CHALLENGE-RESPONSE` (0xEF). While connected, the phone also
  sends a `WRITE-VARIABLE` (0xC0) keepalive every 30s (DeadMan Timer = 0) -
  without it the gun times out the whole connection. The first challenge can
  take 25 s, but the gun answers commands long before it: the app counts the
  link as up when the gun answers a keepalive (about 1.4 s), and sends the
  keepalive every 3 s until then.
- **Recognition**: a switched-on gun puts a strong 2 kHz idle tone on the
  microphone line by itself; headphones and a switched-off gun are silent. The
  app only *listens* for it after a plug-in and never plays anything before
  it has heard it (headphones would get the data tones at full volume).
- **Game control**: `WRITE-GAME` (0xC2, 17 bytes, player ID = team << 3) is
  answered with `GAME-CONTENTS`; `CHANGE-MODE [41 10]` then starts the game at
  once. `CHANGE-MODE [20 00]` takes the gun back to setup, `READ-MODE` (0xF0)
  reports the mode. Details and the exact bytes are in
  [PROTOCOL.md](PROTOCOL.md#7-hosting-a-game-from-the-phone).
- **`TAGGER-STATUS` (0x02)**, the gun's ~1/sec status broadcast while a game
  is running (none in setup), 9 data bytes `[b0..b8]` - the field map this HUD
  is actually built on:

  | Byte | Meaning |
  |------|---------|
  | `b2` | Health - decrements only on hits *received*, never on your own trigger |
  | `b3` | Ammo remaining - decrements on real trigger pulls (not on dry-fire) |
  | `b6` | Shield time remaining, in seconds - drops while shield is raised |
  | `b7` | Game clock, minutes |
  | `b8` | Game clock, seconds (counts up in Grab & Go games) |

  `b0` (team/player) and `b1` (shield state, weapon mode) are bit-packed;
  see the wiki's
  [Tagger Status Block](https://wiki.lazerswarm.com/wiki/Tagger_Status_Block)
  page for the full layout.

For everything else learned so far - commands the phone can send, event
blocks, volume requirements, game hosting, open questions - see
[PROTOCOL.md](PROTOCOL.md). It's a work in progress, with every finding
labelled by how well it's been confirmed, and some of it is likely wrong.

## Known open issue

**Trigger lockup when firing into open space.** With the phone connected,
the gun can stop accepting trigger pulls after a single shot if there's
nothing nearby for the shot to reflect off. Firing at a wall a short
distance away doesn't lock up, and any infrared the gun receives (e.g. from
another gun) releases it. It happens even when the app isn't running, and
unplugging the phone releases it immediately. So it appears to be caused by
the phone's electrical presence on the jack, not by anything the app sends.
Root cause not yet confirmed; see the open questions in
[PROTOCOL.md](PROTOCOL.md#8-open-questions). Last investigated September 2026.

## Project notes

The raw, dated lab notes behind this project (every test run, including
theories later overturned) are kept locally and not published.
[PROTOCOL.md](PROTOCOL.md) is the cleaned-up summary of what still stands;
see [References](#references) for the primary sources it was built from.

## References

Prior art and reference sources this project was developed against (kept
locally in `research/`, not redistributed here - check each project's own
license before reusing their code):

- [wiki.lazerswarm.com/wiki/Smart_Device_Protocol](https://wiki.lazerswarm.com/wiki/Smart_Device_Protocol) -
  command/block-type overview
- [astrospark/SmartDeviceDebugger](https://github.com/astrospark/SmartDeviceDebugger) (GPL-3.0) -
  Windows PC reference implementation of the Smart Device audio protocol; the
  most complete source found, used as the primary porting reference
- [izzy84075/sigrok-decoders](https://github.com/izzy84075/sigrok-decoders) -
  `ltar_smartdevice` frame-level sigrok decoder (confirms the 10-bit UART
  framing) and `ir_ltto` (the separate gun-to-gun IR protocol)
- [rmick/LTTO_Library](https://github.com/rmick/LTTO_Library) (no published license) -
  Arduino library for the gun-to-gun IR protocol (a different subsystem from
  the audio-jack link this app decodes)
- Lazerswarm forum, "LTAR TRRS Protocol" thread
- NovaCoil (branch `feature/ltar`, `docs/ltar.md`) - another Android app that
  drives an LTAR over the jack, developed in parallel. Its notes supplied the
  square-wave requirement, the idle-tone recognition, the working `WRITE-GAME`
  bytes and `CHANGE-MODE [41 10]`; each was re-checked on real hardware here
  (see [PROTOCOL.md](PROTOCOL.md)). No code was copied from it.

## Requirements

- A Hasbro LTAR blaster with its phone cradle
- An Android phone running Android 6.0 (API 23) or later with a real 3.5mm
  TRRS headphone jack. USB-C/Lightning audio dongles are untested.
- Developed on a Vodafone Smart Mini 7 (VFD 300, MediaTek, Android 6.0). The
  recognition, link and game control were tested on a Samsung Galaxy A3 (2015,
  SM-A300FU, Android 6.0.1). Other phones may need the decoder's timing
  tolerances adjusted.
- The phone has to recognise the cradle as a headset *with a microphone*.
  The pin order is standard (CTIA, as on the iPhone 4 the gun was designed
  for), but newer Android phones check the impedance of the plugged-in
  device, and the gun doesn't look like a normal headset. One newer phone (a
  Moto G34 5G) classed it as a line-out device with no mic, so the app could
  hear nothing. See
  [PROTOCOL.md](PROTOCOL.md#phone-compatibility-how-phones-decide-what-was-plugged-in).
- To build: Android Studio, or the Android SDK (platform 35) plus JDK 17

## Build

Standard Gradle/Android Studio project. Open the folder in Android Studio, or
from the command line:

```sh
./gradlew assembleDebug
adb install app/build/outputs/apk/debug/app-debug.apk
```

The Gradle wrapper downloads the right Gradle version on first run, and
Android Studio creates `local.properties` (your SDK path) automatically. No
external services or credentials required - the app talks to the gun directly
over the audio jack.

## Running it

1. Launch **LTAR Probe** and grant microphone access (the gun's data comes in
   on the mic line).
2. Dock the phone in the LTAR cradle so the gun is plugged into the headphone
   jack, and switch the gun on - in either order. The app listens for the gun's
   idle tone (it re-listens for 10 minutes if the gun is still off), and
   plays nothing until it has heard it. Headphones are ignored.
3. Once the gun is recognised the app starts transmitting, sets media volume to
   maximum (it is put back when the gun is unplugged) and opens the camera HUD
   by itself; grant camera access the first time. "Start Game" turns active
   after a moment.
4. Tap **Choose Team** to pick a team, then **Start Game**. Or start a game
   with the gun's own trigger - the HUD follows it either way.
5. **Leave Game** takes you out of the game. To play again, switch the gun off
   and on.

The main screen's buttons, log and hex "Send Block" field are leftovers from
protocol debugging. The live-testing workflow drives them through `adb shell
am broadcast` intents (`com.lazertag.ltarprobe.*` actions, listed in
`MainActivity.kt`) rather than by tapping.

## License

GPL-3.0-or-later - see [LICENSE](LICENSE).

Parts of the protocol layer (`AuthenticationCode.kt`, `Block.kt`,
`BlockEncoder.kt`, `BlockTypeName.kt`, `SmartDeviceProtocolDecoder.kt`, and
the AFSK decoding in `AfskDecoder.kt`) are Kotlin ports of
[astrospark/SmartDeviceDebugger](https://github.com/astrospark/SmartDeviceDebugger),
which is licensed under the GPL-3.0, so this project is distributed under the
same license. No code from the other references above is included.
