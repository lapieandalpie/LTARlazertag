# LTAR Probe

A native Android app (Kotlin) that speaks Hasbro's LTAR "Smart Device" protocol
directly over the headphone jack (AFSK-modulated audio, no extra hardware) and
uses it to drive a live camera-overlay HUD: health, ammo, shield, team, and
fire/hit animations sourced entirely from the real gun's link traffic.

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
- Team number, once resolved via the gun's own variable-read reply
- Shield-active overlay with its remaining-charge countdown
- Fire-bolt and hit-flash animations synced to real trigger pulls and real
  incoming hits
- Auto-launches into the HUD once a real game starts (trigger pulled), no
  manual setup

## The Smart Device protocol (confirmed, from source)

Verified by reading the reference implementation's actual source, not just
docs - see References below.

- **Modulation**: AFSK. Mark (bit=1) = 2000Hz, Space (bit=0) = 4000Hz. Each
  bit is exactly one full tone cycle - self-clocking, no separate baud clock.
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
  without it the gun times out the whole connection.
- **`TAGGER-STATUS` (0x02)**, the gun's ~1/sec status broadcast, 9 data bytes
  `[b0..b8]` - the field map this HUD is actually built on:

  | Byte | Meaning |
  |------|---------|
  | `b2` | Health - decrements only on hits *received*, never on your own trigger |
  | `b3` | Ammo remaining - decrements on real trigger pulls (not on dry-fire) |
  | `b6` | Shield charge/time pool - drops while shield is raised |
  | `b7` | General "a real event happened" tally (fire/shield/reload; not dry-fire) |
  | `b8` | Free-running ~1/sec tick, unrelated to game state |

  Full findings, including open discrepancies and everything still
  unconfirmed, are tracked as they're discovered - see Project notes below.

## Known open issue

**Trigger lockup when firing into open space.** The gun sometimes stops
accepting/reporting further trigger pulls mid-game - confirmed independent of
this app's own TX behavior (the link's auth/keepalive traffic keeps flowing
normally throughout a lockup). Firing toward a nearby reflective surface
appears to reduce it; root cause not yet confirmed. Under active
investigation.

## Project notes

Detailed, dated reverse-engineering findings (confirmed vs. speculated,
open questions, live-test methodology) are kept in local project notes,
not published here as they're closer to a running lab notebook than
documentation - see [References](#references) for the primary sources this
project was built from instead.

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

## Build

Standard Gradle/Android Studio project (`./gradlew assembleDebug`). No
external services or credentials required - the app talks to the gun directly
over the audio jack.
