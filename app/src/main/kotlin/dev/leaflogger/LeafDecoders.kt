package dev.leaflogger

/**
 * Decoders for the Leaf battery controller (LBC, 79B -> 7BB) replies.
 *
 * Offsets index the reassembled payload, which begins with the response bytes
 * (e.g. payload[0..1] = 61 01 for request 21 01).
 *
 * Sources (checked Dec 2026):
 *  - OVMS v3 vehicle_nissanleaf.cpp (its offsets exclude the 61 xx header; +2 here)
 *  - Dala's Battery-Emulator NISSAN-LEAF-BATTERY.cpp (offsets include the header, like here)
 * Using OVMS's sample ZE1 capture, these offsets give 381.7 V pack, 13.06 V 12 V battery, SOC 80.40 %.
 */
object LeafDecoders {

    /** 21 01 reply lengths (incl. 61 01): ZE0 = 0x29, AZE0 = 0x2B, ZE1 (2018+) = 0x35. */
    private val KNOWN_2101_LENGTHS = setOf(0x29, 0x2B, 0x35)
    private const val ZE1_2101_LENGTH = 0x35

    data class Pack(
        val voltage: Double?,  // [20..21] /100 V. Not decoded by either source; plausible on their sample
        val current: Double?,  // [2..5] s32 /1024 A. UNVERIFIED: scale and sign unknown, reported unreliable on 62 kWh
        val socPct: Double?,   // [33..35] /10000 %, ZE1 layout only (OVMS)
        val v12: Double?,      // [22..23] mV (Battery-Emulator, bench-confirmed on ZE1)
    ) {
        val powerKw: Double? get() = if (voltage != null && current != null) voltage * current / 1000.0 else null
    }

    fun pack(r: Reply): Pack? {
        if (!r.ok || r.size < 6 || r.u8(0) != 0x61 || r.u8(1) != 0x01) return null
        // A ZE1 sends a different, unmapped layout (0x2C) just after waking up; skip those.
        if (r.size !in KNOWN_2101_LENGTHS) return null
        return Pack(
            voltage = r.u16(20) / 100.0,
            current = r.s32(2) / 1024.0,
            socPct = if (r.size == ZE1_2101_LENGTH) r.u24(33) / 10000.0 else null,
            v12 = r.u16(22) / 1000.0,
        )
    }

    // ---- 21 02: 96 cell voltages (u16 mV) at [2..193], then pack voltage [194..195] /100 V ----
    const val CELL_COUNT = 96

    data class Cells(val mv: List<Int>, val packVolts: Double?) {
        val min get() = mv.min()
        val max get() = mv.max()
        val avg get() = mv.average()
        val sumVolts get() = mv.sum() / 1000.0
    }

    fun cells(r: Reply): Cells? {
        if (!r.ok || r.size < 2 + CELL_COUNT * 2 || r.u8(0) != 0x61 || r.u8(1) != 0x02) return null
        val mv = (0 until CELL_COUNT).map { r.u16(2 + it * 2) }.filter { it in 1000..5000 }
        if (mv.size != CELL_COUNT) return null
        val packV = if (r.size >= 196) r.u16(194) / 100.0 else null
        return Cells(mv, packV)
    }

    // ---- 21 04: pack temperature sensors, 3 bytes each: u16 thermistor raw, then signed °C ----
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

    // ---- 21 61: health block (ZE1). Hx [2..3] /100 %, SOH [4..5] /100 %, capacity [14..17] u32 /10000 Ah ----
    data class Health(val hxPct: Double?, val sohPct: Double?, val ah: Double?)

    fun health(r: Reply): Health? {
        if (!r.ok || r.size < 6 || r.u8(0) != 0x61 || r.u8(1) != 0x61) return null
        val hx = r.u16(2).takeIf { it in 1..20000 }?.let { it / 100.0 }
        val soh = r.u16(4).takeIf { it in 1..10000 }?.let { it / 100.0 }
        val ah = if (r.size >= 18) {
            val raw = r.s32(14).toLong() and 0xFFFFFFFFL
            (raw / 10000.0).takeIf { it in 1.0..400.0 }
        } else null
        return Health(hx, soh, ah)
    }

    // ---- VCM (797 -> 79A), service 22 read-data-by-identifier ----
    // Source: pbutterworth/py-nissan-leaf-obd-ble 0.1.2, commands.py + decoders.py.
    // Payload = 62, PID hi, PID lo, value...
    // That library sends 10 C0 (diagnostic session) before these; we deliberately do not.

    private fun vcmOk(r: Reply, pid: Int, minSize: Int) =
        r.ok && r.size >= minSize && r.u8(0) == 0x62 && r.u16(1) == pid

    /** 22 12 1A: vehicle speed, s16 /10 km/h. */
    fun speedKmh(r: Reply): Double? = if (vcmOk(r, 0x121A, 5)) r.s16(3) / 10.0 else null

    /** 22 11 46: traction motor power, s16 x 40 W. */
    fun motorPowerKw(r: Reply): Double? = if (vcmOk(r, 0x1146, 5)) r.s16(3) * 40 / 1000.0 else null

    /** 22 11 5D: ambient temperature, u8 / 2 - 40 °C. */
    fun ambientC(r: Reply): Double? = if (vcmOk(r, 0x115D, 4)) r.u8(3) / 2.0 - 40 else null
}
