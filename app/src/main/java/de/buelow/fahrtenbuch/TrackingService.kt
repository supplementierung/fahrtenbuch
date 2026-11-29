package de.buelow.fahrtenbuch

import android.Manifest
import android.annotation.SuppressLint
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
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlin.math.roundToInt

/**
 * Zeichnet eine Fahrt per GPS auf.
 *
 * Ablauf:
 *  - Start: Android meldet „im Fahrzeug" → Mitteilung „Fahrt erkannt" (Ich fahre nicht / Privat / Pause).
 *  - Anhalten (≥ 3 Min. Stillstand, oder ausgestiegen + 1 Min.): Frage „Fahrt beenden?" (Beenden / Pause / Weiter).
 *    Fährt man weiter, läuft dieselbe Fahrt weiter; der Halt wird als Zwischenstopp gemerkt.
 *  - Ohne Antwort: Ende nach einstellbarem Stillstand (Standard 20 Min.), vorher wird das GPS nochmal geprüft.
 *  - Pause: GPS weitgehend aus, kein automatisches Ende; Losfahren setzt die Fahrt automatisch fort.
 *    Spätestens nach 4 Std. endet die Fahrt (Ende = Beginn der Pause).
 *  - GPS-Aussetzer (Tunnel, Handy in der Tasche) zählen NICHT als Stillstand.
 */
class TrackingService : Service() {

    companion object {
        const val ACTION_START = "de.buelow.fahrtenbuch.START"
        const val ACTION_VEHICLE_EXIT = "de.buelow.fahrtenbuch.VEHICLE_EXIT"
        const val ACTION_STOP = "de.buelow.fahrtenbuch.STOP"
        const val ACTION_DISCARD = "de.buelow.fahrtenbuch.DISCARD"
        const val ACTION_NOT_DRIVING = "de.buelow.fahrtenbuch.NOT_DRIVING"
        const val ACTION_CONTINUE = "de.buelow.fahrtenbuch.CONTINUE"
        const val ACTION_PAUSE = "de.buelow.fahrtenbuch.PAUSE"
        const val CHANNEL_TRACKING = "fahrt_erkannt"
        const val CHANNEL_TRIPS = "trips"
        const val CHANNEL_CHECK = "fahrt_pruefen"
        const val ACTION_CONFIRM = "de.buelow.fahrtenbuch.CONFIRM"
        private const val NOTIF_TRACKING = 1001
        private const val NOTIF_ASK = 1002

        private const val MIN_TRIP_METERS = 500.0
        private const val MOVING_SPEED_MS = 2.5f            // ab ~9 km/h gilt: fährt
        private const val STILL_SPEED_MS = 1.2f             // darunter: steht
        private const val ASK_AFTER_EXIT_MS = 60_000L       // ausgestiegen + 1 Min. Stillstand → fragen
        private const val ASK_PARKED_MS = 3 * 60_000L       // 3 Min. Stillstand → fragen
        private const val FRESH_FIX_MS = 90_000L            // nur frische GPS-Messungen zählen als Beweis für Stillstand
        private const val NO_GPS_END_MS = 30 * 60_000L      // 30 Min. ganz ohne GPS (z. B. Tiefgarage) → wie Stillstand
        private const val MAX_PAUSE_MS = 4 * 60 * 60_000L   // Pause höchstens 4 Std.
        private const val PAUSE_RESUME_METERS = 300f        // in der Pause > 300 m bewegt → Fahrt geht weiter
        private const val MAX_ACCURACY_DIST_M = 35f         // für die Strecke nur genaue Punkte
        private const val MAX_ACCURACY_SPEED_M = 100f       // für „fährt/steht" reichen gröbere Punkte
        private const val FIRST_MINUTES_MS = 10 * 60_000L   // in den ersten 10 Min.: „Ich fahre nicht" anbieten

        @Volatile
        var isRunning = false
            private set
        @Volatile
        var currentMeters = 0.0
            private set
        @Volatile
        var trackingSince = 0L
            private set
        @Volatile
        var askingSince = 0L
            private set
        @Volatile
        var pausedSince = 0L
            private set
        @Volatile
        var stopCount = 0
            private set

        /** false = Bewegung erkannt, aber das Auto-Gerät (OOONO) hat sich noch nicht verbunden. */
        @Volatile
        var confirmed = true
            private set

        fun confirmNow(context: Context) { if (isRunning) send(context, ACTION_CONFIRM) }

        fun start(context: Context) {
            val i = Intent(context, TrackingService::class.java).setAction(ACTION_START)
            try { ContextCompat.startForegroundService(context, i) } catch (_: Exception) { }
        }

        fun signalVehicleExit(context: Context) { if (isRunning) send(context, ACTION_VEHICLE_EXIT) }
        fun stopNow(context: Context) { if (isRunning) send(context, ACTION_STOP) }
        fun continueNow(context: Context) { if (isRunning) send(context, ACTION_CONTINUE) }
        fun pauseNow(context: Context) { if (isRunning) send(context, ACTION_PAUSE) }
        fun discardNow(context: Context) { if (isRunning) send(context, ACTION_DISCARD) }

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
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_CHECK, "Fahrt wird geprüft (still)", NotificationManager.IMPORTANCE_MIN)
                    .apply { setShowBadge(false); description = "Bewegung erkannt, wartet auf das Auto-Gerät" }
            )
        }
    }

    /** Ein Halt unterwegs (Pause oder längerer Stopp, nach dem es weiterging). */
    private class Stop(val loc: Location, val from: Long, var until: Long)

    private lateinit var fused: FusedLocationProviderClient
    private val handler = Handler(Looper.getMainLooper())

    private var startLocation: Location? = null
    private var lastLocation: Location? = null      // letzter genauer Punkt (für die Strecke)
    private var lastAnyFix: Location? = null        // letzter Punkt überhaupt
    private var distanceMeters = 0.0
    private var startedAt = 0L
    private var lastMovingAt = 0L
    private var lastFixAt = 0L
    private var lastStillFixAt = 0L
    private var exitSignalAt = 0L
    private var finishing = false
    private var verifying = false
    private var updates = 0
    private val stops = mutableListOf<Stop>()
    private var pauseLocation: Location? = null
    private var highAccuracy = false
    private var haltStartedAt = 0L
    private var alerted = false

    private val callback = object : LocationCallback() {
        override fun onLocationResult(result: LocationResult) {
            result.locations.forEach { onLocation(it) }
        }
    }

    private val checker = object : Runnable {
        override fun run() {
            checkState()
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
        val now = System.currentTimeMillis()
        when (intent?.action) {
            ACTION_CONFIRM -> if (isRunning && !confirmed) {
                confirmed = true
                alerted = false
                notifySafe(NOTIF_TRACKING, trackingNotification())
            }
            ACTION_START -> if (!isRunning) begin() else {
                promote()
                exitSignalAt = 0L
                if (pausedSince > 0) resume()   // wieder eingestiegen
            }
            ACTION_VEHICLE_EXIT -> if (isRunning) exitSignalAt = now
            ACTION_STOP -> finish(manual = true)
            ACTION_DISCARD -> { TripStore.snoozeUntilExit(this); discard() }
            ACTION_NOT_DRIVING -> { TripStore.snoozeUntilExit(this); discard() }
            ACTION_PAUSE -> pause()
            ACTION_CONTINUE -> if (isRunning) {
                if (pausedSince > 0) resume() else {
                    lastMovingAt = now
                    exitSignalAt = 0L
                    cancelAsk(recordStop = false)
                }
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

    @SuppressLint("MissingPermission")
    private fun begin() {
        confirmed = when (TripStore.triggerMode(this)) {
            TripStore.MODE_CONFIRM -> TripStore.isCarConnected(this)
            else -> true
        }
        alerted = false
        isRunning = true // vor promote(), damit die Mitteilung die richtigen Knöpfe zeigt
        startedAt = System.currentTimeMillis()
        trackingSince = startedAt
        if (!promote()) { isRunning = false; stopSelf(); return }
        finishing = false
        verifying = false
        lastMovingAt = startedAt
        lastFixAt = 0L
        lastStillFixAt = 0L
        exitSignalAt = 0L
        askingSince = 0L
        pausedSince = 0L
        distanceMeters = 0.0
        currentMeters = 0.0
        startLocation = null
        lastLocation = null
        lastAnyFix = null
        pauseLocation = null
        stops.clear()
        stopCount = 0
        updates = 0
        try {
            // Die Erkennung meldet sich erst nach 1–2 Min. Fahrt; der letzte bekannte Standort
            // liegt meist noch am echten Startpunkt.
            fused.lastLocation.addOnSuccessListener { loc ->
                if (loc != null && startLocation == null && System.currentTimeMillis() - loc.time < 15 * 60_000L) {
                    startLocation = loc
                }
            }
        } catch (_: SecurityException) { }
        if (!requestUpdates(high = true)) { shutdown(); return }
        handler.postDelayed(checker, 20_000L)
    }

    @SuppressLint("MissingPermission")
    private fun requestUpdates(high: Boolean): Boolean {
        try { fused.removeLocationUpdates(callback) } catch (_: Exception) { }
        highAccuracy = high
        val req = if (high)
            LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 5_000L).setMinUpdateDistanceMeters(10f).build()
        else
            LocationRequest.Builder(Priority.PRIORITY_BALANCED_POWER_ACCURACY, 60_000L).setMinUpdateDistanceMeters(50f).build()
        return try {
            fused.requestLocationUpdates(req, callback, Looper.getMainLooper())
            true
        } catch (_: SecurityException) {
            false
        }
    }

    private fun onLocation(loc: Location) {
        if (finishing) return
        val now = System.currentTimeMillis()

        // In der Pause: nur prüfen, ob wir uns deutlich wegbewegt haben → weiterfahren.
        if (pausedSince > 0) {
            val p = pauseLocation
            val movedAway = p != null && loc.distanceTo(p) > PAUSE_RESUME_METERS &&
                (!loc.hasAccuracy() || loc.accuracy < 150f)
            val fast = loc.hasSpeed() && loc.speed >= MOVING_SPEED_MS
            if (movedAway || fast) resume()
            return
        }

        if (!loc.hasAccuracy() || loc.accuracy <= MAX_ACCURACY_SPEED_M) {
            lastFixAt = now
            lastAnyFix = loc
            if (loc.hasSpeed()) {
                if (loc.speed >= MOVING_SPEED_MS) onMoving(now)
                else if (loc.speed < STILL_SPEED_MS) lastStillFixAt = now
            }
        }

        if (loc.hasAccuracy() && loc.accuracy > MAX_ACCURACY_DIST_M) return
        val prev = lastLocation
        if (prev == null) {
            val start = startLocation
            if (start == null) startLocation = loc
            else {
                val d = start.distanceTo(loc)
                if (d < 10_000f) distanceMeters += d
            }
            lastLocation = loc
        } else {
            val d = prev.distanceTo(loc)
            if (d >= 15f) {
                val dtSec = ((loc.time - prev.time) / 1000.0).coerceAtLeast(1.0)
                if (d / dtSec >= MOVING_SPEED_MS) onMoving(now) else if (d / dtSec < STILL_SPEED_MS) lastStillFixAt = now
                distanceMeters += d
                lastLocation = loc
            } else if (!loc.hasSpeed()) {
                lastStillFixAt = now // kaum bewegt
            }
        }
        currentMeters = distanceMeters
        if (++updates % 6 == 0) notifySafe(NOTIF_TRACKING, trackingNotification())
    }

    private fun onMoving(now: Long) {
        lastMovingAt = now
        exitSignalAt = 0L
        if (askingSince > 0) cancelAsk(recordStop = true) // nach einem Halt weitergefahren
    }

    private fun autoEndMs() = TripStore.autoEndMinutes(this) * 60_000L

    private fun checkState() {
        if (finishing || verifying) return
        val now = System.currentTimeMillis()

        if (pausedSince > 0) {
            if (now - pausedSince >= MAX_PAUSE_MS) finish(manual = false, endAtPause = true)
            return
        }

        val still = now - lastMovingAt
        val freshStill = now - lastStillFixAt < FRESH_FIX_MS       // GPS sagt gerade: steht
        val noGps = now - lastFixAt >= NO_GPS_END_MS || (lastFixAt == 0L && now - startedAt >= NO_GPS_END_MS)
        val exited = exitSignalAt > 0 && now - exitSignalAt >= ASK_AFTER_EXIT_MS

        // Stillstand nur, wenn das GPS ihn bestätigt (oder ausgestiegen bzw. sehr lange gar kein GPS).
        val confirmedStill = freshStill || noGps || (exited && now - lastFixAt > FRESH_FIX_MS)

        if (askingSince == 0L) {
            val shouldAsk = confirmedStill && ((exited && still >= ASK_AFTER_EXIT_MS) || still >= ASK_PARKED_MS)
            if (shouldAsk && !confirmed) { discard(); return }   // z. B. Bus: OOONO hat sich nie verbunden
            if (shouldAsk) askToFinish()
        } else if (still >= autoEndMs() && confirmedStill) {
            verifyThenFinish()
        }
    }

    /** Vor dem automatischen Ende nochmal frisch messen: fährt das Auto doch? */
    @SuppressLint("MissingPermission")
    private fun verifyThenFinish() {
        verifying = true
        try {
            fused.getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, com.google.android.gms.tasks.CancellationTokenSource().token)
                .addOnCompleteListener { task ->
                    verifying = false
                    val loc = if (task.isSuccessful) task.result else null
                    val moving = loc != null && loc.hasSpeed() && loc.speed >= MOVING_SPEED_MS
                    if (moving) onMoving(System.currentTimeMillis()) else finish(manual = false)
                }
        } catch (_: Exception) {
            verifying = false
            finish(manual = false)
        }
    }

    // ── Halt / Pause ───────────────────────────────────────────────────────

    private fun haltLocation(): Location? = lastAnyFix ?: lastLocation

    private fun askToFinish() {
        askingSince = System.currentTimeMillis()
        haltStartedAt = lastMovingAt.coerceAtLeast(startedAt)
        val min = TripStore.autoEndMinutes(this)
        val n = NotificationCompat.Builder(this, CHANNEL_TRIPS)
            .setSmallIcon(R.drawable.ic_stat_car)
            .setContentTitle("Angehalten – Fahrt beenden?")
            .setContentText("Längerer Halt? Dann „Pause\". Sonst Ende nach $min Min. Stillstand.")
            .setStyle(NotificationCompat.BigTextStyle().bigText(
                "${kmText(distanceMeters / 1000.0)} bisher. Längerer Halt (Baumarkt, Mittag)? Tippe auf „Pause\" – dann endet nichts. " +
                    "Fährst du einfach weiter, läuft die Fahrt weiter. Ohne Antwort endet sie nach $min Min. Stillstand."))
            .setContentIntent(openAppIntent())
            .addAction(0, "Fahrt beenden", serviceIntent(ACTION_STOP, 4))
            .addAction(0, "Pause", serviceIntent(ACTION_PAUSE, 5))
            .addAction(0, "Weiter", serviceIntent(ACTION_CONTINUE, 3))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .build()
        notifySafe(NOTIF_ASK, n)
        notifySafe(NOTIF_TRACKING, trackingNotification())
    }

    private fun cancelAsk(recordStop: Boolean) {
        val since = askingSince
        askingSince = 0L
        NotificationManagerCompat.from(this).cancel(NOTIF_ASK)
        if (recordStop && since > 0) {
            haltLocation()?.let { stops += Stop(it, haltStartedAt, System.currentTimeMillis()) }
            stopCount = stops.size
        }
        notifySafe(NOTIF_TRACKING, trackingNotification())
    }

    private fun pause() {
        if (!isRunning || pausedSince > 0) return
        val now = System.currentTimeMillis()
        val haltStart = if (askingSince > 0) haltStartedAt else now
        askingSince = 0L
        NotificationManagerCompat.from(this).cancel(NOTIF_ASK)
        pausedSince = haltStart
        pauseLocation = haltLocation()
        requestUpdates(high = false) // GPS weitgehend aus
        notifySafe(NOTIF_TRACKING, trackingNotification())
    }

    private fun resume() {
        if (pausedSince == 0L) return
        val now = System.currentTimeMillis()
        pauseLocation?.let { stops += Stop(it, pausedSince, now) }
        stopCount = stops.size
        // Die Strecke ab dem Pausenort weiterzählen (deckt die Erkennungs-Verzögerung ab).
        lastLocation = pauseLocation ?: lastLocation
        pausedSince = 0L
        pauseLocation = null
        lastMovingAt = now
        exitSignalAt = 0L
        requestUpdates(high = true)
        notifySafe(NOTIF_TRACKING, trackingNotification())
    }

    // ── Ende ───────────────────────────────────────────────────────────────

    private fun finish(manual: Boolean, endAtPause: Boolean = false) {
        if (finishing) return
        if (!isRunning) { stopSelf(); return }
        finishing = true
        handler.removeCallbacks(checker)
        try { fused.removeLocationUpdates(callback) } catch (_: Exception) { }
        NotificationManagerCompat.from(this).cancel(NOTIF_ASK)

        val start = startLocation
        val end = (if (pausedSince > 0) pauseLocation else null) ?: lastLocation ?: lastAnyFix
        val meters = distanceMeters
        val startTime = startedAt
        val endTime = when {
            pausedSince > 0 -> pausedSince
            manual && askingSince == 0L -> System.currentTimeMillis()
            lastMovingAt > startedAt -> lastMovingAt
            else -> System.currentTimeMillis()
        }
        val haltList = stops.toList()

        if (start == null || end == null || meters < MIN_TRIP_METERS) { shutdown(); return }

        Thread {
            val from = describe(start)
            val to = describe(end)
            val id = UUID.randomUUID().toString()
            val km = (meters / 100.0).roundToInt() / 10.0
            val stopsJson = JSONArray()
            for (s in haltList) {
                if (s.loc.distanceTo(end) < 150f) continue // Halt am Ziel ist kein Zwischenstopp
                stopsJson.put(JSONObject().put("address", describe(s.loc)).put("from", s.from).put("until", s.until)
                    .put("lat", s.loc.latitude).put("lng", s.loc.longitude))
            }
            val trip = JSONObject()
                .put("id", id).put("start", startTime).put("end", endTime).put("km", km)
                .put("fromAddress", from).put("toAddress", to)
                .put("fromLat", start.latitude).put("fromLng", start.longitude)
                .put("toLat", end.latitude).put("toLng", end.longitude)
                .put("stops", stopsJson)
            TripStore.addPending(this, trip)
            postTripNotification(id, km, from, to, stopsJson.length())
            handler.post { shutdown() }
        }.start()
    }

    /** Privat / Ich fahre nicht: abbrechen, nichts speichern. */
    private fun discard() {
        if (!isRunning) { stopSelf(); return }
        finishing = true
        handler.removeCallbacks(checker)
        try { fused.removeLocationUpdates(callback) } catch (_: Exception) { }
        shutdown()
    }

    private fun shutdown() {
        askingSince = 0L
        pausedSince = 0L
        NotificationManagerCompat.from(this).cancel(NOTIF_ASK)
        isRunning = false
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        // Erkennung neu anmelden: sitzt man noch im Auto, meldet Android das sofort wieder.
        if (TripStore.isEnabled(this)) handler.postDelayed({ Detection.restart(applicationContext) }, 3_000L)
        stopSelf()
    }

    override fun onDestroy() {
        isRunning = false
        try { fused.removeLocationUpdates(callback) } catch (_: Exception) { }
        super.onDestroy()
    }

    // ── Adressen ───────────────────────────────────────────────────────────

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

    // ── Mitteilungen ───────────────────────────────────────────────────────

    private fun kmText(km: Double) = String.format(Locale.GERMANY, "%.1f km", km)
    private fun hhmm(t: Long) = SimpleDateFormat("HH:mm", Locale.GERMANY).format(Date(t))

    private fun serviceIntent(action: String, code: Int): PendingIntent = PendingIntent.getService(
        this, code, Intent(this, TrackingService::class.java).setAction(action),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    private fun openAppIntent(): PendingIntent = PendingIntent.getActivity(
        this, 0,
        Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    private fun trackingNotification(): Notification {
        val now = System.currentTimeMillis()
        if (!confirmed) {
            return NotificationCompat.Builder(this, CHANNEL_CHECK)
                .setSmallIcon(R.drawable.ic_stat_car)
                .setOngoing(true)
                .setSilent(true)
                .setPriority(NotificationCompat.PRIORITY_MIN)
                .setContentTitle("Fahrt wird geprüft")
                .setContentText("Wird nur gespeichert, wenn sich dein Auto-Gerät verbindet")
                .setContentIntent(openAppIntent())
                .build()
        }
        val firstAlert = !alerted
        alerted = true
        val b = NotificationCompat.Builder(this, CHANNEL_TRACKING)
            .setSmallIcon(R.drawable.ic_stat_car)
            .setOngoing(true)
            .setOnlyAlertOnce(!firstAlert) // beim Erkennen/Bestätigen einmal Ton, danach still
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_NAVIGATION)
            .setContentIntent(openAppIntent())
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        val km = kmText(distanceMeters / 1000.0)
        when {
            pausedSince > 0 -> b.setContentTitle("Pause seit ${hhmm(pausedSince)}")
                .setContentText("$km bisher · beim Losfahren geht die Fahrt automatisch weiter")
                .addAction(0, "Weiter", serviceIntent(ACTION_CONTINUE, 3))
                .addAction(0, "Fahrt beenden", serviceIntent(ACTION_STOP, 1))
            now - startedAt < FIRST_MINUTES_MS -> b.setContentTitle("Fahrt erkannt – wird aufgezeichnet")
                .setContentText("$km bisher · Bus, Bahn oder Beifahrer? „Ich fahre nicht\" tippen")
                .addAction(0, "Ich fahre nicht", serviceIntent(ACTION_NOT_DRIVING, 6))
                .addAction(0, "Privat", serviceIntent(ACTION_DISCARD, 2))
                .addAction(0, "Pause", serviceIntent(ACTION_PAUSE, 5))
            else -> b.setContentTitle("Fahrt läuft · $km")
                .setContentText(if (stopCount > 0) "$stopCount Zwischenstopp(s) gemerkt" else "seit ${hhmm(startedAt)}")
                .addAction(0, "Pause", serviceIntent(ACTION_PAUSE, 5))
                .addAction(0, "Fahrt beenden", serviceIntent(ACTION_STOP, 1))
                .addAction(0, "Privat", serviceIntent(ACTION_DISCARD, 2))
        }
        return b.build()
    }

    private fun postTripNotification(id: String, km: Double, from: String, to: String, stopsN: Int) {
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
        val via = if (stopsN > 0) "\n($stopsN Zwischenstopp${if (stopsN > 1) "s" else ""})" else ""
        val n = NotificationCompat.Builder(this, CHANNEL_TRIPS)
            .setSmallIcon(R.drawable.ic_stat_car)
            .setContentTitle("Fahrt beendet · ${kmText(km)}")
            .setContentText("Beruflich oder privat?")
            .setStyle(NotificationCompat.BigTextStyle().bigText("$from\n→ $to$via\n\nBeruflich oder privat?"))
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
