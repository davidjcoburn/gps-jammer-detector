package com.gpsjammer.detector.ui.main

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.core.content.FileProvider
import com.gpsjammer.detector.data.IncidentDiagnosis
import com.gpsjammer.detector.data.RfIncident
import com.gpsjammer.detector.data.SignalCaptureRecorder
import com.gpsjammer.detector.data.WatchdogStatus
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation3.runtime.NavKey
import com.gpsjammer.detector.gnss.BandMetric
import com.gpsjammer.detector.gnss.GnssTelemetryState
import com.gpsjammer.detector.gnss.HistoryPoint
import com.gpsjammer.detector.gnss.HotspotEstimate
import com.gpsjammer.detector.gnss.ThreatLevel
import kotlin.math.roundToInt

private val BgDark = Color(0xFF0D1117)
private val CardDark = Color(0xFF161B22)
private val BorderDark = Color(0xFF30363D)
private val TextPrimary = Color(0xFFF0F6FC)
private val TextSecondary = Color(0xFF8B949E)
private val AccentCyan = Color(0xFF58A6FF)
private val AccentGreen = Color(0xFF3FB950)
private val AccentAmber = Color(0xFFD29922)
private val AccentRed = Color(0xFFF85149)
private val AccentPurple = Color(0xFFBC8CFF)

private enum class HelpTopic(
  val title: String,
  val summary: String,
  val terms: List<Pair<String, String>>
) {
  RF_STATUS(
    title = "RF Status & Jam/Spoof Scores",
    summary = "Separates RF Jamming (AGC drop + C/N0 loss) from GNSS Spoofing (normal/high C/N0 with geometry, location, or clock anomalies).",
    terms = listOf(
      "RF" to "Radio Frequency — the electromagnetic signals arriving at your phone's GPS antenna.",
      "GNSS" to "Global Navigation Satellite System — includes GPS (US), Galileo (EU), GLONASS (RU), and BeiDou (CN).",
      "CLEAR (0–24)" to "AGC, C/N0, clock, and GPS/Network fix are all within normal baseline range.",
      "ELEVATED NOISE (25–54)" to "Moderate RF noise floor rise (AGC down ≥ 3 dB) or minor spoofing/signal anomaly.",
      "LIKELY JAMMING (Jam ≥ 55)" to "Sharp AGC drop (≥ 6 dB below baseline) paired with broad C/N0 loss across satellites.",
      "ANOMALY / SPOOFING (Spoof ≥ 45)" to "Triggered by GPS vs. Network location divergence (>150 m), low-elevation satellites matching zenith C/N0, uniformly high C/N0 (mean >42, σ<1.8), GNSS clock discontinuities/drift (>5000 ns/s), or GNSS time offset (>60 s).",
      "Lock Baseline" to "Freezes your current clean outdoor AGC and C/N0 readings as the reference point.",
      "Record 30s" to "Manually records a 30-second .jsonl raw observable capture (including a 20-epoch pre-trigger buffer) for offline or AI analysis."
    )
  ),
  SIGNAL_HISTORY(
    title = "Live Signal History",
    summary = "Plots the last 90 seconds of primary AGC (cyan) and average satellite C/N0 (green) so you can spot sudden interference spikes.",
    terms = listOf(
      "AGC (Automatic Gain Control)" to "Measured in decibels (dB). When a jammer broadcasts noise in the GPS band, the receiver lowers its gain to avoid saturation—so a sudden drop in the cyan line is the #1 sign of jamming.",
      "C/N0 (Carrier-to-Noise Density Ratio)" to "Measured in dB-Hz. Indicates how strong satellite signals are above the background noise floor. Real jamming causes both AGC and C/N0 to drop together.",
      "dB / dB-Hz" to "Decibels / Decibels per Hertz — logarithmic scales where every 3 dB change represents a 2× change in signal power."
    )
  ),
  INTERFERENCE_LOCATOR(
    title = "Interference Locator",
    summary = "Because a phone's internal GNSS antenna is omnidirectional, it cannot point to a jammer from one spot. Walking or driving logs geo-tagged samples to estimate the strongest interference zone.",
    terms = listOf(
      "GPS / Network Provider" to "Uses GPS when available, and automatically falls back to Network (Wi-Fi & cell tower) location if GPS fixes drop out during heavy jamming.",
      "± Accuracy (m)" to "Estimated horizontal position uncertainty in meters.",
      "Peak Zone" to "Weighted center of the highest interference scores recorded in your current trail.",
      "Vector (m @ °)" to "Straight-line distance in meters and compass bearing in degrees (0° = North, 90° = East, 180° = South, 270° = West) from your current position toward the Peak Zone."
    )
  ),
  RECEIVER_TELEMETRY(
    title = "Receiver Telemetry",
    summary = "Live health metrics from your Pixel's raw GNSS measurement hardware.",
    terms = listOf(
      "SATS (USED/VIS)" to "Satellites currently used in your position fix vs. total satellites visible in the sky.",
      "RAW MEAS" to "Number of raw GNSS signal measurements in the latest epoch (a single satellite can report multiple bands like L1 + L5).",
      "AVG C/N0" to "Average Carrier-to-Noise Density Ratio at the antenna (dB-Hz). Outdoors is typically 30–45 dB-Hz; indoors is often 18–30 dB-Hz.",
      "BASEBAND" to "Baseband C/N0 measured inside the digital baseband processor after RF front-end filtering."
    )
  ),
  RF_BAND_BREAKDOWN(
    title = "RF Band Breakdown",
    summary = "Separates AGC and C/N0 by radio frequency band. Comparing bands reveals whether an interferer is single-band (common cheap jammers) or broadband.",
    terms = listOf(
      "L1 (1575.4 MHz)" to "Primary civilian GPS (L1), Galileo (E1), and BeiDou (B1C) frequency. Most consumer jammers target L1.",
      "L5 (1176.5 MHz)" to "Modern higher-power safety-of-life band supported by Pixel dual-frequency receivers. Often stays cleaner when only L1 is jammed.",
      "L2 (1227.6 MHz)" to "Secondary GPS band.",
      "G1 (~1602 MHz)" to "GLONASS primary frequency band.",
      "B1I (1561.1 MHz)" to "BeiDou legacy B1I frequency band.",
      "AGC Delta (±dB)" to "Change in Automatic Gain Control relative to your baseline. Drops of −3 dB indicate elevated noise; −6 dB or more strongly indicate jamming."
    )
  ),
  BACKGROUND_WATCHDOG(
    title = "Background Watchdog (Zero-Drain)",
    summary = "Stays asleep at ~0% GPS battery until Google Maps, Android Auto, or Waze loses GPS — then wakes for a 25-second raw RF burst to diagnose jamming vs. a tunnel.",
    terms = listOf(
      "Notif Access" to "Notification Listener permission lets the app watch Google Maps / Android Auto / Waze for 'GPS signal lost' alerts and detect when active navigation starts or stops.",
      "PASSIVE_PROVIDER" to "Piggybacks on Google Maps' existing GPS fixes at zero extra battery cost. If fixes stall for >8 seconds while navigating, it automatically triggers a 25s RF burst.",
      "Bg Location" to "Android's 'Allow all the time' location permission, required to start a background GNSS measurement burst while your screen is off or Android Auto is active.",
      "Test 25s Burst" to "Runs a 25-second background capture right now so you can verify the diagnosis notification and Incident Log."
    )
  ),
  INCIDENT_LOG(
    title = "Saved Incident Log & Captures",
    summary = "Persistent history of background RF bursts, auto-triggered jamming/spoofing captures, and manual 30s recordings.",
    terms = listOf(
      "LIKELY JAMMING" to "AGC dropped sharply (≥ 5.5–6 dB) or Jam score ≥ 55.",
      "POSSIBLE SPOOFING" to "Spoof score ≥ 45 from GPS/Network divergence, flat C/N0-vs-elevation, uniform high C/N0, or clock/time anomalies.",
      "TUNNEL / OBSTRUCTION" to "Satellite signals were weak or lost, but AGC stayed normal — indicating physical blockage (tunnel, garage, buildings) rather than an RF jammer.",
      "ELEVATED NOISE" to "Moderate RF noise rise (AGC down 3–5.5 dB).",
      "Share .jsonl" to "Exports the captured raw GNSS observables (clock, per-band AGC, per-satellite C/N0 & Doppler, GnssStatus, GPS/Network fixes, and nav messages) for Python or AI deep-dive analysis.",
      "Coordinates" to "Logged from GPS if available, or Network (Wi-Fi/cell) fallback when GPS is jammed."
    )
  )
}

@Composable
fun MainScreen(
  modifier: Modifier = Modifier,
  onItemClick: (NavKey) -> Unit = {},
  viewModel: MainScreenViewModel = viewModel()
) {
  val context = LocalContext.current
  val lifecycleOwner = LocalLifecycleOwner.current
  val state by viewModel.telemetry.collectAsStateWithLifecycle()
  val watchdog by viewModel.watchdogStatus.collectAsStateWithLifecycle()
  val incidents by viewModel.incidents.collectAsStateWithLifecycle()
  var activeHelp by remember { mutableStateOf<HelpTopic?>(null) }

  var hasLocationPermission by remember {
    mutableStateOf(
      ContextCompat.checkSelfPermission(
        context,
        Manifest.permission.ACCESS_FINE_LOCATION
      ) == PackageManager.PERMISSION_GRANTED
    )
  }
  var hasBgLocationPermission by remember {
    mutableStateOf(
      ContextCompat.checkSelfPermission(
        context,
        Manifest.permission.ACCESS_BACKGROUND_LOCATION
      ) == PackageManager.PERMISSION_GRANTED
    )
  }
  var hasNotifPermission by remember {
    mutableStateOf(
      Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
        ContextCompat.checkSelfPermission(
          context,
          Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
    )
  }
  var hasNotifListenerAccess by remember {
    mutableStateOf(isNotificationListenerEnabled(context))
  }

  val permissionLauncher = rememberLauncherForActivityResult(
    contract = ActivityResultContracts.RequestMultiplePermissions()
  ) { grants ->
    val fineGranted = grants[Manifest.permission.ACCESS_FINE_LOCATION] == true
    hasLocationPermission = fineGranted || hasLocationPermission
    if (grants.containsKey(Manifest.permission.ACCESS_BACKGROUND_LOCATION)) {
      hasBgLocationPermission = grants[Manifest.permission.ACCESS_BACKGROUND_LOCATION] == true
    }
    if (grants.containsKey(Manifest.permission.POST_NOTIFICATIONS)) {
      hasNotifPermission = grants[Manifest.permission.POST_NOTIFICATIONS] == true
    }
    if (hasLocationPermission) {
      viewModel.startMonitoring()
    }
  }

  DisposableEffect(lifecycleOwner) {
    val observer = LifecycleEventObserver { _, event ->
      if (event == Lifecycle.Event.ON_RESUME) {
        hasLocationPermission = ContextCompat.checkSelfPermission(
          context,
          Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        hasBgLocationPermission = ContextCompat.checkSelfPermission(
          context,
          Manifest.permission.ACCESS_BACKGROUND_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        hasNotifPermission = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
          ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.POST_NOTIFICATIONS
          ) == PackageManager.PERMISSION_GRANTED
        hasNotifListenerAccess = isNotificationListenerEnabled(context)
      }
    }
    lifecycleOwner.lifecycle.addObserver(observer)
    onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
  }

  LaunchedEffect(hasLocationPermission) {
    if (hasLocationPermission) {
      viewModel.startMonitoring()
    }
  }

  DisposableEffect(Unit) {
    onDispose {
      viewModel.stopMonitoring()
    }
  }

  Surface(
    modifier = modifier.fillMaxSize(),
    color = BgDark,
    contentColor = TextPrimary
  ) {
    Column(
      modifier = Modifier
        .fillMaxSize()
        .safeDrawingPadding()
        .verticalScroll(rememberScrollState())
        .padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
      HeaderBar(state = state)

      if (!hasLocationPermission) {
        PermissionCard(
          onRequestPermission = {
            permissionLauncher.launch(
              arrayOf(
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION
              )
            )
          }
        )
      } else {
        ThreatStatusCard(
          state = state,
          onClick = { activeHelp = HelpTopic.RF_STATUS }
        )
        ActionRow(
          isRecording = state.isRecordingCapture,
          epochsRecorded = state.captureEpochsRecorded,
          onCalibrate = { viewModel.calibrateBaseline() },
          onRecordCapture = { viewModel.startManualCapture() },
          onResetTrail = { viewModel.resetTrail() }
        )
        BackgroundWatchdogCard(
          status = watchdog,
          hasNotifAccess = hasNotifListenerAccess,
          hasBgLocation = hasBgLocationPermission,
          hasPostNotif = hasNotifPermission,
          onOpenNotifAccess = {
            context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
          },
          onRequestBgLocation = {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
              val intent = Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", context.packageName, null)
              )
              context.startActivity(intent)
            } else {
              permissionLauncher.launch(arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION))
            }
          },
          onRequestPostNotif = {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
              permissionLauncher.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS))
            }
          },
          onTestBurst = { viewModel.triggerManualBurst() },
          onClick = { activeHelp = HelpTopic.BACKGROUND_WATCHDOG }
        )
        SparklineCard(
          history = state.history,
          onClick = { activeHelp = HelpTopic.SIGNAL_HISTORY }
        )
        HotspotLocatorCard(
          state = state,
          hotspot = state.hotspot,
          onClick = { activeHelp = HelpTopic.INTERFERENCE_LOCATOR }
        )
        TelemetryStatsCard(
          state = state,
          onClick = { activeHelp = HelpTopic.RECEIVER_TELEMETRY }
        )
        BandBreakdownCard(
          bands = state.bands,
          onClick = { activeHelp = HelpTopic.RF_BAND_BREAKDOWN }
        )
        IncidentLogCard(
          incidents = incidents,
          onShareCapture = { fileName -> shareCaptureFile(context, fileName) },
          onClear = { viewModel.clearIncidents() },
          onClick = { activeHelp = HelpTopic.INCIDENT_LOG }
        )
      }
    }

    activeHelp?.let { topic ->
      SectionHelpDialog(
        topic = topic,
        onDismiss = { activeHelp = null }
      )
    }
  }
}

@Composable
private fun HeaderBar(state: GnssTelemetryState) {
  Row(
    modifier = Modifier.fillMaxWidth(),
    horizontalArrangement = Arrangement.SpaceBetween,
    verticalAlignment = Alignment.CenterVertically
  ) {
    Column {
      Text(
        text = "GPS JAMMER DETECTOR",
        fontSize = 18.sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = 1.2.sp,
        color = TextPrimary
      )
      Text(
        text = if (state.hardwareModel.isNotBlank()) "GNSS: ${state.hardwareModel}" else "Raw GNSS RF Monitor",
        fontSize = 12.sp,
        color = TextSecondary,
        fontFamily = FontFamily.Monospace
      )
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
      Box(
        modifier = Modifier
          .size(10.dp)
          .clip(CircleShape)
          .background(if (state.isMonitoring) AccentGreen else TextSecondary)
      )
      Spacer(Modifier.width(6.dp))
      Text(
        text = if (state.isMonitoring) "LIVE" else "IDLE",
        fontSize = 12.sp,
        fontWeight = FontWeight.SemiBold,
        fontFamily = FontFamily.Monospace,
        color = if (state.isMonitoring) AccentGreen else TextSecondary
      )
    }
  }
}

@Composable
private fun PermissionCard(onRequestPermission: () -> Unit) {
  Card(
    modifier = Modifier
      .fillMaxWidth()
      .border(1.dp, BorderDark, RoundedCornerShape(12.dp)),
    colors = CardDefaults.cardColors(containerColor = CardDark),
    shape = RoundedCornerShape(12.dp)
  ) {
    Column(
      modifier = Modifier.padding(20.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
      Text(
        text = "Location Permission Required",
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.Bold,
        color = TextPrimary
      )
      Text(
        text = "Android requires Fine Location permission to read raw GNSS antenna measurements (AGC and per-satellite C/N0) and log interference hotspots.",
        style = MaterialTheme.typography.bodyMedium,
        color = TextSecondary
      )
      Button(
        onClick = onRequestPermission,
        colors = ButtonDefaults.buttonColors(containerColor = AccentCyan, contentColor = BgDark)
      ) {
        Text("Grant Fine Location Access", fontWeight = FontWeight.Bold)
      }
    }
  }
}

@Composable
private fun ThreatStatusCard(
  state: GnssTelemetryState,
  onClick: () -> Unit
) {
  val accent = when (state.threatLevel) {
    ThreatLevel.WAITING -> TextSecondary
    ThreatLevel.CLEAR -> AccentGreen
    ThreatLevel.ELEVATED -> AccentAmber
    ThreatLevel.LIKELY_JAMMING -> AccentRed
    ThreatLevel.POSSIBLE_SPOOFING -> AccentPurple
  }

  Card(
    modifier = Modifier
      .fillMaxWidth()
      .clip(RoundedCornerShape(12.dp))
      .clickable(onClick = onClick)
      .border(1.5.dp, accent.copy(alpha = 0.7f), RoundedCornerShape(12.dp)),
    colors = CardDefaults.cardColors(containerColor = accent.copy(alpha = 0.12f)),
    shape = RoundedCornerShape(12.dp)
  ) {
    Column(
      modifier = Modifier.padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
      ) {
        Column {
          Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
              text = "RF STATUS",
              fontSize = 11.sp,
              fontFamily = FontFamily.Monospace,
              color = TextSecondary
            )
            Spacer(Modifier.width(6.dp))
            HelpBadge()
          }
          Text(
            text = state.threatLevel.label,
            fontSize = 22.sp,
            fontWeight = FontWeight.ExtraBold,
            color = accent
          )
        }
        Column(horizontalAlignment = Alignment.End) {
          Text(
            text = "SCORE",
            fontSize = 11.sp,
            fontFamily = FontFamily.Monospace,
            color = TextSecondary
          )
          Text(
            text = "${state.interferenceScore}/100",
            fontSize = 24.sp,
            fontWeight = FontWeight.Bold,
            fontFamily = FontFamily.Monospace,
            color = accent
          )
          Text(
            text = "Jam ${state.jammingScore} • Spoof ${state.spoofingScore}",
            fontSize = 10.sp,
            fontFamily = FontFamily.Monospace,
            color = TextSecondary
          )
          if (state.isRecordingCapture) {
            Text(
              text = "● REC (${state.captureEpochsRecorded} ep)",
              fontSize = 10.sp,
              fontWeight = FontWeight.Bold,
              fontFamily = FontFamily.Monospace,
              color = AccentRed
            )
          }
        }
      }

      if (state.reasons.isNotEmpty()) {
        HorizontalDivider(color = accent.copy(alpha = 0.25f))
        state.reasons.forEach { reason ->
          Text(
            text = "• $reason",
            fontSize = 13.sp,
            color = TextPrimary
          )
        }
      } else {
        Text(
          text = "Waiting for raw GNSS measurement epoch (move near a window or outdoors for faster satellite lock).",
          fontSize = 12.sp,
          color = TextSecondary
        )
      }
    }
  }
}

@Composable
private fun ActionRow(
  isRecording: Boolean,
  epochsRecorded: Int,
  onCalibrate: () -> Unit,
  onRecordCapture: () -> Unit,
  onResetTrail: () -> Unit
) {
  Row(
    modifier = Modifier.fillMaxWidth(),
    horizontalArrangement = Arrangement.spacedBy(8.dp)
  ) {
    Button(
      onClick = onCalibrate,
      modifier = Modifier.weight(1f),
      colors = ButtonDefaults.buttonColors(containerColor = AccentCyan, contentColor = BgDark),
      shape = RoundedCornerShape(10.dp)
    ) {
      Text("Lock Baseline", fontWeight = FontWeight.Bold, fontSize = 12.sp)
    }
    OutlinedButton(
      onClick = onRecordCapture,
      enabled = !isRecording,
      modifier = Modifier.weight(1f),
      shape = RoundedCornerShape(10.dp)
    ) {
      Text(
        text = if (isRecording) "REC ($epochsRecorded)" else "Record 30s",
        color = if (isRecording) AccentRed else TextPrimary,
        fontSize = 12.sp
      )
    }
    OutlinedButton(
      onClick = onResetTrail,
      modifier = Modifier.weight(0.8f),
      shape = RoundedCornerShape(10.dp)
    ) {
      Text("Reset", color = TextPrimary, fontSize = 12.sp)
    }
  }
}

@Composable
private fun SparklineCard(
  history: List<HistoryPoint>,
  onClick: () -> Unit
) {
  Card(
    modifier = Modifier
      .fillMaxWidth()
      .clip(RoundedCornerShape(12.dp))
      .clickable(onClick = onClick)
      .border(1.dp, BorderDark, RoundedCornerShape(12.dp)),
    colors = CardDefaults.cardColors(containerColor = CardDark),
    shape = RoundedCornerShape(12.dp)
  ) {
    Column(
      modifier = Modifier.padding(14.dp),
      verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
      ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
          Text(
            text = "LIVE SIGNAL HISTORY (${history.size}s)",
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold,
            fontFamily = FontFamily.Monospace,
            color = TextSecondary
          )
          Spacer(Modifier.width(6.dp))
          HelpBadge()
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
          LegendDot(color = AccentCyan, label = "AGC")
          LegendDot(color = AccentGreen, label = "C/N0")
        }
      }

      Canvas(
        modifier = Modifier
          .fillMaxWidth()
          .height(110.dp)
          .clip(RoundedCornerShape(8.dp))
          .background(BgDark)
          .padding(6.dp)
      ) {
        // Horizontal grid lines
        for (i in 1..3) {
          val y = size.height * i / 4f
          drawLine(
            color = BorderDark,
            start = Offset(0f, y),
            end = Offset(size.width, y),
            strokeWidth = 1f
          )
        }

        if (history.size < 2) return@Canvas

        val stepX = size.width / (history.size - 1).coerceAtLeast(1)

        // Plot C/N0 (range 0..50 dB-Hz)
        val cn0Path = Path()
        var cn0Started = false
        history.forEachIndexed { idx, pt ->
          val v = pt.avgCn0DbHz
          if (v != null) {
            val norm = ((v - 5.0) / 45.0).coerceIn(0.0, 1.0)
            val x = idx * stepX
            val y = size.height * (1f - norm.toFloat())
            if (!cn0Started) {
              cn0Path.moveTo(x, y)
              cn0Started = true
            } else {
              cn0Path.lineTo(x, y)
            }
          }
        }
        if (cn0Started) {
          drawPath(
            path = cn0Path,
            color = AccentGreen,
            style = Stroke(width = 3f, cap = StrokeCap.Round)
          )
        }

        // Plot AGC (auto-scaled around observed min/max with >= 10 dB span)
        val agcVals = history.mapNotNull { it.primaryAgcDb }
        if (agcVals.size >= 2) {
          val minAgc = agcVals.min()
          val maxAgc = agcVals.max()
          val span = (maxAgc - minAgc).coerceAtLeast(10.0)
          val center = (minAgc + maxAgc) / 2.0
          val low = center - span / 2.0

          val agcPath = Path()
          var agcStarted = false
          history.forEachIndexed { idx, pt ->
            val v = pt.primaryAgcDb
            if (v != null) {
              val norm = ((v - low) / span).coerceIn(0.0, 1.0)
              val x = idx * stepX
              val y = size.height * (1f - norm.toFloat())
              if (!agcStarted) {
                agcPath.moveTo(x, y)
                agcStarted = true
              } else {
                agcPath.lineTo(x, y)
              }
            }
          }
          if (agcStarted) {
            drawPath(
              path = agcPath,
              color = AccentCyan,
              style = Stroke(width = 3f, cap = StrokeCap.Round)
            )
          }
        }
      }
    }
  }
}

@Composable
private fun LegendDot(color: Color, label: String) {
  Row(verticalAlignment = Alignment.CenterVertically) {
    Box(
      modifier = Modifier
        .size(8.dp)
        .clip(CircleShape)
        .background(color)
    )
    Spacer(Modifier.width(4.dp))
    Text(text = label, fontSize = 11.sp, color = TextSecondary, fontFamily = FontFamily.Monospace)
  }
}

@Composable
private fun BandBreakdownCard(
  bands: List<BandMetric>,
  onClick: () -> Unit
) {
  Card(
    modifier = Modifier
      .fillMaxWidth()
      .clip(RoundedCornerShape(12.dp))
      .clickable(onClick = onClick)
      .border(1.dp, BorderDark, RoundedCornerShape(12.dp)),
    colors = CardDefaults.cardColors(containerColor = CardDark),
    shape = RoundedCornerShape(12.dp)
  ) {
    Column(
      modifier = Modifier.padding(14.dp),
      verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
      ) {
        Text(
          text = "RF BAND BREAKDOWN (AGC & C/N0)",
          fontSize = 12.sp,
          fontWeight = FontWeight.Bold,
          fontFamily = FontFamily.Monospace,
          color = TextSecondary
        )
        HelpBadge()
      }

      if (bands.isEmpty()) {
        Text(
          text = "No band telemetry yet...",
          fontSize = 13.sp,
          color = TextSecondary
        )
      } else {
        bands.forEachIndexed { index, band ->
          if (index > 0) HorizontalDivider(color = BorderDark)
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
          ) {
            Column {
              Text(
                text = "${band.bandName} (${"%.1f".format(band.frequencyMhz)} MHz)",
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.Monospace,
                color = TextPrimary
              )
              Text(
                text = "${band.satCount} measurements",
                fontSize = 11.sp,
                color = TextSecondary
              )
            }
            Column(horizontalAlignment = Alignment.End) {
              val agcText = band.agcDb?.let { "${"%.1f".format(it)} dB" } ?: "N/A"
              val deltaText = band.agcDeltaDb?.let { d ->
                val sign = if (d >= 0) "+" else ""
                " ($sign${"%.1f".format(d)})"
              } ?: ""
              val deltaColor = when {
                (band.agcDeltaDb ?: 0.0) <= -6.0 -> AccentRed
                (band.agcDeltaDb ?: 0.0) <= -3.0 -> AccentAmber
                else -> AccentCyan
              }
              Text(
                text = "AGC $agcText$deltaText",
                fontSize = 13.sp,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.SemiBold,
                color = deltaColor
              )
              Text(
                text = "C/N0 ${band.avgCn0DbHz?.let { "${"%.1f".format(it)} dB-Hz" } ?: "--"}",
                fontSize = 12.sp,
                fontFamily = FontFamily.Monospace,
                color = AccentGreen
              )
            }
          }
        }
      }
    }
  }
}

@Composable
private fun TelemetryStatsCard(
  state: GnssTelemetryState,
  onClick: () -> Unit
) {
  Card(
    modifier = Modifier
      .fillMaxWidth()
      .clip(RoundedCornerShape(12.dp))
      .clickable(onClick = onClick)
      .border(1.dp, BorderDark, RoundedCornerShape(12.dp)),
    colors = CardDefaults.cardColors(containerColor = CardDark),
    shape = RoundedCornerShape(12.dp)
  ) {
    Column(
      modifier = Modifier.padding(14.dp),
      verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
      ) {
        Text(
          text = "RECEIVER TELEMETRY",
          fontSize = 12.sp,
          fontWeight = FontWeight.Bold,
          fontFamily = FontFamily.Monospace,
          color = TextSecondary
        )
        HelpBadge()
      }
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween
      ) {
        StatCell("SATS (USED/VIS)", "${state.usedSatellites}/${state.visibleSatellites}")
        StatCell("RAW MEAS", "${state.measurementCount}")
        StatCell("AVG C/N0", state.avgCn0DbHz?.let { "${"%.1f".format(it)}" } ?: "--")
        StatCell("BASEBAND", state.avgBasebandCn0DbHz?.let { "${"%.1f".format(it)}" } ?: "--")
      }
    }
  }
}

@Composable
private fun StatCell(label: String, value: String) {
  Column(horizontalAlignment = Alignment.Start) {
    Text(
      text = label,
      fontSize = 10.sp,
      fontFamily = FontFamily.Monospace,
      color = TextSecondary
    )
    Text(
      text = value,
      fontSize = 16.sp,
      fontWeight = FontWeight.Bold,
      fontFamily = FontFamily.Monospace,
      color = TextPrimary
    )
  }
}

@Composable
private fun HotspotLocatorCard(
  state: GnssTelemetryState,
  hotspot: HotspotEstimate?,
  onClick: () -> Unit
) {
  Card(
    modifier = Modifier
      .fillMaxWidth()
      .clip(RoundedCornerShape(12.dp))
      .clickable(onClick = onClick)
      .border(1.dp, BorderDark, RoundedCornerShape(12.dp)),
    colors = CardDefaults.cardColors(containerColor = CardDark),
    shape = RoundedCornerShape(12.dp)
  ) {
    Column(
      modifier = Modifier.padding(14.dp),
      verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
      ) {
        Text(
          text = "INTERFERENCE LOCATOR (WALK / DRIVE TRAIL)",
          fontSize = 12.sp,
          fontWeight = FontWeight.Bold,
          fontFamily = FontFamily.Monospace,
          color = TextSecondary
        )
        HelpBadge()
      }

      val posText = if (state.currentLat != null && state.currentLon != null) {
        "${"%.5f".format(state.currentLat)}, ${"%.5f".format(state.currentLon)} " +
          "(${state.locationProvider ?: "?"} ±${state.locationAccuracyM?.roundToInt() ?: "?"}m)"
      } else {
        "Acquiring position (GPS or Network fallback)..."
      }
      Text(
        text = "Current: $posText",
        fontSize = 12.sp,
        fontFamily = FontFamily.Monospace,
        color = TextPrimary
      )

      if (hotspot != null) {
        HorizontalDivider(color = BorderDark, modifier = Modifier.padding(vertical = 4.dp))
        Text(
          text = "Peak Zone (${hotspot.sampleCount} pts, max score ${hotspot.peakScore}/100):",
          fontSize = 12.sp,
          color = TextSecondary
        )
        Text(
          text = "${"%.5f".format(hotspot.latitude)}, ${"%.5f".format(hotspot.longitude)}",
          fontSize = 14.sp,
          fontWeight = FontWeight.Bold,
          fontFamily = FontFamily.Monospace,
          color = if (hotspot.peakScore >= 25) AccentAmber else AccentCyan
        )
        if (hotspot.distanceMeters != null && hotspot.bearingDegrees != null) {
          val compass = bearingToCompass(hotspot.bearingDegrees)
          Text(
            text = "Vector from here: ${hotspot.distanceMeters.roundToInt()} m @ ${hotspot.bearingDegrees.roundToInt()}° ($compass)",
            fontSize = 13.sp,
            fontFamily = FontFamily.Monospace,
            color = TextPrimary
          )
        }
      } else {
        Text(
          text = "Move around to log geo-tagged interference samples and triangulate peak RF noise.",
          fontSize = 12.sp,
          color = TextSecondary
        )
      }
    }
  }
}

private fun bearingToCompass(deg: Float): String {
  val dirs = arrayOf("N", "NE", "E", "SE", "S", "SW", "W", "NW")
  val idx = (((deg + 22.5f) % 360f) / 45f).toInt().coerceIn(0, 7)
  return dirs[idx]
}

private fun isNotificationListenerEnabled(context: Context): Boolean {
  val enabled = Settings.Secure.getString(
    context.contentResolver,
    "enabled_notification_listeners"
  ) ?: return false
  return enabled.contains(context.packageName)
}

@Composable
private fun BackgroundWatchdogCard(
  status: WatchdogStatus,
  hasNotifAccess: Boolean,
  hasBgLocation: Boolean,
  hasPostNotif: Boolean,
  onOpenNotifAccess: () -> Unit,
  onRequestBgLocation: () -> Unit,
  onRequestPostNotif: () -> Unit,
  onTestBurst: () -> Unit,
  onClick: () -> Unit
) {
  val allReady = hasNotifAccess && hasBgLocation && hasPostNotif
  val statusText = when {
    status.burstRunning -> "CAPTURING 25s RF BURST..."
    status.mapsNavActive && status.passiveGpsArmed -> "MAPS NAV ACTIVE • PASSIVE WATCHDOG ARMED"
    allReady && status.listenerConnected -> "STANDING BY • 0% GPS BATTERY DRAW"
    allReady -> "ENABLED • WAITING FOR LISTENER BIND"
    else -> "SETUP NEEDED FOR AUTO-TRIGGER"
  }
  val statusColor = when {
    status.burstRunning -> AccentAmber
    status.mapsNavActive -> AccentCyan
    allReady -> AccentGreen
    else -> TextSecondary
  }

  Card(
    modifier = Modifier
      .fillMaxWidth()
      .clip(RoundedCornerShape(12.dp))
      .clickable(onClick = onClick)
      .border(1.dp, BorderDark, RoundedCornerShape(12.dp)),
    colors = CardDefaults.cardColors(containerColor = CardDark),
    shape = RoundedCornerShape(12.dp)
  ) {
    Column(
      modifier = Modifier.padding(14.dp),
      verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
      ) {
        Text(
          text = "BACKGROUND WATCHDOG (MAPS / AUTO)",
          fontSize = 12.sp,
          fontWeight = FontWeight.Bold,
          fontFamily = FontFamily.Monospace,
          color = TextSecondary
        )
        HelpBadge()
      }

      Text(
        text = statusText,
        fontSize = 12.sp,
        fontWeight = FontWeight.Bold,
        fontFamily = FontFamily.Monospace,
        color = statusColor
      )

      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp)
      ) {
        SetupPill(
          label = "Notif Access",
          granted = hasNotifAccess,
          onClick = onOpenNotifAccess,
          modifier = Modifier.weight(1f)
        )
        SetupPill(
          label = "Bg Location",
          granted = hasBgLocation,
          onClick = onRequestBgLocation,
          modifier = Modifier.weight(1f)
        )
        SetupPill(
          label = "Alerts",
          granted = hasPostNotif,
          onClick = onRequestPostNotif,
          modifier = Modifier.weight(1f)
        )
      }

      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
      ) {
        Text(
          text = status.lastTriggerReason?.let { "Last trigger: $it" }
            ?: "Triggers on Maps GPS lost or 8s nav stall",
          fontSize = 11.sp,
          color = TextSecondary,
          modifier = Modifier.weight(1f)
        )
        Spacer(Modifier.width(8.dp))
        OutlinedButton(
          onClick = onTestBurst,
          enabled = !status.burstRunning,
          shape = RoundedCornerShape(8.dp)
        ) {
          Text(
            text = if (status.burstRunning) "Scanning..." else "Test 25s Burst",
            fontSize = 11.sp,
            color = AccentCyan
          )
        }
      }
    }
  }
}

@Composable
private fun SetupPill(
  label: String,
  granted: Boolean,
  onClick: () -> Unit,
  modifier: Modifier = Modifier
) {
  val borderColor = if (granted) AccentGreen.copy(alpha = 0.7f) else AccentAmber.copy(alpha = 0.8f)
  val bgColor = if (granted) AccentGreen.copy(alpha = 0.12f) else AccentAmber.copy(alpha = 0.12f)
  val textColor = if (granted) AccentGreen else AccentAmber
  Box(
    modifier = modifier
      .clip(RoundedCornerShape(8.dp))
      .background(bgColor)
      .border(1.dp, borderColor, RoundedCornerShape(8.dp))
      .clickable(onClick = onClick)
      .padding(vertical = 6.dp, horizontal = 6.dp),
    contentAlignment = Alignment.Center
  ) {
    Text(
      text = "${if (granted) "✓" else "!"} $label",
      fontSize = 11.sp,
      fontWeight = FontWeight.SemiBold,
      fontFamily = FontFamily.Monospace,
      color = textColor,
      maxLines = 1
    )
  }
}

@Composable
private fun IncidentLogCard(
  incidents: List<RfIncident>,
  onShareCapture: (String) -> Unit,
  onClear: () -> Unit,
  onClick: () -> Unit
) {
  val timeFormat = remember { SimpleDateFormat("MMM d HH:mm:ss", Locale.US) }

  Card(
    modifier = Modifier
      .fillMaxWidth()
      .clip(RoundedCornerShape(12.dp))
      .clickable(onClick = onClick)
      .border(1.dp, BorderDark, RoundedCornerShape(12.dp)),
    colors = CardDefaults.cardColors(containerColor = CardDark),
    shape = RoundedCornerShape(12.dp)
  ) {
    Column(
      modifier = Modifier.padding(14.dp),
      verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
      ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
          Text(
            text = "INCIDENT LOG (${incidents.size})",
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold,
            fontFamily = FontFamily.Monospace,
            color = TextSecondary
          )
          Spacer(Modifier.width(6.dp))
          HelpBadge()
        }
        if (incidents.isNotEmpty()) {
          TextButton(onClick = onClear) {
            Text("Clear", fontSize = 12.sp, color = TextSecondary)
          }
        }
      }

      if (incidents.isEmpty()) {
        Text(
          text = "No background incidents recorded yet. Tap 'Test 25s Burst' above or drive with Google Maps to capture automatically.",
          fontSize = 12.sp,
          color = TextSecondary
        )
      } else {
        incidents.take(10).forEachIndexed { idx, inc ->
          if (idx > 0) HorizontalDivider(color = BorderDark)
          val diagColor = when (inc.diagnosis) {
            IncidentDiagnosis.LIKELY_JAMMING -> AccentRed
            IncidentDiagnosis.ELEVATED_NOISE -> AccentAmber
            IncidentDiagnosis.OBSTRUCTION_OR_TUNNEL -> AccentCyan
            IncidentDiagnosis.POSSIBLE_SPOOFING -> AccentPurple
            IncidentDiagnosis.CLEAR -> AccentGreen
          }
          Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(
              modifier = Modifier.fillMaxWidth(),
              horizontalArrangement = Arrangement.SpaceBetween
            ) {
              Text(
                text = inc.diagnosis.label,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.Monospace,
                color = diagColor
              )
              Text(
                text = timeFormat.format(Date(inc.timestampMs)),
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
                color = TextSecondary
              )
            }
            val scoreLine = if (inc.spoofingScore > 0) {
              "${inc.triggerSource} • Score ${inc.peakScore}/100 (Spoof ${inc.spoofingScore})"
            } else {
              "${inc.triggerSource} • Score ${inc.peakScore}/100"
            }
            Text(
              text = scoreLine,
              fontSize = 11.sp,
              color = TextPrimary
            )
            Text(
              text = inc.summary,
              fontSize = 11.sp,
              color = TextSecondary
            )
            if (inc.latitude != null && inc.longitude != null) {
              Text(
                text = "${"%.5f".format(inc.latitude)}, ${"%.5f".format(inc.longitude)} (${inc.locationProvider ?: "?"})",
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
                color = AccentCyan
              )
            }
            if (inc.captureFileName != null) {
              Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
              ) {
                Text(
                  text = inc.captureFileName,
                  fontSize = 10.sp,
                  fontFamily = FontFamily.Monospace,
                  color = TextSecondary,
                  modifier = Modifier.weight(1f)
                )
                TextButton(onClick = { onShareCapture(inc.captureFileName) }) {
                  Text("Share .jsonl", fontSize = 11.sp, color = AccentCyan)
                }
              }
            }
          }
        }
      }
    }
  }
}

@Composable
private fun HelpBadge() {
  Box(
    modifier = Modifier
      .size(18.dp)
      .clip(CircleShape)
      .border(1.dp, TextSecondary.copy(alpha = 0.6f), CircleShape),
    contentAlignment = Alignment.Center
  ) {
    Text(
      text = "?",
      fontSize = 11.sp,
      fontWeight = FontWeight.Bold,
      fontFamily = FontFamily.Monospace,
      color = TextSecondary
    )
  }
}

@Composable
private fun SectionHelpDialog(
  topic: HelpTopic,
  onDismiss: () -> Unit
) {
  AlertDialog(
    onDismissRequest = onDismiss,
    containerColor = CardDark,
    titleContentColor = TextPrimary,
    textContentColor = TextPrimary,
    title = {
      Text(
        text = topic.title,
        fontWeight = FontWeight.Bold,
        fontSize = 18.sp,
        color = AccentCyan
      )
    },
    text = {
      Column(
        modifier = Modifier.verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(10.dp)
      ) {
        Text(
          text = topic.summary,
          fontSize = 13.sp,
          color = TextPrimary
        )
        HorizontalDivider(color = BorderDark)
        topic.terms.forEach { (term, explanation) ->
          Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
              text = term,
              fontSize = 13.sp,
              fontWeight = FontWeight.Bold,
              fontFamily = FontFamily.Monospace,
              color = AccentGreen
            )
            Text(
              text = explanation,
              fontSize = 12.sp,
              color = TextSecondary
            )
          }
        }
      }
    },
    confirmButton = {
      TextButton(onClick = onDismiss) {
        Text("GOT IT", color = AccentCyan, fontWeight = FontWeight.Bold)
      }
    }
  )
}

private fun shareCaptureFile(context: Context, fileName: String) {
  val file = SignalCaptureRecorder.getCaptureFile(context, fileName) ?: return
  val uri = FileProvider.getUriForFile(
    context,
    "${context.packageName}.fileprovider",
    file
  )
  val sendIntent = Intent(Intent.ACTION_SEND).apply {
    type = "application/x-ndjson"
    putExtra(Intent.EXTRA_STREAM, uri)
    putExtra(Intent.EXTRA_SUBJECT, "GNSS RF Capture: $fileName")
    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
  }
  context.startActivity(Intent.createChooser(sendIntent, "Export GNSS Capture"))
}
