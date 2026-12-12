package dev.leaflogger

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private val prefs by lazy { getSharedPreferences("settings", MODE_PRIVATE) }
    private var adapterAddress: String?
        get() = prefs.getString("address", null)
        set(v) { prefs.edit().putString("address", v).apply() }
    private var adapterName: String?
        get() = prefs.getString("name", null)
        set(v) { prefs.edit().putString("name", v).apply() }

    private lateinit var adapterText: TextView
    private lateinit var startStop: Button

    private var afterPermissions: (() -> Unit)? = null
    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
            val btOk = requiredBtPermissions().all { result[it] == true || granted(it) }
            if (btOk) afterPermissions?.invoke()
            else Toast.makeText(this, "Bluetooth permission is needed to talk to the adapter", Toast.LENGTH_LONG).show()
            afterPermissions = null
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.root)) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        adapterText = findViewById(R.id.adapterText)
        startStop = findViewById(R.id.startStopButton)
        val statusText = findViewById<TextView>(R.id.statusText)
        val liveText = findViewById<TextView>(R.id.liveText)
        val rawText = findViewById<TextView>(R.id.rawText)
        showAdapter()

        findViewById<Button>(R.id.pickButton).setOnClickListener { withPermissions { scanAndPick() } }
        startStop.setOnClickListener {
            if (LoggerState.running.value) {
                LoggerService.stop(this)
            } else {
                val addr = adapterAddress
                if (addr == null) {
                    Toast.makeText(this, "Choose the adapter first", Toast.LENGTH_SHORT).show()
                } else {
                    withPermissions { LoggerService.start(this, addr) }
                }
            }
        }
        findViewById<Button>(R.id.shareButton).setOnClickListener { shareLatestLog() }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { LoggerState.status.collect { statusText.text = it } }
                launch { LoggerState.running.collect { startStop.text = if (it) "Stop" else "Start" } }
                launch { LoggerState.live.collect { liveText.text = formatLive(it) } }
                launch { LoggerState.traffic.collect { rawText.text = it.reversed().joinToString("\n") } }
            }
        }
    }

    private fun showAdapter() {
        adapterText.text = adapterAddress?.let { "Adapter: ${adapterName ?: "?"} ($it)" } ?: "Adapter: (none chosen)"
    }

    private fun formatLive(l: Live): String {
        fun f(v: Double?, d: Int, unit: String) = v?.let { "%.${d}f %s".format(Locale.US, it, unit) } ?: "—"
        val p = l.pack
        val c = l.cells
        return buildString {
            appendLine("Power     ${f(p?.powerKw, 2, "kW")}")
            appendLine("Pack      ${f(p?.voltage, 2, "V")}   ${f(p?.current, 2, "A")} (unverified)")
            appendLine("SOC (LBC) ${f(p?.socPct, 2, "%")}")
            appendLine("12V batt  ${f(p?.v12, 2, "V")}")
            val h = l.health
            appendLine("SOH/Hx    ${f(h?.sohPct, 2, "%")} / ${f(h?.hxPct, 2, "%")}   ${f(h?.ah, 1, "Ah")}")
            appendLine("Speed     ${f(l.speedKmh, 1, "km/h")}   GPS ${f(l.gpsSpeedKmh, 1, "km/h")}")
            appendLine("Motor     ${f(l.motorKw, 2, "kW")}")
            appendLine("Outside   ${f(l.ambientC, 1, "°C")}")
            appendLine("Temps     ${l.temps?.joinToString(" ") { it?.let { t -> "$t°C" } ?: "—" } ?: "—"}")
            if (c != null) {
                appendLine("Cells     ${c.min}–${c.max} mV (Δ ${c.max - c.min})")
                appendLine("Σ cells   ${f(c.sumVolts, 2, "V")}  2102: ${f(c.packVolts, 2, "V")}  ← should match pack V")
            } else {
                appendLine("Cells     —")
            }
            append("Poll rate ${f(l.pollHz, 1, "Hz")}")
        }
    }

    // ---- permissions ----

    private fun granted(p: String) = ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    private fun requiredBtPermissions(): List<String> =
        if (Build.VERSION.SDK_INT >= 31) listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        else listOf(Manifest.permission.ACCESS_FINE_LOCATION) // BLE scanning needs location before Android 12

    private fun withPermissions(action: () -> Unit) {
        val wanted = buildList {
            addAll(requiredBtPermissions())
            add(Manifest.permission.ACCESS_FINE_LOCATION)   // GPS speed (optional)
            add(Manifest.permission.ACCESS_COARSE_LOCATION)
            if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
        }.distinct().filterNot { granted(it) }
        if (wanted.isEmpty()) action()
        else {
            afterPermissions = action
            permissionLauncher.launch(wanted.toTypedArray())
        }
    }

    // ---- adapter selection ----

    @SuppressLint("MissingPermission")
    private fun scanAndPick() {
        val adapter = getSystemService(BluetoothManager::class.java).adapter
        if (adapter == null || !adapter.isEnabled) {
            Toast.makeText(this, "Turn Bluetooth on first", Toast.LENGTH_SHORT).show()
            return
        }
        val scanner = adapter.bluetoothLeScanner ?: return
        val found = LinkedHashMap<String, String>() // address -> name
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val name = result.scanRecord?.deviceName ?: result.device.name ?: return
                found[result.device.address] = name
            }
        }
        LoggerState.status.value = "Scanning for BLE devices (6 s)… plug the adapter in first"
        scanner.startScan(cb)
        lifecycleScope.launch {
            delay(6_000)
            scanner.stopScan(cb)
            LoggerState.status.value = if (found.isEmpty()) "No BLE devices found" else "Pick your adapter"
            if (found.isEmpty()) return@launch
            // Likely OBD adapters first.
            val entries = found.entries.sortedByDescending { (_, n) ->
                listOf("obd", "lelink", "elm", "obdble", "ios-vlink", "vlink").any { n.lowercase().contains(it) }
            }
            AlertDialog.Builder(this@MainActivity)
                .setTitle("Choose OBD adapter")
                .setItems(entries.map { "${it.value}\n${it.key}" }.toTypedArray()) { _, i ->
                    adapterAddress = entries[i].key
                    adapterName = entries[i].value
                    showAdapter()
                }
                .show()
        }
    }

    // ---- sharing ----

    private fun shareLatestLog() {
        val files = SessionLog.dir(this).listFiles()?.filter { it.name.endsWith(".csv") }.orEmpty()
        val latestStamp = files.map { it.name.substringBeforeLast('_') }.maxOrNull()
        if (latestStamp == null) {
            Toast.makeText(this, "No logs yet", Toast.LENGTH_SHORT).show()
            return
        }
        val uris = ArrayList(files.filter { it.name.startsWith(latestStamp + "_") }.map {
            FileProvider.getUriForFile(this, "$packageName.files", it)
        })
        val send = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            type = "text/csv"
            putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(send, "Share log $latestStamp"))
    }
}
