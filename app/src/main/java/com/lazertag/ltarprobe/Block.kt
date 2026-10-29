package com.lazertag.ltarprobe

// Port of SmartDeviceProtocol/Block.cs - see CLAUDE_DISCOVERED.md.
data class Block(val blockType: Int, val data: List<Int>, val checksum: Int) {

    val checksumValid: Boolean
        get() = checksum == calculateChecksum(blockType, data)

    val typeName: String?
        get() = BlockTypeName.get(blockType)

    override fun toString(): String {
        val name = typeName ?: "UNKNOWN"
        val dataHex = data.joinToString(" ") { "%02X".format(it) }
        val flag = if (checksumValid) "OK" else "BAD"
        return "%02X %s [%s] (%02X %s)".format(blockType, name, dataHex, checksum, flag)
    }

    companion object {
        /** [bytes] is the raw byte sequence between block-boundary spacer runs:
         *  type byte, 0+ data bytes, checksum byte. */
        fun fromBytes(bytes: List<Int>): Block? {
            if (bytes.size < 2) return null
            val type = bytes[0]
            // Copy out of subList() - it's a live view over the source list, and the
            // caller clears/reuses that list right after this returns.
            val data = bytes.subList(1, bytes.size - 1).toList()
            val checksum = bytes.last()
            return Block(type, data, checksum)
        }

        fun calculateChecksum(blockType: Int, data: List<Int>): Int {
            var sum = blockType
            for (v in data) sum += v
            return (sum xor 0xFF) and 0xFF
        }
    }
}
