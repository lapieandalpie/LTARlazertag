package com.lazertag.ltarprobe

/**
 * Groups a raw AFSK bit stream into protocol [Block]s. Direct port of the state
 * machine in the reference `SmartDeviceProtocol/Decoder.cs` (see
 * CLAUDE_DISCOVERED.md's "Block framing" section) - operates on individual bits
 * (via [decodeBit], fed from [AfskDecoder.Listener.onBit]) rather than pre-framed
 * bytes, because block-boundary detection depends on counting mark bits immediately
 * following each byte's stop bit: fewer than 10 mark bits before the next start bit
 * means "next byte of this same block"; 14 or more means "block complete, this run
 * of bytes is now on the block-received callback."
 */
class SmartDeviceProtocolDecoder(private val listener: Listener) {

    interface Listener {
        fun onBlockReceived(block: Block)
    }

    private enum class State { IDLE, DATA, FRAME_STOP, WAITING_FOR_BLOCK_END }

    private var state = State.IDLE
    private val currentFrameBits = mutableListOf<Int>()
    private val currentBlockData = mutableListOf<Int>()
    private var spacerCount = 0

    @Volatile var blocksReceived = 0L; private set
    @Volatile var checksumOk = 0L; private set
    @Volatile var checksumBad = 0L; private set

    fun decodeBit(bit: Int) {
        when (state) {
            State.IDLE -> {
                if (bit == 0) {
                    currentFrameBits.add(bit)
                    state = State.DATA
                }
            }
            State.DATA -> {
                currentFrameBits.add(bit)
                if (currentFrameBits.size >= 9) state = State.FRAME_STOP
            }
            State.FRAME_STOP -> {
                if (bit == 1) {
                    currentFrameBits.add(bit)
                    var value = 0
                    for (i in 1..8) value = value or (currentFrameBits[i] shl (i - 1))
                    currentBlockData.add(value)
                    currentFrameBits.clear()
                    state = State.WAITING_FOR_BLOCK_END
                } else {
                    reset()
                }
            }
            State.WAITING_FOR_BLOCK_END -> {
                if (bit == 1) {
                    if (spacerCount < 14) {
                        spacerCount++
                    } else {
                        emitBlock()
                    }
                } else {
                    if (spacerCount < 10) {
                        currentFrameBits.add(bit)
                        spacerCount = 0
                        state = State.DATA
                    } else {
                        reset()
                    }
                }
            }
        }
    }

    private fun emitBlock() {
        val block = Block.fromBytes(currentBlockData)
        currentBlockData.clear()
        spacerCount = 0
        state = State.IDLE
        if (block != null) {
            blocksReceived++
            if (block.checksumValid) checksumOk++ else checksumBad++
            listener.onBlockReceived(block)
        }
    }

    private fun reset() {
        currentFrameBits.clear()
        currentBlockData.clear()
        spacerCount = 0
        state = State.IDLE
    }
}
