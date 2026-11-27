package de.buelow.fahrtenbuch

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.google.android.gms.location.ActivityRecognition
import com.google.android.gms.location.ActivityTransition
import com.google.android.gms.location.ActivityTransitionRequest
import com.google.android.gms.location.ActivityTransitionResult
import com.google.android.gms.location.DetectedActivity

/**
 * Fahrterkennung ohne Auto-Bluetooth: Android meldet über die
 * Activity-Recognition-API, wann man in ein Fahrzeug ein- und aussteigt.
 * Das läuft stromsparend im System – die App muss dafür nicht geöffnet sein.
 */
object Detection {
    private const val REQUEST_CODE = 4711

    private fun pendingIntent(c: Context): PendingIntent {
        val i = Intent(c, ActivityTransitionReceiver::class.java).setAction(ActivityTransitionReceiver.ACTION)
        // MUTABLE ist hier Pflicht: Google Play Services schreibt das Ergebnis in den Intent.
        return PendingIntent.getBroadcast(c, REQUEST_CODE, i, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)
    }

    @SuppressLint("MissingPermission")
    fun start(c: Context): Boolean {
        val transitions = listOf(
            ActivityTransition.Builder()
                .setActivityType(DetectedActivity.IN_VEHICLE)
                .setActivityTransition(ActivityTransition.ACTIVITY_TRANSITION_ENTER)
                .build(),
            ActivityTransition.Builder()
                .setActivityType(DetectedActivity.IN_VEHICLE)
                .setActivityTransition(ActivityTransition.ACTIVITY_TRANSITION_EXIT)
                .build(),
        )
        return try {
            ActivityRecognition.getClient(c)
                .requestActivityTransitionUpdates(ActivityTransitionRequest(transitions), pendingIntent(c))
            true
        } catch (_: SecurityException) {
            false
        }
    }

    /** Neu anmelden – sitzt man gerade im Auto, meldet Android das sofort wieder. */
    fun restart(c: Context) {
        stop(c)
        start(c)
    }

    @SuppressLint("MissingPermission")
    fun stop(c: Context) {
        try {
            ActivityRecognition.getClient(c).removeActivityTransitionUpdates(pendingIntent(c))
        } catch (_: Exception) { }
    }
}

class ActivityTransitionReceiver : BroadcastReceiver() {
    companion object {
        const val ACTION = "de.buelow.fahrtenbuch.TRANSITION"
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (!ActivityTransitionResult.hasResult(intent)) return
        if (!TripStore.isEnabled(context)) return
        val result = ActivityTransitionResult.extractResult(intent) ?: return
        val last = result.transitionEvents.lastOrNull { it.activityType == DetectedActivity.IN_VEHICLE } ?: return
        when (last.transitionType) {
            ActivityTransition.ACTIVITY_TRANSITION_ENTER ->
                if (!TripStore.isSnoozed(context) || TrackingService.isRunning) TrackingService.start(context)
            ActivityTransition.ACTIVITY_TRANSITION_EXIT -> {
                TripStore.clearSnooze(context)
                TrackingService.signalVehicleExit(context)
            }
        }
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED ->
                if (TripStore.isEnabled(context)) Detection.start(context)
        }
    }
}

class NotificationActionReceiver : BroadcastReceiver() {
    companion object {
        const val ACTION_PRIVATE = "de.buelow.fahrtenbuch.PRIVATE"
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_PRIVATE) return
        val id = intent.getStringExtra(MainActivity.EXTRA_TRIP_ID) ?: return
        TripStore.removePending(context, id)
        androidx.core.app.NotificationManagerCompat.from(context).cancel(TrackingService.notificationIdFor(id))
    }
}
