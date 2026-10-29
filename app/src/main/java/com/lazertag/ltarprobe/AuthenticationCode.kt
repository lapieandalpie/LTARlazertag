package com.lazertag.ltarprobe

// Direct port of SmartDeviceProtocol/AuthenticationCode.cs - see CLAUDE_DISCOVERED.md.
// Not cryptographic - a deterministic bit-shuffle "prove you're a compatible device"
// check.
object AuthenticationCode {
    fun generateResponse(challenge: Int): Int {
        var shifted = challenge shl 1
        shifted = shifted or (
            ((challenge and 0x8) shr 3) xor
                ((challenge and 0x1000) shr 12) xor
                ((challenge and 0x4000) shr 14) xor
                ((challenge and 0x8000) shr 15)
            )
        return ((shifted and 0xf) shl 12) or
            ((shifted and 0xf0) shl 4) or
            ((shifted and 0xf00) shr 4) or
            ((shifted and 0xf000) shr 12)
    }
}
