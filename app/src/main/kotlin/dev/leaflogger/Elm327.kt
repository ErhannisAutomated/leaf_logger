package dev.leaflogger

import java.io.IOException

/** A diagnostic module: requests go to [requestId], replies come from [responseId] (11-bit CAN ids, hex). */
data class Ecu(val name: String, val requestId: String, val responseId: String)

object Ecus {
    val LBC = Ecu("LBC", "79B", "7BB") // Li-ion battery controller
    val VCM = Ecu("VCM", "797", "79A") // vehicle control module
}

/**
 * Result of one diagnostic request.
 * [raw] is exactly what the adapter sent (for the raw log); [payload] is the
 * reassembled ISO-TP message, starting with the positive-response byte (e.g. 61 01 ...).
 */
data class Reply(val raw: String, val payload: ByteArray?, val error: String?) {
    val ok get() = payload != null && error == null
    fun u8(i: Int): Int = payload!![i].toInt() and 0xFF
    fun u16(i: Int): Int = (u8(i) shl 8) or u8(i + 1)
    fun u24(i: Int): Int = (u8(i) shl 16) or (u8(i + 1) shl 8) or u8(i + 2)
    fun s16(i: Int): Int = u16(i).toShort().toInt()
    fun s32(i: Int): Int = (u8(i) shl 24) or (u8(i + 1) shl 16) or (u8(i + 2) shl 8) or u8(i + 3)
    val size get() = payload?.size ?: 0
}

/** ELM327 command layer: setup, choosing an ECU, and sending UDS/KWP requests. */
class Elm327(private val io: BleSerial, private val traffic: (String) -> Unit) {

    private var currentEcu: Ecu? = null

    private suspend fun cmd(c: String, timeoutMs: Long = 2_000): String {
        val r = io.command(c, timeoutMs)
        traffic("> $c\n${r.trim()}")
        return r
    }

    private suspend fun expectOk(c: String) {
        val r = cmd(c)
        if (!r.contains("OK")) throw IOException("Adapter rejected $c: ${r.trim()}")
    }

    suspend fun init(): String {
        // ATZ resets the chip; some clones are slow to answer, so tolerate a timeout.
        val id = try { cmd("ATZ", 3_000) } catch (e: IOException) { "" }
        expectOk("ATE0")   // echo off
        expectOk("ATL0")   // no linefeeds
        expectOk("ATS0")   // no spaces: fewer bytes over BLE
        expectOk("ATH1")   // show CAN ids (we need them to pick out the ECU's frames)
        expectOk("ATSP6")  // ISO 15765-4, 11-bit, 500 kbps
        expectOk("ATCAF1") // CAN auto-formatting
        // The Leaf's modules need flow control frames sent to the request id, not the ELM default.
        // FCSH must be set before FCSM1; select() keeps it pointed at the current module.
        expectOk("ATFCSH${Ecus.LBC.requestId}")
        expectOk("ATFCSD300000")
        expectOk("ATFCSM1")
        // Receive filter: id & 7DE == 79A passes 79A (VCM), 7BB (LBC) and also 79B/7BA, which
        // never reply to us. Reply parsing also checks the exact responder id.
        expectOk("ATCF79A")
        expectOk("ATCM7DE")
        currentEcu = null
        return id.replace("ATZ", "").trim()
    }

    private suspend fun select(ecu: Ecu) {
        if (currentEcu == ecu) return
        expectOk("ATSH${ecu.requestId}")
        expectOk("ATFCSH${ecu.requestId}")
        currentEcu = ecu
    }

    /** Sends [request] (hex, e.g. "2101") to [ecu] and reassembles the reply. */
    suspend fun query(ecu: Ecu, request: String, timeoutMs: Long = 3_000): Reply {
        select(ecu)
        val raw = cmd(request, timeoutMs)
        val text = raw.trim()
        for (err in listOf("NO DATA", "CAN ERROR", "BUS ERROR", "STOPPED", "BUFFER FULL", "UNABLE TO CONNECT", "?")) {
            if (text.contains(err)) return Reply(raw, null, err)
        }
        val payload = IsoTp.reassemble(raw, ecu.responseId)
            ?: return Reply(raw, null, "could not parse reply")
        if (payload.isNotEmpty() && (payload[0].toInt() and 0xFF) == 0x7F) {
            val code = if (payload.size >= 3) "%02X".format(payload[2].toInt() and 0xFF) else "?"
            return Reply(raw, payload, "negative response, code $code")
        }
        return Reply(raw, payload, null)
    }
}

object IsoTp {
    /**
     * Rebuilds an ISO-TP message from ELM327 output with headers on and spaces off, e.g.
     *   7BB1029610101FFFF...   (first frame: PCI 10 29 -> 0x029 = 41 bytes)
     *   7BB21FFFF...           (consecutive frames 21, 22, ...)
     * or a single frame like 7BB0662...
     */
    fun reassemble(raw: String, responseId: String): ByteArray? {
        val out = ArrayList<Byte>()
        var expected = -1
        for (line0 in raw.split('\r', '\n')) {
            val line = line0.replace(" ", "").trim().uppercase()
            if (!line.startsWith(responseId.uppercase())) continue
            val hex = line.substring(responseId.length)
            if (hex.isEmpty() || hex.length % 2 != 0 || !hex.all { it in "0123456789ABCDEF" }) continue
            val b = hex.chunked(2).map { it.toInt(16) }
            when (b[0] shr 4) {
                0 -> { // single frame
                    val len = b[0] and 0x0F
                    if (b.size < 1 + len) return null
                    return ByteArray(len) { b[1 + it].toByte() }
                }
                1 -> { // first frame
                    if (b.size < 2) return null
                    expected = ((b[0] and 0x0F) shl 8) or b[1]
                    out.clear()
                    b.drop(2).forEach { out.add(it.toByte()) }
                }
                2 -> b.drop(1).forEach { out.add(it.toByte()) } // consecutive frame
            }
        }
        if (expected < 0 || out.size < expected) return null
        return out.subList(0, expected).toByteArray()
    }
}
