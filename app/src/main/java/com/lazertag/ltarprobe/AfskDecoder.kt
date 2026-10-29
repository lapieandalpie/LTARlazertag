package com.lazertag.ltarprobe

/**
 * Real-time AFSK bit/byte decoder for the LTAR Smart Device protocol, per the spec
 * captured in CLAUDE_DISCOVERED.md (originally reverse-engineered from
 * SmartDeviceDebugger/AudioFrequencyShiftKeying/Decoder.cs and
 * sigrok-decoders/ltar_smartdevice/pd.py):
 *
 * - Mark (bit=1) = 2000Hz: half-cycle length 9-48 samples @48kHz.
 * - Space (bit=0) = 4000Hz: half-cycle length 2-8 samples @48kHz.
 * - Two consecutive matching half-cycles = one full tone cycle = one bit.
 * - Framing: 1 start bit (0) + 8 data bits, LSB-first + 1 stop bit (1).
 *
 * Framework-agnostic and stateful across calls to [processSamples] so it can be fed
 * successive AudioRecord buffers directly.
 */
class AfskDecoder(private val listener: Listener) {

    interface Listener {
        /** Every decoded bit, in order, before this class's own byte framing sees it -
         *  lets a caller (e.g. a block-grouping layer) run its own independent framing
         *  in parallel, mirroring how the reference SmartDeviceProtocol/Decoder.cs does
         *  block-boundary detection at the bit level rather than the byte level. */
        fun onBit(bit: Int) {}
        fun onByte(value: Int) {}
        fun onFramingError(partialValue: Int) {}
    }

    private enum class Band { MARK, SPACE }
    private enum class FrameState { WAIT_START, DATA, STOP }

    private var prevSign = 0
    private var samplesSinceCrossing = 0
    private var pendingBand: Band? = null

    private var frameState = FrameState.WAIT_START
    private var dataBits = 0
    private var bitCount = 0

    @Volatile var markHalfCycles = 0L; private set
    @Volatile var spaceHalfCycles = 0L; private set
    @Volatile var noiseHalfCycles = 0L; private set
    @Volatile var totalBits = 0L; private set
    @Volatile var validBytes = 0L; private set
    @Volatile var framingErrors = 0L; private set

    fun processSamples(buffer: ShortArray, count: Int) {
        for (i in 0 until count) {
            val s = buffer[i].toInt()
            val sign = if (s > 0) 1 else if (s < 0) -1 else 0
            samplesSinceCrossing++
            if (sign != 0) {
                if (prevSign != 0 && sign != prevSign) {
                    onHalfCycle(samplesSinceCrossing)
                    samplesSinceCrossing = 0
                }
                prevSign = sign
            }
        }
    }

    private fun onHalfCycle(length: Int) {
        val band = classify(length)
        if (band == null) {
            noiseHalfCycles++
            pendingBand = null
            return
        }
        when (band) {
            Band.MARK -> markHalfCycles++
            Band.SPACE -> spaceHalfCycles++
        }
        if (pendingBand == band) {
            emitBit(if (band == Band.MARK) 1 else 0)
            pendingBand = null
        } else {
            pendingBand = band
        }
    }

    private fun classify(length: Int): Band? = when {
        length in 9..48 -> Band.MARK
        length in 2..8 -> Band.SPACE
        else -> null
    }

    private fun emitBit(bit: Int) {
        totalBits++
        listener.onBit(bit)
        when (frameState) {
            FrameState.WAIT_START -> {
                if (bit == 0) {
                    frameState = FrameState.DATA
                    dataBits = 0
                    bitCount = 0
                }
                // bit == 1 while idle: still mark/idle carrier, stay in WAIT_START.
            }
            FrameState.DATA -> {
                dataBits = dataBits or (bit shl bitCount)
                bitCount++
                if (bitCount == 8) frameState = FrameState.STOP
            }
            FrameState.STOP -> {
                if (bit == 1) {
                    validBytes++
                    listener.onByte(dataBits)
                } else {
                    framingErrors++
                    listener.onFramingError(dataBits)
                }
                frameState = FrameState.WAIT_START
            }
        }
    }
}
