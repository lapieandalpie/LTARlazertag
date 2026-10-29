package com.lazertag.ltarprobe

// Direct port of SmartDeviceProtocol/Encoder.cs's framing (not the AFSK tone
// generation itself, which lives in MainActivity's TX code) - see
// CLAUDE_DISCOVERED.md's "Block framing" section.
object BlockEncoder {
    /** Returns the full bit sequence (0/1) for transmitting [blockType]+[data] as a
     *  block: each byte framed as start(0) + 8 data bits LSB-first + stop(1) +
     *  spacer(1), followed by 20 extra mark bits as the inter-block gap. Computes and
     *  appends the checksum byte itself - callers pass only the type and data. */
    fun bitsForBlock(blockType: Int, data: List<Int>): List<Int> {
        val checksum = Block.calculateChecksum(blockType, data)
        val bytes = listOf(blockType) + data + listOf(checksum)
        val bits = mutableListOf<Int>()
        for (byte in bytes) {
            bits.add(0) // start bit
            for (i in 0 until 8) bits.add((byte shr i) and 1) // data bits, LSB first
            bits.add(1) // stop bit
            bits.add(1) // spacer
        }
        repeat(20) { bits.add(1) } // inter-block gap
        return bits
    }
}
