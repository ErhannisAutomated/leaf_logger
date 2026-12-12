package dev.leaflogger

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Foreground service that owns the BLE connection and the polling loop, so logging
 * keeps going with the screen off. Reconnects automatically if the adapter drops.
 */
class LoggerService : Service() {

    companion object {
        const val EXTRA_ADDRESS = "address"
        const val ACTION_STOP = "dev.leaflogger.STOP"
        private const val CHANNEL = "logging"
        private const val NOTIFICATION_ID = 1

        /** Target time between pack polls. The adapter, not the car, is the limit. */
        private const val PACK_PERIOD_MS = 500L
        private const val TEMPS_EVERY = 10       // polls
        private const val CELLS_EVERY = 20       // polls
        private const val EXPLORE_EVERY = 120    // polls (~1 min)

        /**
         * Requests logged raw only (no decoder yet), so their layouts can be worked out
         * from real data later. Negative replies are harmless.
         */
        private val EXPLORE = listOf(
            Ecus.LBC to "2103",
            Ecus.LBC to "2105",
            Ecus.LBC to "2106",
            Ecus.LBC to "2161",
        )

        fun start(context: Context, address: String) {
            val i = Intent(context, LoggerService::class.java).putExtra(EXTRA_ADDRESS, address)
            ContextCompat.startForegroundService(context, i)
        }

        fun stop(context: Context) {
            context.startService(Intent(context, LoggerService::class.java).setAction(ACTION_STOP))
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var job: Job? = null
    private var log: SessionLog? = null
    private var wakeLock: PowerManager.WakeLock? = null

    @Volatile private var lastLocation: Location? = null
    private val locationListener = LocationListener { lastLocation = it }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        val address = intent?.getStringExtra(EXTRA_ADDRESS)
        if (address == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        goForeground()
        if (job == null) {
            LoggerState.running.value = true
            val sessionLog = SessionLog(this).also { log = it }
            startGps()
            wakeLock = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "LeafLogger:poll")
                .apply { acquire() }
            job = scope.launch { runWithReconnect(address, sessionLog) }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        job = null
        stopGps()
        log?.close()
        wakeLock?.let { if (it.isHeld) it.release() }
        LoggerState.running.value = false
        LoggerState.status.value = "Stopped. Log saved."
        super.onDestroy()
    }

    private fun hasPermission(p: String) =
        ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    private fun goForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Logging", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("Leaf Logger")
            .setContentText("Logging from OBD adapter")
            .setContentIntent(open)
            .setOngoing(true)
            .build()
        var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        if (hasPermission(Manifest.permission.ACCESS_FINE_LOCATION)) {
            types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, types)
    }

    @SuppressLint("MissingPermission")
    private fun startGps() {
        if (!hasPermission(Manifest.permission.ACCESS_FINE_LOCATION)) return
        val lm = getSystemService(LocationManager::class.java)
        if (lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, locationListener, Looper.getMainLooper())
        }
    }

    private fun stopGps() {
        getSystemService(LocationManager::class.java).removeUpdates(locationListener)
    }

    private fun status(s: String) {
        LoggerState.status.value = s
    }

    private suspend fun runWithReconnect(address: String, sessionLog: SessionLog) {
        while (scope.isActive) {
            val ble = BleSerial(this)
            try {
                status("Connecting to adapter…")
                ble.connect(address)
                val elm = Elm327(ble) { LoggerState.addTraffic(it) }
                status("Initialising ELM327…")
                val id = elm.init()
                status("Connected ($id). Polling…")
                pollLoop(elm, sessionLog)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                status("Error: ${e.message}. Retrying in 5 s…")
            } finally {
                ble.close()
            }
            delay(5_000)
        }
    }

    private suspend fun pollLoop(elm: Elm327, sessionLog: SessionLog) {
        var cycle = 0L
        var live = Live()
        var noReplyStreak = 0
        var lastStart = 0L
        // A dropped BLE link makes query() throw IOException, which ends this loop and reconnects.
        suspend fun ask(ecu: Ecu, req: String): Reply {
            val r = elm.query(ecu, req)
            sessionLog.raw(ecu, req, r)
            return r
        }
        while (scope.isActive) {
            val start = System.currentTimeMillis()

            val packReply = ask(Ecus.LBC, "2101")
            val pack = LeafDecoders.pack(packReply)
            if (pack == null) {
                noReplyStreak++
                if (noReplyStreak >= 3) status("No reply from battery controller (${packReply.error ?: "?"}). Is the car ON or charging?")
            } else {
                if (noReplyStreak >= 3) status("Polling…")
                noReplyStreak = 0
            }

            var temps = live.temps
            var cells = live.cells
            if (pack != null && cycle % TEMPS_EVERY == 0L) temps = LeafDecoders.temps(ask(Ecus.LBC, "2104")) ?: temps
            if (pack != null && cycle % CELLS_EVERY == 0L) cells = LeafDecoders.cells(ask(Ecus.LBC, "2102")) ?: cells
            if (pack != null && cycle % EXPLORE_EVERY == 0L) for ((ecu, req) in EXPLORE) ask(ecu, req)

            val loc = lastLocation?.takeIf { start - it.time < 5_000 }
            val hz = if (lastStart > 0) 1000.0 / (start - lastStart) else null
            lastStart = start
            live = Live(
                timeMs = start,
                pack = pack,
                cells = cells,
                temps = temps,
                gpsSpeedKmh = loc?.takeIf { it.hasSpeed() }?.speed?.let { it * 3.6 },
                pollHz = hz,
            )
            LoggerState.live.value = live
            if (pack != null) sessionLog.row(live, loc?.latitude, loc?.longitude, loc?.accuracy)

            cycle++
            val elapsed = System.currentTimeMillis() - start
            // Back off when the car isn't answering, to avoid hammering a sleeping bus.
            val period = if (noReplyStreak >= 3) 5_000L else PACK_PERIOD_MS
            if (elapsed < period) delay(period - elapsed)
        }
    }
}
