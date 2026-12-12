package dev.leaflogger

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.BufferedWriter
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Live values shown on screen; written by the service, read by the activity. */
data class Live(
    val timeMs: Long = 0,
    val pack: LeafDecoders.Pack? = null,
    val cells: LeafDecoders.Cells? = null,
    val temps: List<Int?>? = null,
    val health: LeafDecoders.Health? = null,
    val speedKmh: Double? = null,
    val motorKw: Double? = null,
    val ambientC: Double? = null,
    val gpsSpeedKmh: Double? = null,
    val pollHz: Double? = null,
)

object LoggerState {
    val running = MutableStateFlow(false)
    val status = MutableStateFlow("Idle")
    val live = MutableStateFlow(Live())
    val traffic = MutableStateFlow<List<String>>(emptyList())

    fun addTraffic(s: String) {
        traffic.value = (traffic.value + s).takeLast(12)
    }
}

/**
 * Two files per logging session, in the app's external files dir under logs/:
 *  - <stamp>_data.csv : one decoded row per pack poll
 *  - <stamp>_raw.csv  : every diagnostic reply exactly as received (for checking the decoders)
 */
class SessionLog(context: Context) {

    companion object {
        fun dir(context: Context) = File(context.getExternalFilesDir(null), "logs").apply { mkdirs() }

        val DATA_HEADER = listOf(
            "epoch_ms", "time", "speed_kmh", "motor_kw", "ambient_c",
            "gps_speed_kmh", "lat", "lon", "gps_accuracy_m",
            "pack_v", "pack_a", "power_kw", "soc_pct", "v12",
            "cell_min_mv", "cell_max_mv", "cell_avg_mv", "cell_sum_v", "pack_v_2102",
            "hx_pct", "soh_pct", "ah",
            "temp1_c", "temp2_c", "temp3_c", "temp4_c",
        ).joinToString(",")
    }

    private val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
    private val timeFmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSZ", Locale.US)
    val dataFile = File(dir(context), "${stamp}_data.csv")
    val rawFile = File(dir(context), "${stamp}_raw.csv")
    private val data: BufferedWriter = dataFile.bufferedWriter()
    private val raw: BufferedWriter = rawFile.bufferedWriter()

    init {
        data.write(DATA_HEADER + "\n")
        raw.write("epoch_ms,ecu,request,error,payload_hex,adapter_text\n")
        data.flush(); raw.flush()
    }

    @Synchronized
    fun raw(ecu: Ecu, request: String, r: Reply) {
        val hex = r.payload?.joinToString("") { "%02X".format(it) } ?: ""
        val text = r.raw.trim().replace("\r", "|").replace("\n", "|").replace(",", ";")
        raw.write("${System.currentTimeMillis()},${ecu.name},$request,${r.error ?: ""},$hex,$text\n")
        raw.flush()
    }

    @Synchronized
    fun row(live: Live, lat: Double?, lon: Double?, accuracy: Float?) {
        fun f(v: Double?, digits: Int) = v?.let { "%.${digits}f".format(Locale.US, it) } ?: ""
        val p = live.pack
        val c = live.cells
        val h = live.health
        val t = live.temps ?: emptyList()
        val cols = listOf(
            live.timeMs.toString(), timeFmt.format(Date(live.timeMs)),
            f(live.speedKmh, 1), f(live.motorKw, 2), f(live.ambientC, 1),
            f(live.gpsSpeedKmh, 1), f(lat, 6), f(lon, 6), accuracy?.let { "%.0f".format(Locale.US, it) } ?: "",
            f(p?.voltage, 2), f(p?.current, 2), f(p?.powerKw, 2), f(p?.socPct, 2), f(p?.v12, 2),
            c?.min?.toString() ?: "", c?.max?.toString() ?: "", f(c?.avg, 1), f(c?.sumVolts, 2), f(c?.packVolts, 2),
            f(h?.hxPct, 2), f(h?.sohPct, 2), f(h?.ah, 2),
        ) + (0 until 4).map { t.getOrNull(it)?.toString() ?: "" }
        data.write(cols.joinToString(",") + "\n")
        data.flush()
    }

    fun close() {
        runCatching { data.close() }
        runCatching { raw.close() }
    }
}
