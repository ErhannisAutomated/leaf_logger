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
        private const val HEALTH_EVERY = 120     // polls (~1 min); 21 61 is a long (~330 byte) reply

        /**
         * Every request this app sends to the car. All are service 0x21 (read data by local
         * identifier) to the battery controller, and all are polled by OVMS and/or Battery-Emulator.
         * Do not add other services (10, 27, 2E, 31, 3B, 14...) here: those change ECU state.
         */
        const val REQ_PACK = "2101"
        const val REQ_CELLS = "2102"
        const val REQ_TEMPS = "2104"
        const val REQ_SHUNTS = "2106" // cell balancing; logged raw only
        const val REQ_HEALTH = "2161"

        // Service 0x22 (read data by identifier) to the VCM; see LeafDecoders for the source.
        const val REQ_SPEED = "22121A"
        const val REQ_MOTOR_POWER = "221146"
        const val REQ_AMBIENT = "22115D"
        /** Stop asking the VCM after this many failures in a row with no success yet. */
        private const val VCM_GIVE_UP = 5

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
        var vcmEnabled = true
        var vcmEverOk = false
        var vcmFailStreak = 0
        // A dropped BLE link makes query() throw IOException, which ends this loop and reconnects.
        suspend fun ask(ecu: Ecu, req: String): Reply {
            val r = elm.query(ecu, req)
            sessionLog.raw(ecu, req, r)
            return r
        }
        while (scope.isActive) {
            val start = System.currentTimeMillis()

            val packReply = ask(Ecus.LBC, REQ_PACK)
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
            var health = live.health
            if (pack != null && cycle % TEMPS_EVERY == 0L) temps = LeafDecoders.temps(ask(Ecus.LBC, REQ_TEMPS)) ?: temps
            if (pack != null && cycle % CELLS_EVERY == 0L) cells = LeafDecoders.cells(ask(Ecus.LBC, REQ_CELLS)) ?: cells
            if (pack != null && cycle % HEALTH_EVERY == 0L) {
                health = LeafDecoders.health(ask(Ecus.LBC, REQ_HEALTH)) ?: health
                ask(Ecus.LBC, REQ_SHUNTS)
            }

            var speed: Double? = null
            var motorKw: Double? = null
            var ambient = live.ambientC
            if (pack != null && vcmEnabled) {
                val speedReply = ask(Ecus.VCM, REQ_SPEED)
                speed = LeafDecoders.speedKmh(speedReply)
                motorKw = LeafDecoders.motorPowerKw(ask(Ecus.VCM, REQ_MOTOR_POWER))
                if (cycle % TEMPS_EVERY == 0L) ambient = LeafDecoders.ambientC(ask(Ecus.VCM, REQ_AMBIENT)) ?: ambient
                if (speed != null) {
                    vcmEverOk = true
                    vcmFailStreak = 0
                } else if (!vcmEverOk && ++vcmFailStreak >= VCM_GIVE_UP) {
                    vcmEnabled = false
                    status("VCM not answering speed requests (${speedReply.error ?: "?"}); logging battery only.")
                }
            }

            val loc = lastLocation?.takeIf { start - it.time < 5_000 }
            val hz = if (lastStart > 0) 1000.0 / (start - lastStart) else null
            lastStart = start
            live = Live(
                timeMs = start,
                pack = pack,
                cells = cells,
                temps = temps,
                health = health,
                speedKmh = speed,
                motorKw = motorKw,
                ambientC = ambient,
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
