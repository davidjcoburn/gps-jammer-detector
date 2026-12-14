package com.gpsjammer.detector.background

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.content.ContextCompat
import com.gpsjammer.detector.data.IncidentStore

class MapsWatchdogListenerService : NotificationListenerService() {

  companion object {
    private val NAV_PACKAGES = setOf(
      "com.google.android.apps.maps",
      "com.google.android.projection.gearhead",
      "com.waze"
    )

    private val GPS_LOST_KEYWORDS = listOf(
      "gps signal lost",
      "searching for gps",
      "no gps",
      "lost gps",
      "weak gps",
      "gps unavailable"
    )

    private const val STALL_THRESHOLD_MS = 25_000L
    private const val CHECK_INTERVAL_MS = 5_000L
    private const val FIXES_TO_ARM = 3
  }

  private val handler = Handler(Looper.getMainLooper())
  private var locationManager: LocationManager? = null
  private var passiveArmed = false
  private var lastPassiveGpsFixMs = 0L
  private var consecutiveGpsFixes = 0
  private var sawGpsFixSinceNavStart = false

  private val passiveLocationListener = object : LocationListener {
    override fun onLocationChanged(location: Location) {
      if (location.provider == LocationManager.GPS_PROVIDER) {
        lastPassiveGpsFixMs = System.currentTimeMillis()
        consecutiveGpsFixes++
        if (consecutiveGpsFixes >= FIXES_TO_ARM) {
          sawGpsFixSinceNavStart = true
        }
      }
    }

    @Deprecated("Deprecated in Java")
    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
  }

  private val stallCheckRunnable = object : Runnable {
    override fun run() {
      if (!passiveArmed) return
      val now = System.currentTimeMillis()
      if (sawGpsFixSinceNavStart && (now - lastPassiveGpsFixMs) >= STALL_THRESHOLD_MS) {
        // Require sustained GPS recovery (FIXES_TO_ARM fixes) before re-arming
        sawGpsFixSinceNavStart = false
        consecutiveGpsFixes = 0
        RfBurstCaptureService.trigger(
          context = this@MapsWatchdogListenerService,
          triggerSource = "Passive GPS Stall (Nav Active)"
        )
      }
      handler.postDelayed(this, CHECK_INTERVAL_MS)
    }
  }

  override fun onCreate() {
    super.onCreate()
    IncidentStore.init(this)
    locationManager = getSystemService(Context.LOCATION_SERVICE) as LocationManager
  }

  override fun onListenerConnected() {
    super.onListenerConnected()
    IncidentStore.updateWatchdogStatus { it.copy(listenerConnected = true) }
    refreshNavigationState()
  }

  override fun onListenerDisconnected() {
    super.onListenerDisconnected()
    disarmPassiveWatchdog()
    IncidentStore.updateWatchdogStatus {
      it.copy(
        listenerConnected = false,
        mapsNavActive = false,
        passiveGpsArmed = false
      )
    }
  }

  override fun onNotificationPosted(sbn: StatusBarNotification?) {
    if (sbn == null) return
    val pkg = sbn.packageName ?: return
    if (pkg !in NAV_PACKAGES) return

    val combinedText = extractNotificationText(sbn.notification).lowercase()

    // Trigger A: Explicit "GPS signal lost" / "Searching for GPS" text in notification
    if (GPS_LOST_KEYWORDS.any { combinedText.contains(it) }) {
      val appLabel = when (pkg) {
        "com.google.android.apps.maps" -> "Google Maps"
        "com.google.android.projection.gearhead" -> "Android Auto"
        "com.waze" -> "Waze"
        else -> "Navigation"
      }
      RfBurstCaptureService.trigger(
        context = this,
        triggerSource = "$appLabel GPS Lost Alert"
      )
    }

    // Trigger B: Arm zero-power passive GPS stall watchdog while navigation is ongoing
    refreshNavigationState()
  }

  override fun onNotificationRemoved(sbn: StatusBarNotification?) {
    if (sbn == null) return
    if (sbn.packageName !in NAV_PACKAGES) return
    refreshNavigationState()
  }

  private fun refreshNavigationState() {
    val active = runCatching { activeNotifications }.getOrNull().orEmpty()
    val navOngoing = active.any { sbn ->
      sbn.packageName in NAV_PACKAGES && sbn.isOngoing
    }

    if (navOngoing) {
      armPassiveWatchdog()
    } else {
      disarmPassiveWatchdog()
    }

    IncidentStore.updateWatchdogStatus {
      it.copy(
        mapsNavActive = navOngoing,
        passiveGpsArmed = passiveArmed
      )
    }
  }

  @SuppressLint("MissingPermission")
  private fun armPassiveWatchdog() {
    if (passiveArmed) return
    val hasFine = ContextCompat.checkSelfPermission(
      this,
      Manifest.permission.ACCESS_FINE_LOCATION
    ) == PackageManager.PERMISSION_GRANTED
    if (!hasFine) return

    val lm = locationManager ?: return
    val registered = runCatching {
      lm.requestLocationUpdates(
        LocationManager.PASSIVE_PROVIDER,
        1000L,
        0f,
        passiveLocationListener,
        Looper.getMainLooper()
      )
      true
    }.getOrDefault(false)

    if (registered) {
      passiveArmed = true
      consecutiveGpsFixes = 0
      sawGpsFixSinceNavStart = false
      lastPassiveGpsFixMs = System.currentTimeMillis()
      handler.removeCallbacks(stallCheckRunnable)
      handler.postDelayed(stallCheckRunnable, CHECK_INTERVAL_MS)
    }
  }

  private fun disarmPassiveWatchdog() {
    if (!passiveArmed) return
    passiveArmed = false
    consecutiveGpsFixes = 0
    sawGpsFixSinceNavStart = false
    handler.removeCallbacks(stallCheckRunnable)
    runCatching {
      locationManager?.removeUpdates(passiveLocationListener)
    }
  }

  private fun extractNotificationText(notification: Notification?): String {
    val extras = notification?.extras ?: return ""
    val parts = listOfNotNull(
      extras.getCharSequence(Notification.EXTRA_TITLE)?.toString(),
      extras.getCharSequence(Notification.EXTRA_TEXT)?.toString(),
      extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString(),
      extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString(),
      extras.getCharSequence(Notification.EXTRA_INFO_TEXT)?.toString()
    )
    return parts.joinToString(" ")
  }

  override fun onDestroy() {
    disarmPassiveWatchdog()
    super.onDestroy()
  }
}
