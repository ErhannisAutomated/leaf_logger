package dev.leaflogger

/**
 * Decoders for the Leaf battery controller (LBC, 79B -> 7BB) replies.
 *
 * Offsets index the reassembled payload, which begins with the response bytes
 * (e.g. payload[0..1] = 61 01 for request 21 01).
 *
 * CONFIDENCE: cell voltages (21 02) and pack voltage are well established.
 * Current scale/sign, SOC, Hx and Ah offsets are from memory of community decoders
 * (OVMS, LeafSpy notes, Dala's Leaf CAN docs), have not been checked on this car yet, and
 * may differ on the 2018+ ZE1 generation. Every raw reply is logged, so the offsets can be
 * corrected from real data: check pack V against the sum of the cells, and SOC against the dash.
 */
object LeafDecoders {

    // ---- 21 01: pack summary (UNVERIFIED offsets, see above) ----
    private const val PACK_CURRENT_OFFSET = 2      // signed 32-bit
    private const val PACK_CURRENT_SCALE = 1.0 / 1024.0 // amps per count (unverified)
    private const val PACK_VOLTAGE_OFFSET = 20     // u16, 1/100 V
    private const val HX_OFFSET = 28               // u16, /102.4 %
    private const val SOC_OFFSET = 31              // u24, /10000 %
    private const val AH_OFFSET = 34               // u24, /10000 Ah

    data class Pack(
        val voltage: Double?,
        val current: Double?, // sign not yet verified (which way is discharge?)
        val socPct: Double?,
        val hxPct: Double?,
        val ah: Double?,
    ) {
        val powerKw: Double? get() = if (voltage != null && current != null) voltage * current / 1000.0 else null
    }

    fun pack(r: Reply): Pack? {
        if (!r.ok || r.size < 4 || r.u8(0) != 0x61 || r.u8(1) != 0x01) return null
        fun <T> at(end: Int, f: () -> T): T? = if (r.size >= end) f() else null
        return Pack(
            voltage = at(PACK_VOLTAGE_OFFSET + 2) { r.u16(PACK_VOLTAGE_OFFSET) / 100.0 },
            current = at(PACK_CURRENT_OFFSET + 4) { r.s32(PACK_CURRENT_OFFSET) * PACK_CURRENT_SCALE },
            socPct = at(SOC_OFFSET + 3) { r.u24(SOC_OFFSET) / 10000.0 },
            hxPct = at(HX_OFFSET + 2) { r.u16(HX_OFFSET) / 102.4 },
            ah = at(AH_OFFSET + 3) { r.u24(AH_OFFSET) / 10000.0 },
        )
    }

    // ---- 21 02: 96 cell voltages, u16 big-endian mV each, starting at payload[2] ----
    const val CELL_COUNT = 96

    data class Cells(val mv: List<Int>) {
        val min get() = mv.min()
        val max get() = mv.max()
        val avg get() = mv.average()
        val sumVolts get() = mv.sum() / 1000.0
    }

    fun cells(r: Reply): Cells? {
        if (!r.ok || r.size < 2 + CELL_COUNT * 2 || r.u8(0) != 0x61 || r.u8(1) != 0x02) return null
        val mv = (0 until CELL_COUNT).map { r.u16(2 + it * 2) }.filter { it in 1000..5000 }
        return if (mv.size == CELL_COUNT) Cells(mv) else null
    }

    // ---- 21 04: pack temperature sensors, 3 bytes each: u16 raw ADC, then signed °C ----
    fun temps(r: Reply): List<Int?>? {
        if (!r.ok || r.size < 5 || r.u8(0) != 0x61 || r.u8(1) != 0x04) return null
        return (0 until 4).map { i ->
            val base = 2 + i * 3
            if (r.size < base + 3) return@map null
            val raw = r.u16(base)
            val c = r.payload!![base + 2].toInt() // signed byte
            if (raw == 0xFFFF || raw == 0 || c !in -40..80) null else c
        }
    }
}
