package de.buelow.fahrtenbuch

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Geocoder
import android.location.Location
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import org.json.JSONObject
import java.util.Locale
import java.util.UUID
import kotlin.math.roundToInt

/**
 * Zeichnet eine Fahrt per GPS auf (Vordergrund-Dienst mit dezenter Mitteilung),
 * erkennt das Ende und fragt dann per Mitteilung: „Beruflich oder privat?"
 */
class TrackingService : Service() {

    companion object {
        const val ACTION_START = "de.buelow.fahrtenbuch.START"
        const val ACTION_VEHICLE_EXIT = "de.buelow.fahrtenbuch.VEHICLE_EXIT"
        const val ACTION_STOP = "de.buelow.fahrtenbuch.STOP"
        const val ACTION_DISCARD = "de.buelow.fahrtenbuch.DISCARD"
        const val ACTION_CONTINUE = "de.buelow.fahrtenbuch.CONTINUE"
        const val CHANNEL_TRACKING = "fahrt_erkannt"
        const val CHANNEL_TRIPS = "trips"
        private const val NOTIF_TRACKING = 1001
        private const val NOTIF_ASK = 1002

        private const val MIN_TRIP_METERS = 500.0          // kürzere „Fahrten" werden verworfen
        private const val MOVING_SPEED_MS = 2.5f           // ab ~9 km/h gilt: fährt
        private const val ASK_AFTER_EXIT_MS = 60_000L      // „ausgestiegen" + 1 min Stillstand → fragen
        private const val ASK_PARKED_MS = 3 * 60_000L      // ohne Aussteige-Signal: 3 min Stillstand → fragen
        // Endgültiges Ende ohne Antwort: in den Einstellungen wählbar (Standard 15 min Stillstand).
        private const val MAX_ACCURACY_M = 35f             // ungenaue GPS-Punkte ignorieren

        @Volatile
        var isRunning = false
            private set

        /** Für die Anzeige in der App: bisher gefahrene Meter und Startzeit. */
        @Volatile
        var currentMeters = 0.0
            private set

        @Volatile
        var trackingSince = 0L
            private set

        /** >0: seit wann gefragt wird „Fahrt beenden?" (Fahrzeug steht). */
        @Volatile
        var askingSince = 0L
            private set

        fun start(context: Context) {
            val i = Intent(context, TrackingService::class.java).setAction(ACTION_START)
            try { ContextCompat.startForegroundService(context, i) } catch (_: Exception) { }
        }

        fun signalVehicleExit(context: Context) { if (isRunning) send(context, ACTION_VEHICLE_EXIT) }

        fun stopNow(context: Context) { if (isRunning) send(context, ACTION_STOP) }

        fun continueNow(context: Context) { if (isRunning) send(context, ACTION_CONTINUE) }

        private fun send(context: Context, action: String) {
            try { context.startService(Intent(context, TrackingService::class.java).setAction(action)) } catch (_: Exception) { }
        }

        fun notificationIdFor(tripId: String) = (tripId.hashCode() and 0x7fffffff) or 0x10000

        fun createChannels(c: Context) {
            if (Build.VERSION.SDK_INT < 26) return
            val nm = c.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_TRACKING, "Fahrt erkannt / läuft", NotificationManager.IMPORTANCE_HIGH)
                    .apply { setShowBadge(false); description = "Erscheint, sobald eine Fahrt erkannt wird" }
            )
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_TRIPS, "Fahrt einordnen", NotificationManager.IMPORTANCE_HIGH)
            )
        }
    }

    private lateinit var fused: FusedLocationProviderClient
    private val handler = Handler(Looper.getMainLooper())

    private var startLocation: Location? = null
    private var lastLocation: Location? = null
    private var distanceMeters = 0.0
    private var startedAt = 0L
    private var lastMovingAt = 0L
    private var exitSignalAt = 0L
    private var finishing = false
    private var updates = 0

    private val callback = object : LocationCallback() {
        override fun onLocationResult(result: LocationResult) {
            result.locations.forEach { onLocation(it) }
        }
    }

    private val checker = object : Runnable {
        override fun run() {
            checkForStop()
            if (isRunning && !finishing) handler.postDelayed(this, 20_000L)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        fused = LocationServices.getFusedLocationProviderClient(this)
        createChannels(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> if (!isRunning) begin() else { promote(); exitSignalAt = 0L }
            ACTION_VEHICLE_EXIT -> exitSignalAt = System.currentTimeMillis()
            ACTION_STOP -> finish()
            ACTION_DISCARD -> discard()
            ACTION_CONTINUE -> if (isRunning) {
                lastMovingAt = System.currentTimeMillis()
                exitSignalAt = 0L
                cancelAsk()
            }
            else -> if (!isRunning) stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun promote(): Boolean = try {
        ServiceCompat.startForeground(
            this, NOTIF_TRACKING, trackingNotification(),
            if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0
        )
        true
    } catch (_: Exception) {
        false
    }

    private fun begin() {
        if (!promote()) { stopSelf(); return }
        isRunning = true
        finishing = false
        startedAt = System.currentTimeMillis()
        lastMovingAt = startedAt
        exitSignalAt = 0L
        askingSince = 0L
        distanceMeters = 0.0
        currentMeters = 0.0
        trackingSince = startedAt
        startLocation = null
        lastLocation = null
        updates = 0

        try {
            // Die Erkennung meldet sich erst nach 1–2 Minuten Fahrt. Der letzte bekannte
            // Standort liegt meist noch am echten Startpunkt – den nehmen wir als Start.
            fused.lastLocation.addOnSuccessListener { loc ->
                if (loc != null && startLocation == null && System.currentTimeMillis() - loc.time < 15 * 60_000L) {
                    startLocation = loc
                }
            }
            val req = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 5_000L)
                .setMinUpdateDistanceMeters(10f)
                .build()
            fused.requestLocationUpdates(req, callback, Looper.getMainLooper())
        } catch (_: SecurityException) {
            shutdown()
            return
        }
        handler.postDelayed(checker, 20_000L)
    }

    private fun onLocation(loc: Location) {
        if (finishing) return
        if (loc.hasAccuracy() && loc.accuracy > MAX_ACCURACY_M) return
        val now = System.currentTimeMillis()
        val prev = lastLocation
        if (prev == null) {
            val start = startLocation
            if (start == null) {
                startLocation = loc
            } else {
                val d = start.distanceTo(loc)
                if (d < 3_000f) distanceMeters += d
            }
            lastLocation = loc
        } else {
            val d = prev.distanceTo(loc)
            if (d >= 15f) {
                val dtSec = ((loc.time - prev.time) / 1000.0).coerceAtLeast(1.0)
                if (d / dtSec >= MOVING_SPEED_MS) lastMovingAt = now
                distanceMeters += d
                lastLocation = loc
            }
        }
        if (loc.hasSpeed() && loc.speed >= MOVING_SPEED_MS) {
            lastMovingAt = now
            exitSignalAt = 0L // weitergefahren (z. B. nur an der Ampel gestanden)
        }
        currentMeters = distanceMeters
        if (++updates % 6 == 0) notifySafe(NOTIF_TRACKING, trackingNotification())
    }

    private fun autoEndMs() = TripStore.autoEndMinutes(this) * 60_000L

    private fun checkForStop() {
        if (finishing) return
        val now = System.currentTimeMillis()
        val still = now - lastMovingAt
        if (askingSince == 0L) {
            val stopped = (exitSignalAt > 0 && now - exitSignalAt >= ASK_AFTER_EXIT_MS && still >= ASK_AFTER_EXIT_MS) ||
                still >= ASK_PARKED_MS
            if (stopped) askToFinish()
        } else if (lastMovingAt > askingSince) {
            cancelAsk() // weitergefahren → dieselbe Fahrt läuft weiter
        } else if (still >= autoEndMs()) {
            finish()
        }
    }

    private fun askToFinish() {
        askingSince = System.currentTimeMillis()
        val stop = PendingIntent.getService(
            this, 4, Intent(this, TrackingService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val cont = PendingIntent.getService(
            this, 3, Intent(this, TrackingService::class.java).setAction(ACTION_CONTINUE),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val min = TripStore.autoEndMinutes(this)
        val n = NotificationCompat.Builder(this, CHANNEL_TRIPS)
            .setSmallIcon(R.drawable.ic_stat_car)
            .setContentTitle("Angehalten – Fahrt beenden?")
            .setContentText("Sonst endet sie nach $min Min. Stillstand von selbst.")
            .setStyle(NotificationCompat.BigTextStyle().bigText(
                "${kmText(distanceMeters / 1000.0)} bisher. Fährst du weiter, läuft die Fahrt einfach weiter. Ohne Antwort endet sie nach $min Min. Stillstand."))
            .setContentIntent(open)
            .addAction(0, "Fahrt beenden", stop)
            .addAction(0, "Weiterfahren", cont)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .build()
        notifySafe(NOTIF_ASK, n)
    }

    private fun cancelAsk() {
        askingSince = 0L
        NotificationManagerCompat.from(this).cancel(NOTIF_ASK)
    }

    private fun finish() {
        if (finishing) return
        if (!isRunning) { stopSelf(); return }
        finishing = true
        handler.removeCallbacks(checker)
        try { fused.removeLocationUpdates(callback) } catch (_: Exception) { }

        val start = startLocation
        val end = lastLocation
        val meters = distanceMeters
        val startTime = startedAt
        val endTime = if (lastMovingAt > startedAt) lastMovingAt else System.currentTimeMillis()

        if (start == null || end == null || meters < MIN_TRIP_METERS) { shutdown(); return }

        Thread {
            val from = describe(start)
            val to = describe(end)
            val id = UUID.randomUUID().toString()
            val km = (meters / 100.0).roundToInt() / 10.0
            val trip = JSONObject()
                .put("id", id)
                .put("start", startTime)
                .put("end", endTime)
                .put("km", km)
                .put("fromAddress", from)
                .put("toAddress", to)
                .put("fromLat", start.latitude).put("fromLng", start.longitude)
                .put("toLat", end.latitude).put("toLng", end.longitude)
            TripStore.addPending(this, trip)
            postTripNotification(id, km, from, to)
            handler.post { shutdown() }
        }.start()
    }

    /** Privatfahrt: Aufzeichnung abbrechen, nichts speichern. */
    private fun discard() {
        if (!isRunning) { stopSelf(); return }
        finishing = true
        handler.removeCallbacks(checker)
        try { fused.removeLocationUpdates(callback) } catch (_: Exception) { }
        shutdown()
    }

    private fun shutdown() {
        cancelAsk()
        isRunning = false
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        isRunning = false
        handler.removeCallbacksAndMessages(null)
        try { fused.removeLocationUpdates(callback) } catch (_: Exception) { }
        super.onDestroy()
    }

    // ── Adressen ────────────────────────────────────────────────────────────

    @Suppress("DEPRECATION")
    private fun describe(loc: Location): String {
        try {
            if (Geocoder.isPresent()) {
                val a = Geocoder(this, Locale.GERMANY).getFromLocation(loc.latitude, loc.longitude, 1)?.firstOrNull()
                if (a != null) {
                    val street = listOfNotNull(a.thoroughfare, a.subThoroughfare).joinToString(" ")
                    val city = listOfNotNull(a.postalCode, a.locality).joinToString(" ")
                    val text = listOf(street, city).filter { it.isNotBlank() }.joinToString(", ")
                    if (text.isNotBlank()) return text
                    a.getAddressLine(0)?.let { return it }
                }
            }
        } catch (_: Exception) { }
        return String.format(Locale.GERMANY, "%.5f, %.5f", loc.latitude, loc.longitude)
    }

    // ── Mitteilungen ────────────────────────────────────────────────────────

    private fun kmText(km: Double) = String.format(Locale.GERMANY, "%.1f km", km)

    private fun trackingNotification(): Notification {
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this, 1,
            Intent(this, TrackingService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val discard = PendingIntent.getService(
            this, 2,
            Intent(this, TrackingService::class.java).setAction(ACTION_DISCARD),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_TRACKING)
            .setSmallIcon(R.drawable.ic_stat_car)
            .setContentTitle("Fahrt erkannt – wird aufgezeichnet")
            .setContentText("${kmText(distanceMeters / 1000.0)} bisher · am Ziel fragen wir: beruflich oder privat?")
            .setOngoing(true)
            .setOnlyAlertOnce(true) // nur beim Erkennen Ton/Einblendung, Updates still
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_NAVIGATION)
            .setContentIntent(open)
            .addAction(0, "Privat – nicht aufzeichnen", discard)
            .addAction(0, "Fahrt beenden", stop)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    private fun postTripNotification(id: String, km: Double, from: String, to: String) {
        val nid = notificationIdFor(id)
        val business = PendingIntent.getActivity(
            this, nid,
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(MainActivity.EXTRA_TRIP_ID, id),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val privateIntent = PendingIntent.getBroadcast(
            this, nid,
            Intent(this, NotificationActionReceiver::class.java)
                .setAction(NotificationActionReceiver.ACTION_PRIVATE)
                .putExtra(MainActivity.EXTRA_TRIP_ID, id),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val n = NotificationCompat.Builder(this, CHANNEL_TRIPS)
            .setSmallIcon(R.drawable.ic_stat_car)
            .setContentTitle("Fahrt beendet · ${kmText(km)}")
            .setContentText("Beruflich oder privat?")
            .setStyle(NotificationCompat.BigTextStyle().bigText("$from\n→ $to\n\nBeruflich oder privat?"))
            .setContentIntent(business)
            .addAction(0, "Privat", privateIntent)
            .addAction(0, "Beruflich", business)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .build()
        notifySafe(nid, n)
    }

    private fun notifySafe(id: Int, n: Notification) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        NotificationManagerCompat.from(this).notify(id, n)
    }
}
