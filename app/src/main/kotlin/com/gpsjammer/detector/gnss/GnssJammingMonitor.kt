package com.gpsjammer.detector.gnss

import android.annotation.SuppressLint
import android.content.Context
import android.location.GnssAutomaticGainControl
import android.location.GnssMeasurement
import android.location.GnssMeasurementRequest
import android.location.GnssMeasurementsEvent
import android.location.GnssNavigationMessage
import android.location.GnssStatus
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import androidx.core.content.ContextCompat
import com.gpsjammer.detector.data.CaptureSummary
import com.gpsjammer.detector.data.IncidentDiagnosis
import com.gpsjammer.detector.data.IncidentStore
import com.gpsjammer.detector.data.RfIncident
import com.gpsjammer.detector.data.SignalCaptureRecorder
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class GnssJammingMonitor(
  private val context: Context,
  private val recordIncidentsFromCaptures: Boolean = true
) {

  private val locationManager =
    context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
  private val executor = ContextCompat.getMainExecutor(context)

  private val _state = MutableStateFlow(
    GnssTelemetryState(
      hardwareModel = locationManager.gnssHardwareModelName ?: "Pixel GNSS"
    )
  )
  val state: StateFlow<GnssTelemetryState> = _state.asStateFlow()

  private val bandBaselines = mutableMapOf<String, Double>()
  private var baselinePrimaryAgc: Double? = null
  private var baselineCn0: Double? = null
  private var baselineLocked = false
  private var cleanEpochCount = 0

  init {
    val saved = IncidentStore.loadBaseline(context)
    if (saved.primaryAgcDb != null) {
      baselinePrimaryAgc = saved.primaryAgcDb
      baselineLocked = true
    }
    if (saved.cn0DbHz != null) {
      baselineCn0 = saved.cn0DbHz
    }
  }

  private var latestLocation: Location? = null
  private var latestGpsLocation: Location? = null
  private var latestNetworkLocation: Location? = null
  private var lastNetworkMoveLat: Double? = null
  private var lastNetworkMoveLon: Double? = null
  private var lastNetworkMoveTimeMs: Long = 0L
  private var visibleSatCount = 0
  private var usedSatCount = 0
  private val satStatusMap = mutableMapOf<Pair<Int, Int>, SatStatusInfo>()
  private var lastClockDiscontinuityCount: Int? = null
  private var totalClockDiscontinuities = 0
  private var consecutiveSecondaryAgcDropEpochs = 0

  private val historyBuffer = ArrayDeque<HistoryPoint>(90)
  private val trailBuffer = mutableListOf<InterferenceSample>()

  private val captureRecorder = SignalCaptureRecorder(context) { summary ->
    onCaptureCompleted(summary)
  }

  private data class SatStatusInfo(
    val elevationDeg: Float,
    val azimuthDeg: Float,
    val usedInFix: Boolean
  )

  private val measurementsCallback = object : GnssMeasurementsEvent.Callback() {
    override fun onGnssMeasurementsReceived(eventArgs: GnssMeasurementsEvent) {
      processMeasurementsEvent(eventArgs)
    }
  }

  private val gnssStatusCallback = object : GnssStatus.Callback() {
    override fun onSatelliteStatusChanged(status: GnssStatus) {
      visibleSatCount = status.satelliteCount
      var used = 0
      val updatedMap = mutableMapOf<Pair<Int, Int>, SatStatusInfo>()
      for (i in 0 until status.satelliteCount) {
        val isUsed = status.usedInFix(i)
        if (isUsed) used++
        val key = status.getConstellationType(i) to status.getSvid(i)
        updatedMap[key] = SatStatusInfo(
          elevationDeg = status.getElevationDegrees(i),
          azimuthDeg = status.getAzimuthDegrees(i),
          usedInFix = isUsed
        )
      }
      satStatusMap.clear()
      satStatusMap.putAll(updatedMap)
      usedSatCount = used
      _state.update {
        it.copy(
          visibleSatellites = visibleSatCount,
          usedSatellites = usedSatCount
        )
      }
    }
  }

  private val navMessageCallback = object : GnssNavigationMessage.Callback() {
    override fun onGnssNavigationMessageReceived(event: GnssNavigationMessage) {
      captureRecorder.recordNavMessage(
        tsMs = System.currentTimeMillis(),
        svid = event.svid,
        type = event.type,
        submessageId = event.submessageId,
        status = event.status,
        data = event.data
      )
    }
  }

  private val locationListener = object : LocationListener {
    override fun onLocationChanged(location: Location) {
      if (location.provider == LocationManager.GPS_PROVIDER) {
        latestGpsLocation = location
      } else if (location.provider == LocationManager.NETWORK_PROVIDER) {
        latestNetworkLocation = location
        val prevLat = lastNetworkMoveLat
        val prevLon = lastNetworkMoveLon
        if (prevLat == null || prevLon == null ||
          GnssThreatAnalyzer.haversineMeters(prevLat, prevLon, location.latitude, location.longitude) > 20.0
        ) {
          lastNetworkMoveLat = location.latitude
          lastNetworkMoveLon = location.longitude
          lastNetworkMoveTimeMs = location.time
        }
      }
      // Prefer GPS when recent/accurate, otherwise accept network location
      // (critical during GPS jamming when GPS fixes drop out).
      val current = latestLocation
      val shouldReplace = when {
        current == null -> true
        location.provider == LocationManager.GPS_PROVIDER -> true
        current.provider != LocationManager.GPS_PROVIDER -> true
        (location.time - current.time) > 5_000L -> true
        else -> false
      }
      if (shouldReplace) {
        latestLocation = location
        _state.update {
          it.copy(
            currentLat = location.latitude,
            currentLon = location.longitude,
            locationProvider = location.provider,
            locationAccuracyM = if (location.hasAccuracy()) location.accuracy else null,
            hotspot = computeHotspot(location)
          )
        }
      }
    }

    @Deprecated("Deprecated in Java")
    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
  }

  @SuppressLint("MissingPermission")
  fun start() {
    if (_state.value.isMonitoring) return

    val request = GnssMeasurementRequest.Builder()
      .setFullTracking(true)
      .build()

    runCatching {
      locationManager.registerGnssMeasurementsCallback(request, executor, measurementsCallback)
    }
    runCatching {
      locationManager.registerGnssStatusCallback(executor, gnssStatusCallback)
    }
    runCatching {
      locationManager.registerGnssNavigationMessageCallback(executor, navMessageCallback)
    }
    runCatching {
      if (locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
        locationManager.requestLocationUpdates(
          LocationManager.GPS_PROVIDER,
          1000L,
          0f,
          executor,
          locationListener
        )
      }
    }
    runCatching {
      if (locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
        locationManager.requestLocationUpdates(
          LocationManager.NETWORK_PROVIDER,
          2000L,
          0f,
          executor,
          locationListener
        )
      }
    }

    // Seed with last known location if available
    val lastKnown = runCatching {
      locationManager.getLastKnownLocation(LocationManager.GPS_PROVIDER)
        ?: locationManager.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)
    }.getOrNull()
    if (lastKnown != null && latestLocation == null) {
      latestLocation = lastKnown
    }

    _state.update {
      it.copy(
        isMonitoring = true,
        hasPermission = true,
        currentLat = latestLocation?.latitude,
        currentLon = latestLocation?.longitude,
        locationProvider = latestLocation?.provider,
        locationAccuracyM = latestLocation?.takeIf { l -> l.hasAccuracy() }?.accuracy
      )
    }
  }

  fun stop() {
    if (!_state.value.isMonitoring) return
    captureRecorder.stopAndFinalizeIfRecording()
    runCatching { locationManager.unregisterGnssMeasurementsCallback(measurementsCallback) }
    runCatching { locationManager.unregisterGnssStatusCallback(gnssStatusCallback) }
    runCatching { locationManager.unregisterGnssNavigationMessageCallback(navMessageCallback) }
    runCatching { locationManager.removeUpdates(locationListener) }
    _state.update { it.copy(isMonitoring = false, isRecordingCapture = false) }
  }

  fun startManualCapture(triggerSource: String = "Manual 30s Capture"): Boolean {
    val st = _state.value
    val started = captureRecorder.startCapture(
      triggerSource = triggerSource,
      hardwareModel = st.hardwareModel,
      baselineAgcDb = baselinePrimaryAgc,
      baselineCn0DbHz = baselineCn0
    )
    if (started) {
      _state.update { it.copy(isRecordingCapture = true, captureEpochsRecorded = captureRecorder.currentEpochCount) }
    }
    return started
  }

  private fun onCaptureCompleted(summary: CaptureSummary) {
    val diagnosis = when {
      summary.peakSpoofingScore >= 45 && summary.peakJammingScore < 55 -> IncidentDiagnosis.POSSIBLE_SPOOFING
      summary.peakJammingScore >= 55 -> IncidentDiagnosis.LIKELY_JAMMING
      max(summary.peakJammingScore, summary.peakSpoofingScore) >= 25 -> IncidentDiagnosis.ELEVATED_NOISE
      else -> IncidentDiagnosis.CLEAR
    }
    if (recordIncidentsFromCaptures) {
      val now = System.currentTimeMillis()
      IncidentStore.addIncident(
        context,
        RfIncident(
          id = now,
          timestampMs = now,
          triggerSource = summary.triggerSource,
          diagnosis = diagnosis,
          peakScore = max(summary.peakJammingScore, summary.peakSpoofingScore),
          spoofingScore = summary.peakSpoofingScore,
          minAgcDb = summary.minAgcDb,
          agcDropDb = summary.maxAgcDropDb,
          minCn0DbHz = summary.minCn0DbHz,
          latitude = summary.latitude,
          longitude = summary.longitude,
          locationProvider = summary.locationProvider,
          summary = summary.fingerprintSummary,
          captureFileName = summary.fileName,
          fingerprintSummary = summary.fingerprintSummary
        )
      )
    }
    _state.update {
      it.copy(
        isRecordingCapture = false,
        captureEpochsRecorded = 0,
        lastCaptureFileName = summary.fileName
      )
    }
  }

  fun calibrateBaselineNow() {
    val current = _state.value
    current.bands.forEach { band ->
      if (band.agcDb != null) {
        bandBaselines[band.bandName] = band.agcDb
      }
    }
    if (current.primaryAgcDb != null) {
      baselinePrimaryAgc = current.primaryAgcDb
    }
    if (current.avgCn0DbHz != null) {
      baselineCn0 = current.avgCn0DbHz
    }
    baselineLocked = true
    IncidentStore.saveBaseline(context, baselinePrimaryAgc, baselineCn0)
    _state.update {
      it.copy(
        baselineAgcDb = baselinePrimaryAgc,
        baselineCn0DbHz = baselineCn0,
        bands = it.bands.map { b -> b.copy(baselineAgcDb = bandBaselines[b.bandName]) }
      )
    }
  }

  fun resetTrail() {
    trailBuffer.clear()
    _state.update {
      it.copy(
        trail = emptyList(),
        hotspot = null
      )
    }
  }

  private fun processMeasurementsEvent(event: GnssMeasurementsEvent) {
    val now = System.currentTimeMillis()
    val measurements = event.measurements

    // 1. Collect per-band AGC from API 33+ GnssAutomaticGainControls
    val agcByBand = mutableMapOf<String, MutableList<Double>>()
    val bandFreqMap = mutableMapOf<String, Double>()

    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      for (agc: GnssAutomaticGainControl in event.gnssAutomaticGainControls) {
        val freqMhz = agc.carrierFrequencyHz / 1_000_000.0
        val bandName = classifyBand(freqMhz)
        agcByBand.getOrPut(bandName) { mutableListOf() }.add(agc.levelDb)
        bandFreqMap.putIfAbsent(bandName, freqMhz)
      }
    }

    // 2. Collect per-measurement C/N0, baseband C/N0, and fallback per-measurement AGC
    val cn0ByBand = mutableMapOf<String, MutableList<Double>>()
    val allCn0 = mutableListOf<Double>()
    val allBasebandCn0 = mutableListOf<Double>()

    for (m: GnssMeasurement in measurements) {
      val cn0 = m.cn0DbHz
      if (cn0.isFinite() && cn0 > 0.0) {
        allCn0.add(cn0)
      }
      if (m.hasBasebandCn0DbHz() && m.basebandCn0DbHz.isFinite() && m.basebandCn0DbHz > 0.0) {
        allBasebandCn0.add(m.basebandCn0DbHz)
      }

      val freqMhz = if (m.hasCarrierFrequencyHz()) m.carrierFrequencyHz / 1_000_000.0 else 1575.42
      val bandName = classifyBand(freqMhz)
      bandFreqMap.putIfAbsent(bandName, freqMhz)
      if (cn0.isFinite() && cn0 > 0.0) {
        cn0ByBand.getOrPut(bandName) { mutableListOf() }.add(cn0)
      }

      // Fallback AGC from measurement if API 33 collection was empty for this band
      if (m.hasAutomaticGainControlLevelDb() && m.automaticGainControlLevelDb.isFinite()) {
        if (agcByBand[bandName].isNullOrEmpty()) {
          agcByBand.getOrPut(bandName) { mutableListOf() }.add(m.automaticGainControlLevelDb)
        }
      }
    }

    val allBandNames = (agcByBand.keys + cn0ByBand.keys).sorted()
    val avgCn0 = allCn0.takeIf { it.isNotEmpty() }?.average()
    val maxCn0 = allCn0.maxOrNull()
    val avgBasebandCn0 = allBasebandCn0.takeIf { it.isNotEmpty() }?.average()

    // Primary AGC prefers L1, otherwise average of all reported bands
    val primaryAgc = agcByBand["L1"]?.average()
      ?: agcByBand.values.flatten().takeIf { it.isNotEmpty() }?.average()

    // 3. Adaptive baseline during initial clean reception (until manually locked)
    if (!baselineLocked) {
      val alpha = if (cleanEpochCount < 5) 0.35 else 0.02
      if (primaryAgc != null) {
        baselinePrimaryAgc = if (baselinePrimaryAgc == null) {
          primaryAgc
        } else {
          // Only drift baseline upward or gently when signal is stable (avoid learning a jammer as baseline)
          val delta = primaryAgc - baselinePrimaryAgc!!
          if (delta > -2.5) baselinePrimaryAgc!! + alpha * delta else baselinePrimaryAgc!!
        }
      }
      allBandNames.forEach { band ->
        val bandAgc = agcByBand[band]?.average()
        if (bandAgc != null) {
          val prev = bandBaselines[band]
          bandBaselines[band] = if (prev == null) {
            bandAgc
          } else if (bandAgc - prev > -2.5) {
            prev + alpha * (bandAgc - prev)
          } else {
            prev
          }
        }
      }
      if (avgCn0 != null) {
        baselineCn0 = if (baselineCn0 == null) {
          avgCn0
        } else if (avgCn0 - baselineCn0!! > -4.0) {
          baselineCn0!! + alpha * (avgCn0 - baselineCn0!!)
        } else {
          baselineCn0!!
        }
      }
      cleanEpochCount++
    }

    val bandMetrics = allBandNames.map { band ->
      val agcVal = agcByBand[band]?.average()
      val cn0List = cn0ByBand[band].orEmpty()
      BandMetric(
        bandName = band,
        frequencyMhz = bandFreqMap[band] ?: 0.0,
        agcDb = agcVal,
        baselineAgcDb = bandBaselines[band],
        avgCn0DbHz = cn0List.takeIf { it.isNotEmpty() }?.average(),
        satCount = cn0List.size
      )
    }

    // 4. Score jamming & spoofing indicators via GnssThreatAnalyzer
    val satCn0Elevations = measurements.mapNotNull { m ->
      val cn0 = m.cn0DbHz
      if (!cn0.isFinite() || cn0 <= 0.0) return@mapNotNull null
      val elev = satStatusMap[m.constellationType to m.svid]?.elevationDeg
      SatCn0Elevation(cn0DbHz = cn0, elevationDegrees = elev)
    }

    val clock = event.clock
    val discCount = clock.hardwareClockDiscontinuityCount
    val discDelta = lastClockDiscontinuityCount?.let { prev -> max(0, discCount - prev) } ?: 0
    lastClockDiscontinuityCount = discCount
    if (discDelta > 0) totalClockDiscontinuities += discDelta

    val driftNsPerSec = if (clock.hasDriftNanosPerSecond() && clock.driftNanosPerSecond.isFinite()) {
      clock.driftNanosPerSecond
    } else {
      null
    }
    val gnssTimeMs = if (clock.hasFullBiasNanos()) {
      val biasNs = if (clock.hasBiasNanos()) clock.biasNanos.toLong() else 0L
      val gpsNs = clock.timeNanos - clock.fullBiasNanos - biasNs
      315_964_800_000L + (gpsNs / 1_000_000L)
    } else {
      null
    }

    val hasSecondaryAgcDrop = bandMetrics.any {
      it.bandName != "L1" && it.bandName != "G1" && (it.agcDeltaDb ?: 0.0) <= -6.0
    }
    consecutiveSecondaryAgcDropEpochs = if (hasSecondaryAgcDrop) consecutiveSecondaryAgcDropEpochs + 1 else 0

    val analysis = GnssThreatAnalyzer.analyze(
      ThreatAnalysisInput(
        bands = bandMetrics,
        avgCn0DbHz = avgCn0,
        baselineCn0DbHz = baselineCn0,
        allCn0DbHz = allCn0,
        satCn0Elevations = satCn0Elevations,
        hasPrimaryAgc = primaryAgc != null,
        gpsFix = latestGpsLocation?.toSnapshot(),
        networkFix = latestNetworkLocation?.toSnapshot(
          positionTimestampMs = if (lastNetworkMoveTimeMs > 0L) lastNetworkMoveTimeMs else latestNetworkLocation?.time ?: 0L
        ),
        clockInput = ClockAnomalyInput(
          driftNanosPerSecond = driftNsPerSec,
          discontinuityDelta = discDelta,
          gnssTimeMs = gnssTimeMs,
          systemTimeMs = now
        ),
        consecutiveSecondaryAgcDropEpochs = consecutiveSecondaryAgcDropEpochs
      )
    )

    val score = analysis.interferenceScore
    val threatLevel = analysis.threatLevel
    val reasons = analysis.reasons

    // 5. Append to rolling sparkline history (last 90 samples)
    if (historyBuffer.size >= 90) {
      historyBuffer.removeFirst()
    }
    historyBuffer.addLast(
      HistoryPoint(
        timestampMs = now,
        primaryAgcDb = primaryAgc,
        avgCn0DbHz = avgCn0,
        interferenceScore = score
      )
    )

    // 6. Log geo-tagged trail sample if we have a location (GPS or Network)
    val loc = latestLocation
    if (loc != null) {
      val lastSample = trailBuffer.lastOrNull()
      val timeElapsed = lastSample == null || (now - lastSample.timestampMs) >= 2_000L
      if (timeElapsed) {
        trailBuffer.add(
          InterferenceSample(
            timestampMs = now,
            latitude = loc.latitude,
            longitude = loc.longitude,
            provider = loc.provider ?: "unknown",
            score = score,
            primaryAgcDb = primaryAgc,
            avgCn0DbHz = avgCn0
          )
        )
        if (trailBuffer.size > 500) {
          trailBuffer.removeAt(0)
        }
      }
    }

    // 7. Feed JSONL ring-buffer recorder (auto-captures on jamming/spoofing)
    val worstAgcDrop = bandMetrics.mapNotNull { it.agcDeltaDb }.minOrNull()
    val minBandAgc = bandMetrics.mapNotNull { it.agcDb }.minOrNull()
    val affectedBands = bandMetrics.filter { (it.agcDeltaDb ?: 0.0) <= -2.5 }.map { it.bandName }
    val epochJson = serializeEpochJson(
      tsMs = now,
      event = event,
      analysis = analysis,
      bandMetrics = bandMetrics
    )
    captureRecorder.recordEpoch(
      epochJson = epochJson,
      tsMs = now,
      threatLevel = threatLevel,
      jammingScore = analysis.jammingScore,
      spoofingScore = analysis.spoofingScore,
      primaryAgcDb = minBandAgc ?: primaryAgc,
      worstBandAgcDropDb = worstAgcDrop,
      affectedBandNames = affectedBands,
      avgCn0DbHz = avgCn0,
      divergenceM = analysis.gpsNetworkDivergenceM,
      discontinuityDelta = discDelta,
      lat = loc?.latitude,
      lon = loc?.longitude,
      provider = loc?.provider,
      hardwareModel = _state.value.hardwareModel,
      baselineAgcDb = baselinePrimaryAgc,
      baselineCn0DbHz = baselineCn0
    )

    _state.update {
      it.copy(
        threatLevel = threatLevel,
        interferenceScore = score,
        jammingScore = analysis.jammingScore,
        spoofingScore = analysis.spoofingScore,
        reasons = reasons,
        bands = bandMetrics,
        primaryAgcDb = primaryAgc,
        baselineAgcDb = baselinePrimaryAgc,
        avgCn0DbHz = avgCn0,
        maxCn0DbHz = maxCn0,
        avgBasebandCn0DbHz = avgBasebandCn0,
        baselineCn0DbHz = baselineCn0,
        measurementCount = measurements.size,
        visibleSatellites = visibleSatCount,
        usedSatellites = usedSatCount,
        gpsNetworkDivergenceM = analysis.gpsNetworkDivergenceM,
        clockDriftNsPerSec = driftNsPerSec,
        clockDiscontinuities = totalClockDiscontinuities,
        isRecordingCapture = captureRecorder.isRecording,
        captureEpochsRecorded = captureRecorder.currentEpochCount,
        lastCaptureFileName = captureRecorder.lastCompletedFileName,
        history = historyBuffer.toList(),
        trail = trailBuffer.toList(),
        hotspot = computeHotspot(loc),
        lastUpdateMs = now
      )
    }
  }

  private fun Location.toSnapshot(positionTimestampMs: Long = time): LocationFixSnapshot =
    LocationFixSnapshot(
      latitude = latitude,
      longitude = longitude,
      accuracyM = if (hasAccuracy()) accuracy else null,
      timestampMs = time,
      speedMps = if (hasSpeed()) speed else null,
      positionTimestampMs = positionTimestampMs
    )

  private fun serializeEpochJson(
    tsMs: Long,
    event: GnssMeasurementsEvent,
    analysis: ThreatAnalysisResult,
    bandMetrics: List<BandMetric>
  ): String {
    val clk = event.clock
    val clockObj = JSONObject().apply {
      put("timeNanos", clk.timeNanos)
      if (clk.hasFullBiasNanos()) put("fullBiasNanos", clk.fullBiasNanos)
      if (clk.hasBiasNanos()) put("biasNanos", clk.biasNanos)
      if (clk.hasBiasUncertaintyNanos()) put("biasUncertaintyNanos", clk.biasUncertaintyNanos)
      if (clk.hasDriftNanosPerSecond()) put("driftNanosPerSecond", clk.driftNanosPerSecond)
      put("discontinuityCount", clk.hardwareClockDiscontinuityCount)
    }

    val agcArr = JSONArray()
    bandMetrics.forEach { b ->
      if (b.agcDb != null) {
        agcArr.put(
          JSONObject().apply {
            put("band", b.bandName)
            put("freqMhz", b.frequencyMhz)
            put("levelDb", b.agcDb)
          }
        )
      }
    }

    val measArr = JSONArray()
    event.measurements.forEach { m ->
      measArr.put(
        JSONObject().apply {
          put("svid", m.svid)
          put("constellation", m.constellationType)
          if (m.hasCarrierFrequencyHz()) put("freqMhz", m.carrierFrequencyHz / 1_000_000.0)
          put("cn0", m.cn0DbHz)
          if (m.hasBasebandCn0DbHz()) put("basebandCn0", m.basebandCn0DbHz)
          put("prRateMps", m.pseudorangeRateMetersPerSecond)
          put("prRateUncMps", m.pseudorangeRateUncertaintyMetersPerSecond)
          put("adrM", m.accumulatedDeltaRangeMeters)
          put("adrState", m.accumulatedDeltaRangeState)
          put("multipath", m.multipathIndicator)
          put("state", m.state)
        }
      )
    }

    val statusArr = JSONArray()
    satStatusMap.forEach { (key, info) ->
      statusArr.put(
        JSONObject().apply {
          put("constellation", key.first)
          put("svid", key.second)
          put("elevDeg", info.elevationDeg)
          put("azimDeg", info.azimuthDeg)
          put("used", info.usedInFix)
        }
      )
    }

    val locObj = JSONObject().apply {
      latestGpsLocation?.let { g ->
        put("gps", JSONObject().apply {
          put("lat", g.latitude)
          put("lon", g.longitude)
          if (g.hasAccuracy()) put("accM", g.accuracy)
          if (g.hasSpeed()) put("speedMps", g.speed)
          put("ageMs", tsMs - g.time)
        })
      }
      latestNetworkLocation?.let { n ->
        put("network", JSONObject().apply {
          put("lat", n.latitude)
          put("lon", n.longitude)
          if (n.hasAccuracy()) put("accM", n.accuracy)
          put("ageMs", tsMs - n.time)
        })
      }
    }

    return JSONObject().apply {
      put("type", "epoch")
      put("tsMs", tsMs)
      put("threatLevel", analysis.threatLevel.name)
      put("jammingScore", analysis.jammingScore)
      put("spoofingScore", analysis.spoofingScore)
      put("reasons", JSONArray(analysis.reasons))
      put("clock", clockObj)
      put("agc", agcArr)
      put("measurements", measArr)
      put("status", statusArr)
      put("locations", locObj)
    }.toString()
  }

  private fun computeHotspot(currentLoc: Location?): HotspotEstimate? {
    if (trailBuffer.isEmpty()) return null

    // Weight samples by interference score (or AGC drop) to estimate the peak interference zone
    val peak = trailBuffer.maxByOrNull { it.score } ?: return null
    val elevated = trailBuffer.filter { it.score >= max(15, peak.score - 20) }

    val estLat: Double
    val estLon: Double
    if (elevated.isNotEmpty() && peak.score > 0) {
      var wSum = 0.0
      var latSum = 0.0
      var lonSum = 0.0
      for (s in elevated) {
        val w = (s.score * s.score).toDouble().coerceAtLeast(1.0)
        wSum += w
        latSum += s.latitude * w
        lonSum += s.longitude * w
      }
      estLat = latSum / wSum
      estLon = lonSum / wSum
    } else {
      estLat = peak.latitude
      estLon = peak.longitude
    }

    var distanceM: Float? = null
    var bearingDeg: Float? = null
    if (currentLoc != null) {
      val target = Location("hotspot").apply {
        latitude = estLat
        longitude = estLon
      }
      distanceM = currentLoc.distanceTo(target)
      val rawBearing = currentLoc.bearingTo(target)
      bearingDeg = ((rawBearing + 360f) % 360f)
    }

    return HotspotEstimate(
      latitude = estLat,
      longitude = estLon,
      peakScore = peak.score,
      distanceMeters = distanceM,
      bearingDegrees = bearingDeg,
      sampleCount = trailBuffer.size
    )
  }

  private fun classifyBand(freqMhz: Double): String {
    return when {
      abs(freqMhz - 1575.42) < 15.0 -> "L1"
      abs(freqMhz - 1176.45) < 15.0 -> "L5"
      abs(freqMhz - 1227.60) < 15.0 -> "L2"
      abs(freqMhz - 1602.0) < 15.0 -> "G1"
      abs(freqMhz - 1561.098) < 10.0 -> "B1I"
      else -> "${freqMhz.roundToInt()} MHz"
    }
  }
}
