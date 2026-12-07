package com.gpsjammer.detector.gnss

import android.annotation.SuppressLint
import android.content.Context
import android.location.GnssAutomaticGainControl
import android.location.GnssMeasurement
import android.location.GnssMeasurementRequest
import android.location.GnssMeasurementsEvent
import android.location.GnssStatus
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import androidx.core.content.ContextCompat
import com.gpsjammer.detector.data.IncidentStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

class GnssJammingMonitor(private val context: Context) {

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
  private var visibleSatCount = 0
  private var usedSatCount = 0

  private val historyBuffer = ArrayDeque<HistoryPoint>(90)
  private val trailBuffer = mutableListOf<InterferenceSample>()

  private val measurementsCallback = object : GnssMeasurementsEvent.Callback() {
    override fun onGnssMeasurementsReceived(eventArgs: GnssMeasurementsEvent) {
      processMeasurementsEvent(eventArgs)
    }
  }

  private val gnssStatusCallback = object : GnssStatus.Callback() {
    override fun onSatelliteStatusChanged(status: GnssStatus) {
      visibleSatCount = status.satelliteCount
      var used = 0
      for (i in 0 until status.satelliteCount) {
        if (status.usedInFix(i)) used++
      }
      usedSatCount = used
      _state.update {
        it.copy(
          visibleSatellites = visibleSatCount,
          usedSatellites = usedSatCount
        )
      }
    }
  }

  private val locationListener = object : LocationListener {
    override fun onLocationChanged(location: Location) {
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
    runCatching { locationManager.unregisterGnssMeasurementsCallback(measurementsCallback) }
    runCatching { locationManager.unregisterGnssStatusCallback(gnssStatusCallback) }
    runCatching { locationManager.removeUpdates(locationListener) }
    _state.update { it.copy(isMonitoring = false) }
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

    // 4. Score jamming & spoofing indicators
    val reasons = mutableListOf<String>()
    var score = 0

    // AGC drop check (strongest RF jamming indicator)
    var worstAgcDrop = 0.0
    var worstAgcBand = ""
    for (b in bandMetrics) {
      val delta = b.agcDeltaDb
      if (delta != null && delta < worstAgcDrop) {
        worstAgcDrop = delta
        worstAgcBand = b.bandName
      }
    }

    if (worstAgcDrop <= -6.0) {
      score += 55
      reasons.add("$worstAgcBand AGC dropped ${"%.1f".format(worstAgcDrop)} dB vs baseline")
    } else if (worstAgcDrop <= -3.0) {
      score += 30
      reasons.add("$worstAgcBand AGC depressed ${"%.1f".format(worstAgcDrop)} dB")
    }

    // C/N0 degradation check
    val cn0Drop = if (avgCn0 != null && baselineCn0 != null) avgCn0 - baselineCn0!! else 0.0
    if (cn0Drop <= -8.0) {
      score += 35
      reasons.add("Avg C/N0 fell ${"%.1f".format(cn0Drop)} dB-Hz")
    } else if (cn0Drop <= -4.5) {
      score += 20
      reasons.add("Avg C/N0 down ${"%.1f".format(cn0Drop)} dB-Hz")
    }

    if (avgCn0 != null && avgCn0 < 16.0 && measurements.isNotEmpty()) {
      score += 15
      reasons.add("Very low signal floor (${"%.1f".format(avgCn0)} dB-Hz)")
    }

    // Spoofing heuristic: abnormally high & unusually uniform C/N0 across many satellites
    var spoofingSuspected = false
    if (allCn0.size >= 6) {
      val mean = allCn0.average()
      val variance = allCn0.map { (it - mean) * (it - mean) }.average()
      val stdDev = sqrt(variance)
      if (mean > 42.0 && stdDev < 1.8) {
        spoofingSuspected = true
        score = max(score, 65)
        reasons.add("Unusually uniform high C/N0 (mean ${"%.1f".format(mean)}, σ=${"%.1f".format(stdDev)})")
      }
    }

    score = min(100, max(0, score))

    val threatLevel = when {
      measurements.isEmpty() && primaryAgc == null -> ThreatLevel.WAITING
      spoofingSuspected -> ThreatLevel.POSSIBLE_SPOOFING
      score >= 55 -> ThreatLevel.LIKELY_JAMMING
      score >= 25 -> ThreatLevel.ELEVATED
      else -> ThreatLevel.CLEAR
    }

    if (reasons.isEmpty() && threatLevel == ThreatLevel.CLEAR) {
      reasons.add("AGC and C/N0 within normal baseline")
    }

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

    _state.update {
      it.copy(
        threatLevel = threatLevel,
        interferenceScore = score,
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
        history = historyBuffer.toList(),
        trail = trailBuffer.toList(),
        hotspot = computeHotspot(loc),
        lastUpdateMs = now
      )
    }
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
