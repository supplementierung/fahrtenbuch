package de.buelow.fahrtenbuch

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.print.PrintAttributes
import android.print.PrintManager
import android.provider.Settings
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File

class MainActivity : Activity() {

    companion object {
        const val EXTRA_TRIP_ID = "tripId"
        private const val REQ_IMPORT = 77
    }

    private lateinit var web: WebView
    private var pageReady = false
    private var pendingOpenId: String? = null

    // Einrichtungs-Ablauf (Berechtigungen nacheinander abfragen)
    private var setupRunning = false
    private var awaitingBattery = false
    private val askedSteps = mutableSetOf<String>()

    private var printView: WebView? = null

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        TrackingService.createChannels(this)
        window.statusBarColor = Color.parseColor("#F4F2ED")
        window.navigationBarColor = Color.parseColor("#F4F2ED")

        web = WebView(this)
        web.setBackgroundColor(Color.parseColor("#F4F2ED"))
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.allowFileAccess = true
        web.addJavascriptInterface(Bridge(), "Android")
        web.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                pageReady = true
                pendingOpenId?.let { openPendingInPage(it) }
                pendingOpenId = null
            }

            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val url = request?.url ?: return false
                if (url.scheme == "file") return false
                try { startActivity(Intent(Intent.ACTION_VIEW, url)) } catch (_: Exception) { }
                return true
            }
        }
        setContentView(web)
        web.loadUrl("file:///android_asset/index.html")

        // Android vergisst die Registrierung nach Updates – bei jedem Start erneuern.
        if (TripStore.isEnabled(this)) Detection.start(this)
        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(i: Intent?) {
        val id = i?.getStringExtra(EXTRA_TRIP_ID) ?: return
        i.removeExtra(EXTRA_TRIP_ID)
        if (pageReady) openPendingInPage(id) else pendingOpenId = id
    }

    private fun openPendingInPage(id: String) {
        web.evaluateJavascript("window.openPending && window.openPending(${JSONObject.quote(id)})", null)
    }

    override fun onResume() {
        super.onResume()
        if (setupRunning && awaitingBattery) {
            awaitingBattery = false
            nextSetupStep()
        }
        if (pageReady) web.evaluateJavascript("window.refreshNative && window.refreshNative()", null)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        web.evaluateJavascript("window.onBack ? window.onBack() : false") { r ->
            if (r != "true") finish()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_IMPORT || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        val text = try {
            contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() } ?: ""
        } catch (_: Exception) { "" }
        web.evaluateJavascript("window.onImport && window.onImport(${JSONObject.quote(text)})", null)
    }

    @Suppress("DEPRECATION")
    private fun geocode(address: String): DoubleArray? {
        if (address.isBlank() || !android.location.Geocoder.isPresent()) return null
        return try {
            val a = android.location.Geocoder(this, java.util.Locale.GERMANY).getFromLocationName(address, 1)?.firstOrNull()
            if (a != null) doubleArrayOf(a.latitude, a.longitude) else null
        } catch (_: Exception) { null }
    }

    // ── Berechtigungen / Einrichtung ───────────────────────────────────────

    private fun has(p: String) = checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    private fun batteryIgnored(): Boolean =
        (getSystemService(Context.POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(packageName)

    fun startSetup() {
        runOnUiThread {
            setupRunning = true
            askedSteps.clear()
            nextSetupStep()
        }
    }

    private fun ask(step: String, perms: Array<String>, code: Int): Boolean {
        if (step in askedSteps) return false
        askedSteps += step
        requestPermissions(perms, code)
        return true
    }

    private fun nextSetupStep() {
        if (!has(Manifest.permission.ACCESS_FINE_LOCATION) &&
            ask("loc", arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION), 1)) return
        if (Build.VERSION.SDK_INT >= 29 && !has(Manifest.permission.ACTIVITY_RECOGNITION) &&
            ask("act", arrayOf(Manifest.permission.ACTIVITY_RECOGNITION), 2)) return
        if (Build.VERSION.SDK_INT >= 31 && !has(Manifest.permission.BLUETOOTH_CONNECT) &&
            ask("bt", arrayOf(Manifest.permission.BLUETOOTH_CONNECT), 5)) return
        if (Build.VERSION.SDK_INT >= 33 && !has(Manifest.permission.POST_NOTIFICATIONS) &&
            ask("notif", arrayOf(Manifest.permission.POST_NOTIFICATIONS), 3)) return
        if (Build.VERSION.SDK_INT >= 29 && has(Manifest.permission.ACCESS_FINE_LOCATION) &&
            !has(Manifest.permission.ACCESS_BACKGROUND_LOCATION) &&
            ask("bg", arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION), 4)) return
        if (!batteryIgnored() && "battery" !in askedSteps) {
            askedSteps += "battery"
            try {
                @SuppressLint("BatteryLife")
                val i = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
                awaitingBattery = true
                startActivity(i)
                return
            } catch (_: Exception) {
                awaitingBattery = false
            }
        }
        finishSetup()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (setupRunning) nextSetupStep()
    }

    private fun finishSetup() {
        setupRunning = false
        val ok = has(Manifest.permission.ACCESS_FINE_LOCATION) &&
            (Build.VERSION.SDK_INT < 29 || has(Manifest.permission.ACTIVITY_RECOGNITION))
        if (ok) {
            TripStore.setEnabled(this, true)
            Detection.start(this)
        }
        web.evaluateJavascript("window.refreshNative && window.refreshNative(true)", null)
    }

    private fun statusJson(): String {
        val o = JSONObject()
        o.put("detection", TripStore.isEnabled(this))
        o.put("tracking", TrackingService.isRunning)
        o.put("meters", TrackingService.currentMeters)
        o.put("since", TrackingService.trackingSince)
        o.put("asking", TrackingService.askingSince)
        o.put("confirmed", TrackingService.confirmed)
        o.put("mode", TripStore.triggerMode(this))
        o.put("carName", TripStore.carName(this))
        o.put("carAddress", TripStore.carAddress(this))
        o.put("carConnected", TripStore.isCarConnected(this))
        o.put("paused", TrackingService.pausedSince)
        o.put("stops", TrackingService.stopCount)
        o.put("version", try { packageManager.getPackageInfo(packageName, 0).versionName } catch (_: Exception) { "?" })
        o.put("autoEndMin", TripStore.autoEndMinutes(this))
        val p = JSONObject()
        p.put("location", has(Manifest.permission.ACCESS_FINE_LOCATION))
        p.put("background", Build.VERSION.SDK_INT < 29 || has(Manifest.permission.ACCESS_BACKGROUND_LOCATION))
        p.put("activity", Build.VERSION.SDK_INT < 29 || has(Manifest.permission.ACTIVITY_RECOGNITION))
        p.put("notifications", Build.VERSION.SDK_INT < 33 || has(Manifest.permission.POST_NOTIFICATIONS))
        p.put("battery", batteryIgnored())
        p.put("bluetooth", Build.VERSION.SDK_INT < 31 || has(Manifest.permission.BLUETOOTH_CONNECT))
        o.put("perms", p)
        return o.toString()
    }

    // ── Brücke zur Oberfläche (index.html) ────────────────────────────────

    inner class Bridge {
        private val dataFile get() = File(filesDir, "fahrtenbuch.json")

        @JavascriptInterface
        fun load(): String = synchronized(this) {
            try { if (dataFile.exists()) dataFile.readText() else "" } catch (_: Exception) { "" }
        }

        @JavascriptInterface
        fun save(json: String): Boolean = synchronized(this) {
            try {
                val tmp = File(filesDir, "fahrtenbuch.tmp")
                tmp.writeText(json)
                if (dataFile.exists()) dataFile.copyTo(File(filesDir, "fahrtenbuch.bak"), overwrite = true)
                tmp.renameTo(dataFile)
            } catch (_: Exception) { false }
        }

        @JavascriptInterface
        fun pending(): String = TripStore.pending(this@MainActivity).toString()

        @JavascriptInterface
        fun removePending(id: String) {
            TripStore.removePending(this@MainActivity, id)
            NotificationManagerCompat.from(this@MainActivity).cancel(TrackingService.notificationIdFor(id))
        }

        @JavascriptInterface
        fun status(): String = statusJson()

        @JavascriptInterface
        fun setup() = startSetup()

        @JavascriptInterface
        fun disableDetection() {
            TripStore.setEnabled(this@MainActivity, false)
            Detection.stop(this@MainActivity)
        }

        @JavascriptInterface
        fun startTrip() {
            TripStore.clearSnooze(this@MainActivity)
            runOnUiThread { TrackingService.start(this@MainActivity) }
        }

        @JavascriptInterface
        fun stopTrip() {
            runOnUiThread { TrackingService.stopNow(this@MainActivity) }
        }

        /** Zuletzt verbundene + gekoppelte Bluetooth-Geräte, zum Auswählen des Auto-Geräts. */
        @SuppressLint("MissingPermission")
        @JavascriptInterface
        fun btDevices(): String {
            val out = org.json.JSONArray()
            val seen = mutableSetOf<String>()
            val recent = TripStore.recentDevices(this@MainActivity)
            for (i in 0 until recent.length()) {
                val o = recent.getJSONObject(i)
                if (seen.add(o.optString("address"))) out.put(o.put("recent", true))
            }
            if (Build.VERSION.SDK_INT < 31 || has(Manifest.permission.BLUETOOTH_CONNECT)) {
                try {
                    val bm = getSystemService(Context.BLUETOOTH_SERVICE) as android.bluetooth.BluetoothManager
                    bm.adapter?.bondedDevices?.forEach { d ->
                        if (seen.add(d.address)) out.put(JSONObject().put("address", d.address).put("name", d.name ?: d.address).put("recent", false))
                    }
                } catch (_: Exception) { }
            }
            return out.toString()
        }

        @JavascriptInterface
        fun setCarDevice(address: String, name: String) = TripStore.setCarDevice(this@MainActivity, address, name)

        @JavascriptInterface
        fun setTriggerMode(mode: String) = TripStore.setTriggerMode(this@MainActivity, mode)

        @JavascriptInterface
        fun confirmTrip() {
            runOnUiThread { TrackingService.confirmNow(this@MainActivity) }
        }

        @JavascriptInterface
        fun pauseTrip() {
            runOnUiThread { TrackingService.pauseNow(this@MainActivity) }
        }

        @JavascriptInterface
        fun discardTrip() {
            TripStore.snoozeUntilExit(this@MainActivity)
            runOnUiThread { TrackingService.discardNow(this@MainActivity) }
        }

        @JavascriptInterface
        fun continueTrip() {
            runOnUiThread { TrackingService.continueNow(this@MainActivity) }
        }

        @JavascriptInterface
        fun setAutoEnd(min: Int) = TripStore.setAutoEndMinutes(this@MainActivity, min)

        @JavascriptInterface
        fun mergePending(idsJson: String): String {
            val arr = org.json.JSONArray(idsJson)
            val ids = (0 until arr.length()).map { arr.getString(it) }.toSet()
            val id = TripStore.mergePending(this@MainActivity, ids) ?: return ""
            ids.forEach { NotificationManagerCompat.from(this@MainActivity).cancel(TrackingService.notificationIdFor(it)) }
            return id
        }

        /**
         * Direkte Strecke vom Ziel einer Fahrt nach Hause berechnen (asynchron).
         * Ergebnis kommt über window.onRoute(reqId, json) zurück.
         */
        @JavascriptInterface
        fun routeHome(reqId: String, fromAddress: String, fromLat: Double, fromLng: Double, homeAddress: String) {
            Thread {
                val out = JSONObject()
                try {
                    val from = if (!fromLat.isNaN() && fromLat != 0.0) doubleArrayOf(fromLat, fromLng)
                               else geocode(fromAddress) ?: throw Exception("Zieladresse der Fahrt nicht gefunden")
                    val home = geocode(homeAddress) ?: throw Exception("Wohnadresse nicht gefunden")
                    val url = java.net.URL(
                        "https://router.project-osrm.org/route/v1/driving/" +
                            "${from[1]},${from[0]};${home[1]},${home[0]}?overview=false"
                    )
                    val con = url.openConnection() as java.net.HttpURLConnection
                    con.connectTimeout = 10_000
                    con.readTimeout = 15_000
                    con.setRequestProperty("User-Agent", "Fahrtenbuch-App/1.0 (privat)")
                    val body = con.inputStream.bufferedReader().use { it.readText() }
                    val route = JSONObject(body).getJSONArray("routes").getJSONObject(0)
                    out.put("ok", true)
                        .put("km", route.getDouble("distance") / 1000.0)
                        .put("minutes", route.getDouble("duration") / 60.0)
                } catch (e: Exception) {
                    out.put("ok", false).put("error", e.message ?: "Keine Verbindung")
                }
                runOnUiThread {
                    web.evaluateJavascript(
                        "window.onRoute && window.onRoute(${JSONObject.quote(reqId)}, ${JSONObject.quote(out.toString())})", null
                    )
                }
            }.start()
        }

        @JavascriptInterface
        fun importBackup() {
            runOnUiThread {
                val i = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
                try { startActivityForResult(i, REQ_IMPORT) } catch (_: Exception) { }
            }
        }

        @JavascriptInterface
        fun openAppSettings() {
            runOnUiThread {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
            }
        }

        @JavascriptInterface
        fun share(filename: String, mime: String, content: String) {
            try {
                val dir = File(cacheDir, "export").apply { mkdirs() }
                val safe = filename.replace(Regex("[^A-Za-z0-9._-]"), "_")
                val f = File(dir, safe)
                f.writeText(content)
                val uri = FileProvider.getUriForFile(this@MainActivity, "$packageName.files", f)
                val send = Intent(Intent.ACTION_SEND)
                    .setType(mime)
                    .putExtra(Intent.EXTRA_STREAM, uri)
                    .putExtra(Intent.EXTRA_SUBJECT, safe)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                runOnUiThread { startActivity(Intent.createChooser(send, safe)) }
            } catch (_: Exception) { }
        }

        /** Bericht als PDF: Android-Druckdialog → „Als PDF speichern". */
        @JavascriptInterface
        fun print(html: String, title: String) {
            runOnUiThread {
                val w = WebView(this@MainActivity)
                printView = w
                var done = false
                w.webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView, url: String?) {
                        if (done) return
                        done = true
                        val pm = getSystemService(Context.PRINT_SERVICE) as PrintManager
                        val attrs = PrintAttributes.Builder()
                            .setMediaSize(PrintAttributes.MediaSize.ISO_A4.asLandscape())
                            .build()
                        pm.print(title, view.createPrintDocumentAdapter(title), attrs)
                    }
                }
                w.loadDataWithBaseURL(null, html, "text/html", "UTF-8", null)
            }
        }
    }
}
