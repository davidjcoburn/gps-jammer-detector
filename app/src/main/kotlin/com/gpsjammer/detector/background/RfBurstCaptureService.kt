package com.gpsjammer.detector.background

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
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.gpsjammer.detector.MainActivity
import com.gpsjammer.detector.data.IncidentDiagnosis
import com.gpsjammer.detector.data.IncidentStore
import com.gpsjammer.detector.data.RfIncident
import com.gpsjammer.detector.gnss.GnssJammingMonitor
import com.gpsjammer.detector.gnss.ThreatLevel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.max
import kotlin.math.min

class RfBurstCaptureService : Service() {

  companion object {
    const val EXTRA_TRIGGER_SOURCE = "trigger_source"
    private const val CHANNEL_BURST = "rf_burst_status"
    private const val CHANNEL_ALERTS = "rf_jammer_alerts"
    private const val NOTIF_ID_BURST = 4101
    private const val NOTIF_ID_ALERT_BASE = 4200
    private const val BURST_DURATION_MS = 25_000L
    private const val COOLDOWN_MS = 45_000L

    @Volatile
    private var lastTriggerTimeMs = 0L

    fun trigger(context: Context, triggerSource: String, force: Boolean = false) {
      val now = System.currentTimeMillis()
      if (!force && (now - lastTriggerTimeMs) < COOLDOWN_MS) return
      lastTriggerTimeMs = now

      val intent = Intent(context, RfBurstCaptureService::class.java).apply {
        putExtra(EXTRA_TRIGGER_SOURCE, triggerSource)
      }
      runCatching {
        ContextCompat.startForegroundService(context, intent)
      }
    }
  }

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
  private var captureJob: Job? = null
  private var monitor: GnssJammingMonitor? = null

  override fun onBind(intent: Intent?): IBinder? = null

  override fun onCreate() {
    super.onCreate()
    IncidentStore.init(this)
    createNotificationChannels()
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    val triggerSource = intent?.getStringExtra(EXTRA_TRIGGER_SOURCE) ?: "Background Trigger"

    if (captureJob?.isActive == true) {
      return START_NOT_STICKY
    }

    val hasFine = ContextCompat.checkSelfPermission(
      this,
      Manifest.permission.ACCESS_FINE_LOCATION
    ) == PackageManager.PERMISSION_GRANTED
    if (!hasFine) {
      stopSelf()
      return START_NOT_STICKY
    }

    val notification = buildOngoingNotification(triggerSource)
    val started = runCatching {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        startForeground(
          NOTIF_ID_BURST,
          notification,
          ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
        )
      } else {
        startForeground(NOTIF_ID_BURST, notification)
      }
    }.isSuccess

    if (!started) {
      stopSelf()
      return START_NOT_STICKY
    }

    IncidentStore.updateWatchdogStatus {
      it.copy(
        burstRunning = true,
        lastTriggerReason = triggerSource,
        lastTriggerMs = System.currentTimeMillis()
      )
    }

    runBurstCapture(triggerSource)
    return START_NOT_STICKY
  }

  private fun runBurstCapture(triggerSource: String) {
    val localMonitor = GnssJammingMonitor(this, recordIncidentsFromCaptures = false)
    monitor = localMonitor
    localMonitor.start()

    var peakScore = 0
    var peakJammingScore = 0
    var peakSpoofingScore = 0
    var minAgcDb: Double? = null
    var worstAgcDropDb: Double? = null
    var minCn0DbHz: Double? = null
    var sawSpoofing = false
    var lastSpoofReason: String? = null
    var lastAnomalyReason: String? = null
    var maxSatMeasurements = 0
    var bestLat: Double? = null
    var bestLon: Double? = null
    var bestProvider: String? = null
    var captureStartedForBurst = false

    val collectorJob = scope.launch {
      localMonitor.state.collect { st ->
        if (st.interferenceScore > peakScore) peakScore = st.interferenceScore
        if (st.jammingScore > peakJammingScore) peakJammingScore = st.jammingScore
        if (st.spoofingScore > peakSpoofingScore) peakSpoofingScore = st.spoofingScore
        if (st.threatLevel == ThreatLevel.POSSIBLE_SPOOFING) {
          sawSpoofing = true
          lastSpoofReason = st.reasons.firstOrNull()
        }
        if (st.threatLevel != ThreatLevel.CLEAR && st.threatLevel != ThreatLevel.WAITING) {
          st.reasons.firstOrNull()?.let { lastAnomalyReason = it }
        }
        if (st.interferenceScore >= 25 && !st.isRecordingCapture && !captureStartedForBurst) {
          captureStartedForBurst = localMonitor.startManualCapture(triggerSource)
        }
        if (st.measurementCount > maxSatMeasurements) maxSatMeasurements = st.measurementCount

        val epochMinAgc = st.bands.mapNotNull { it.agcDb }.minOrNull() ?: st.primaryAgcDb
        epochMinAgc?.let { agc ->
          minAgcDb = if (minAgcDb == null) agc else min(minAgcDb!!, agc)
        }
        st.bands.mapNotNull { it.agcDeltaDb }.minOrNull()?.let { delta ->
          worstAgcDropDb = if (worstAgcDropDb == null) delta else min(worstAgcDropDb!!, delta)
        }
        st.avgCn0DbHz?.let { cn0 ->
          minCn0DbHz = if (minCn0DbHz == null) cn0 else min(minCn0DbHz!!, cn0)
        }
        if (st.currentLat != null && st.currentLon != null) {
          bestLat = st.currentLat
          bestLon = st.currentLon
          bestProvider = st.locationProvider
        }
      }
    }

    captureJob = scope.launch {
      delay(BURST_DURATION_MS)
      collectorJob.cancel()
      localMonitor.stop()
      val captureFileName = localMonitor.state.value.lastCaptureFileName
      monitor = null

      val diagnosis = classifyIncident(
        peakJammingScore = peakJammingScore,
        peakSpoofingScore = peakSpoofingScore,
        worstAgcDropDb = worstAgcDropDb,
        minCn0DbHz = minCn0DbHz,
        maxSatMeasurements = maxSatMeasurements,
        sawSpoofing = sawSpoofing
      )

      val isBenignPassiveStall = triggerSource.startsWith("Passive GPS Stall") &&
        diagnosis == IncidentDiagnosis.CLEAR
      if (!isBenignPassiveStall) {
        val summary = buildSummary(
          diagnosis = diagnosis,
          peakJammingScore = peakJammingScore,
          peakSpoofingScore = peakSpoofingScore,
          agcDropDb = worstAgcDropDb,
          minCn0DbHz = minCn0DbHz,
          maxMeas = maxSatMeasurements,
          spoofReason = lastSpoofReason,
          anomalyReason = lastAnomalyReason
        )
        val now = System.currentTimeMillis()
        val incident = RfIncident(
          id = now,
          timestampMs = now,
          triggerSource = triggerSource,
          diagnosis = diagnosis,
          peakScore = max(peakScore, max(peakJammingScore, peakSpoofingScore)),
          spoofingScore = peakSpoofingScore,
          minAgcDb = minAgcDb,
          agcDropDb = worstAgcDropDb,
          minCn0DbHz = minCn0DbHz,
          latitude = bestLat,
          longitude = bestLon,
          locationProvider = bestProvider,
          summary = summary,
          captureFileName = captureFileName
        )
        IncidentStore.addIncident(this@RfBurstCaptureService, incident)
        postResultNotification(incident)
      }

      IncidentStore.updateWatchdogStatus { it.copy(burstRunning = false) }
      stopForeground(STOP_FOREGROUND_REMOVE)
      stopSelf()
    }
  }

  private fun classifyIncident(
    peakJammingScore: Int,
    peakSpoofingScore: Int,
    worstAgcDropDb: Double?,
    minCn0DbHz: Double?,
    maxSatMeasurements: Int,
    sawSpoofing: Boolean
  ): IncidentDiagnosis {
    if (sawSpoofing) return IncidentDiagnosis.POSSIBLE_SPOOFING
    if (peakJammingScore >= 55 || (worstAgcDropDb != null && worstAgcDropDb <= -5.5)) {
      return IncidentDiagnosis.LIKELY_JAMMING
    }
    if (max(peakJammingScore, peakSpoofingScore) >= 25 || (worstAgcDropDb != null && worstAgcDropDb <= -3.0)) {
      return IncidentDiagnosis.ELEVATED_NOISE
    }
    // If C/N0 is very weak or satellites disappeared, yet AGC did NOT drop -> physical obstruction / tunnel
    if (maxSatMeasurements <= 3 || (minCn0DbHz != null && minCn0DbHz < 20.0)) {
      return IncidentDiagnosis.OBSTRUCTION_OR_TUNNEL
    }
    return IncidentDiagnosis.CLEAR
  }

  private fun buildSummary(
    diagnosis: IncidentDiagnosis,
    peakJammingScore: Int,
    peakSpoofingScore: Int,
    agcDropDb: Double?,
    minCn0DbHz: Double?,
    maxMeas: Int,
    spoofReason: String?,
    anomalyReason: String?
  ): String {
    val agcPart = agcDropDb?.let { "AGC ${"%+.1f".format(it)} dB" } ?: "AGC normal"
    val cn0Part = minCn0DbHz?.let { "min C/N0 ${"%.1f".format(it)} dB-Hz" } ?: "$maxMeas raw meas"
    return when (diagnosis) {
      IncidentDiagnosis.LIKELY_JAMMING ->
        anomalyReason?.let { "$it ($agcPart, $cn0Part)" } ?: "RF interference detected ($agcPart, $cn0Part)"
      IncidentDiagnosis.ELEVATED_NOISE -> {
        if (peakSpoofingScore > peakJammingScore) {
          anomalyReason?.let { "$it ($agcPart, $cn0Part)" } ?: "Position/clock anomaly ($agcPart, $cn0Part)"
        } else {
          anomalyReason?.let { "$it ($agcPart, $cn0Part)" } ?: "Elevated RF noise floor ($agcPart, $cn0Part)"
        }
      }
      IncidentDiagnosis.OBSTRUCTION_OR_TUNNEL -> "Weak sky view / tunnel — no RF jammer ($agcPart, $cn0Part)"
      IncidentDiagnosis.POSSIBLE_SPOOFING -> spoofReason ?: "Spoofing anomaly detected ($agcPart, $cn0Part)"
      IncidentDiagnosis.CLEAR -> "RF spectrum clear ($agcPart, $cn0Part)"
    }
  }

  private fun buildOngoingNotification(triggerSource: String): Notification {
    val openIntent = PendingIntent.getActivity(
      this,
      0,
      Intent(this, MainActivity::class.java),
      PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )
    return NotificationCompat.Builder(this, CHANNEL_BURST)
      .setSmallIcon(android.R.drawable.ic_menu_compass)
      .setContentTitle("Analyzing GPS RF Spectrum (25s)")
      .setContentText("Triggered by: $triggerSource")
      .setOngoing(true)
      .setSilent(true)
      .setContentIntent(openIntent)
      .build()
  }

  private fun postResultNotification(incident: RfIncident) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      val granted = ContextCompat.checkSelfPermission(
        this,
        Manifest.permission.POST_NOTIFICATIONS
      ) == PackageManager.PERMISSION_GRANTED
      if (!granted) return
    }

    val openIntent = PendingIntent.getActivity(
      this,
      1,
      Intent(this, MainActivity::class.java),
      PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    val title = when (incident.diagnosis) {
      IncidentDiagnosis.LIKELY_JAMMING -> "GPS Jamming Likely (Score ${incident.peakScore}/100)"
      IncidentDiagnosis.ELEVATED_NOISE -> if (incident.spoofingScore >= 25 && incident.spoofingScore >= incident.peakScore) {
        "GPS Anomaly Notice (Score ${incident.peakScore}/100)"
      } else {
        "Elevated GPS RF Noise (Score ${incident.peakScore}/100)"
      }
      IncidentDiagnosis.OBSTRUCTION_OR_TUNNEL -> "GPS Lost: Tunnel / Obstruction"
      IncidentDiagnosis.POSSIBLE_SPOOFING -> "GPS Spoofing Anomaly Detected"
      IncidentDiagnosis.CLEAR -> "GPS RF Check: Clear"
    }

    val locLine = if (incident.latitude != null && incident.longitude != null) {
      " @ ${"%.4f".format(incident.latitude)}, ${"%.4f".format(incident.longitude)}"
    } else {
      ""
    }

    val notification = NotificationCompat.Builder(this, CHANNEL_ALERTS)
      .setSmallIcon(android.R.drawable.ic_dialog_alert)
      .setContentTitle(title)
      .setContentText("${incident.summary}$locLine")
      .setStyle(NotificationCompat.BigTextStyle().bigText("${incident.triggerSource}: ${incident.summary}$locLine"))
      .setPriority(
        if (incident.diagnosis == IncidentDiagnosis.LIKELY_JAMMING ||
          incident.diagnosis == IncidentDiagnosis.POSSIBLE_SPOOFING
        ) {
          NotificationCompat.PRIORITY_HIGH
        } else {
          NotificationCompat.PRIORITY_DEFAULT
        }
      )
      .setAutoCancel(true)
      .setContentIntent(openIntent)
      .build()

    NotificationManagerCompat.from(this)
      .notify(NOTIF_ID_ALERT_BASE + (incident.id % 100).toInt(), notification)
  }

  private fun createNotificationChannels() {
    val nm = getSystemService(NotificationManager::class.java)
    nm.createNotificationChannel(
      NotificationChannel(
        CHANNEL_BURST,
        "Background RF Burst Scan",
        NotificationManager.IMPORTANCE_LOW
      ).apply {
        description = "Short 25-second notification while analyzing a GPS dropout"
      }
    )
    nm.createNotificationChannel(
      NotificationChannel(
        CHANNEL_ALERTS,
        "GPS Jammer Alerts",
        NotificationManager.IMPORTANCE_HIGH
      ).apply {
        description = "Alerts when GPS jamming, spoofing, or dropout diagnosis completes"
      }
    )
  }

  override fun onDestroy() {
    captureJob?.cancel()
    monitor?.stop()
    IncidentStore.updateWatchdogStatus { it.copy(burstRunning = false) }
    scope.cancel()
    super.onDestroy()
  }
}
