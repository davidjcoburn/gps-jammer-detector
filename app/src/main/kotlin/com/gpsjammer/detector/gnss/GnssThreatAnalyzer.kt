package com.gpsjammer.detector.gnss

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

data class SatCn0Elevation(
  val cn0DbHz: Double,
  val elevationDegrees: Float?
)

data class LocationFixSnapshot(
  val latitude: Double,
  val longitude: Double,
  val accuracyM: Float?,
  val timestampMs: Long,
  val speedMps: Float? = null,
  val positionTimestampMs: Long = timestampMs
)

data class ClockAnomalyInput(
  val driftNanosPerSecond: Double?,
  val discontinuityDelta: Int,
  val gnssTimeMs: Long?,
  val systemTimeMs: Long
)

data class ThreatAnalysisInput(
  val bands: List<BandMetric>,
  val avgCn0DbHz: Double?,
  val baselineCn0DbHz: Double?,
  val allCn0DbHz: List<Double>,
  val satCn0Elevations: List<SatCn0Elevation>,
  val hasPrimaryAgc: Boolean,
  val gpsFix: LocationFixSnapshot?,
  val networkFix: LocationFixSnapshot?,
  val clockInput: ClockAnomalyInput?,
  val consecutiveSecondaryAgcDropEpochs: Int = 1
)

data class ThreatAnalysisResult(
  val threatLevel: ThreatLevel,
  val interferenceScore: Int,
  val jammingScore: Int,
  val spoofingScore: Int,
  val gpsNetworkDivergenceM: Float?,
  val reasons: List<String>
)

object GnssThreatAnalyzer {

  private const val MAX_FIX_AGE_FOR_DIVERGENCE_MS = 10_000L
  private const val COARSE_NETWORK_ACCURACY_M = 150.0
  private const val EARTH_RADIUS_M = 6_371_000.0

  fun analyze(input: ThreatAnalysisInput): ThreatAnalysisResult {
    val reasons = mutableListOf<String>()
    var jammingScore = 0
    var spoofingScore = 0

    // 1. Jamming indicators: AGC drop & C/N0 degradation
    var worstAgcDrop = 0.0
    var worstAgcBand = ""
    var isPrimaryBandAffected = false
    for (b in input.bands) {
      val delta = b.agcDeltaDb
      if (delta != null && delta < worstAgcDrop) {
        worstAgcDrop = delta
        worstAgcBand = b.bandName
      }
      if (delta != null && delta <= -3.0 && (b.bandName == "L1" || b.bandName == "G1")) {
        isPrimaryBandAffected = true
      }
    }

    val avgCn0 = input.avgCn0DbHz
    val baselineCn0 = input.baselineCn0DbHz
    val cn0Drop = if (avgCn0 != null && baselineCn0 != null) avgCn0 - baselineCn0 else 0.0
    val hasCn0Corroboration = cn0Drop <= -3.0 || (avgCn0 != null && avgCn0 < 18.0 && input.allCn0DbHz.isNotEmpty())

    if (worstAgcDrop <= -6.0) {
      if (isPrimaryBandAffected || hasCn0Corroboration || input.consecutiveSecondaryAgcDropEpochs >= 3) {
        jammingScore += 55
        reasons.add("$worstAgcBand AGC dropped ${"%.1f".format(worstAgcDrop)} dB vs baseline")
      } else {
        jammingScore += 30
        reasons.add("$worstAgcBand AGC transient ${"%.1f".format(worstAgcDrop)} dB")
      }
    } else if (worstAgcDrop <= -3.0) {
      jammingScore += 30
      reasons.add("$worstAgcBand AGC depressed ${"%.1f".format(worstAgcDrop)} dB")
    }

    if (cn0Drop <= -8.0) {
      jammingScore += 35
      reasons.add("Avg C/N0 fell ${"%.1f".format(cn0Drop)} dB-Hz")
    } else if (cn0Drop <= -4.5) {
      jammingScore += 20
      reasons.add("Avg C/N0 down ${"%.1f".format(cn0Drop)} dB-Hz")
    }

    if (avgCn0 != null && avgCn0 < 16.0 && input.allCn0DbHz.isNotEmpty()) {
      jammingScore += 15
      reasons.add("Very low signal floor (${"%.1f".format(avgCn0)} dB-Hz)")
    }

    // 2. Spoofing indicator A: Uniformly high C/N0 across >= 6 satellites
    if (input.allCn0DbHz.size >= 6) {
      val mean = input.allCn0DbHz.average()
      val variance = input.allCn0DbHz.map { (it - mean) * (it - mean) }.average()
      val stdDev = sqrt(variance)
      if (mean > 42.0 && stdDev < 1.8) {
        spoofingScore += 45
        reasons.add("Uniform high C/N0 (mean ${"%.1f".format(mean)}, σ=${"%.1f".format(stdDev)})")
      }
    }

    // 3. Spoofing indicator B: Low-elevation satellites as strong as zenith satellites
    // Exclude 0f: GnssStatus reports elevDeg=0 when ephemeris/elevation is unknown (e.g., BeiDou).
    val lowElev = input.satCn0Elevations.filter {
      it.elevationDegrees != null && it.elevationDegrees > 0f && it.elevationDegrees <= 20f
    }
    val highElev = input.satCn0Elevations.filter { it.elevationDegrees != null && it.elevationDegrees >= 55f }
    if (lowElev.size >= 2 && highElev.size >= 2) {
      val lowAvg = lowElev.map { it.cn0DbHz }.average()
      val highAvg = highElev.map { it.cn0DbHz }.average()
      if (lowAvg >= 34.0 && lowAvg >= highAvg - 1.5) {
        spoofingScore += 30
        reasons.add("Low-elev C/N0 (${"%.1f".format(lowAvg)}) matches zenith (${"%.1f".format(highAvg)})")
      }
    }

    // 4. Spoofing indicator C: GPS vs Network location divergence
    var divergenceM: Float? = null
    val gps = input.gpsFix
    val net = input.networkFix
    if (gps != null && net != null) {
      val gpsMoving = (gps.speedMps ?: 0f) >= 5.0f
      val effectiveNetTs = if (gpsMoving) min(net.timestampMs, net.positionTimestampMs) else net.timestampMs
      val timeDeltaMs = abs(gps.timestampMs - effectiveNetTs)
      if (timeDeltaMs <= MAX_FIX_AGE_FOR_DIVERGENCE_MS) {
        val distM = haversineMeters(gps.latitude, gps.longitude, net.latitude, net.longitude).toFloat()
        divergenceM = distM
        val timeDeltaSec = timeDeltaMs / 1000.0
        val speedMps = max(gps.speedMps?.toDouble() ?: 0.0, net.speedMps?.toDouble() ?: 0.0)
        val motionAllowanceM = speedMps * timeDeltaSec * 1.35
        val netAccM = net.accuracyM?.toDouble() ?: 100.0
        val gpsAccM = gps.accuracyM?.toDouble() ?: 15.0

        if (netAccM > COARSE_NETWORK_ACCURACY_M) {
          // Coarse cell-tower fixes routinely have 1-3 km error; require extreme divergence
          // to flag spoofing on their own, and only elevate on moderate-to-large divergence.
          val extremeThresholdM = max(10_000.0, 10.0 * netAccM) + motionAllowanceM
          val coarseThresholdM = max(2_000.0, 5.0 * netAccM) + motionAllowanceM
          if (distM > extremeThresholdM) {
            spoofingScore += 50
            reasons.add("GPS vs Network diverge ${distM.roundToInt()} m")
          } else if (distM > coarseThresholdM) {
            spoofingScore += 25
            reasons.add("GPS vs coarse Network diverge ${distM.roundToInt()} m")
          }
        } else {
          val baseThresholdM = max(200.0, 2.5 * netAccM + 2.0 * gpsAccM) + motionAllowanceM
          val isMovingWithCoarseWifiOrCell = gpsMoving && gpsAccM <= 15.0 && netAccM >= 80.0
          if (distM > baseThresholdM * 3.0) {
            val points = if (isMovingWithCoarseWifiOrCell && distM < 5_000f) 35 else 50
            spoofingScore += points
            reasons.add("GPS vs Network diverge ${distM.roundToInt()} m")
          } else if (distM > baseThresholdM) {
            spoofingScore += 25
            reasons.add("GPS vs Network diverge ${distM.roundToInt()} m")
          }
        }
      }
    }

    // 5. Spoofing indicator D: GNSS clock discontinuity, abnormal drift, or time offset
    input.clockInput?.let { clk ->
      if (clk.discontinuityDelta > 0) {
        spoofingScore += 25
        reasons.add("GNSS clock discontinuity (+${clk.discontinuityDelta})")
      }
      if (clk.driftNanosPerSecond != null && clk.driftNanosPerSecond.isFinite() && abs(clk.driftNanosPerSecond) > 5_000.0) {
        spoofingScore += 20
        reasons.add("Abnormal clock drift (${"%.0f".format(clk.driftNanosPerSecond)} ns/s)")
      }
      if (clk.gnssTimeMs != null && abs(clk.gnssTimeMs - clk.systemTimeMs) > 60_000L) {
        spoofingScore += 35
        val diffSec = (clk.gnssTimeMs - clk.systemTimeMs) / 1000L
        reasons.add("GNSS time offset vs system (${diffSec}s)")
      }
    }

    val clampedJamming = min(100, max(0, jammingScore))
    val clampedSpoofing = min(100, max(0, spoofingScore))
    val combinedScore = max(clampedJamming, clampedSpoofing)

    val threatLevel = when {
      input.allCn0DbHz.isEmpty() && !input.hasPrimaryAgc -> ThreatLevel.WAITING
      clampedSpoofing >= 45 && clampedJamming < 55 -> ThreatLevel.POSSIBLE_SPOOFING
      clampedSpoofing >= 60 && clampedSpoofing >= clampedJamming -> ThreatLevel.POSSIBLE_SPOOFING
      clampedJamming >= 55 -> ThreatLevel.LIKELY_JAMMING
      combinedScore >= 25 -> ThreatLevel.ELEVATED
      else -> ThreatLevel.CLEAR
    }

    if (reasons.isEmpty() && threatLevel == ThreatLevel.CLEAR) {
      reasons.add("AGC, C/N0, clock, and fix within normal baseline")
    }

    return ThreatAnalysisResult(
      threatLevel = threatLevel,
      interferenceScore = combinedScore,
      jammingScore = clampedJamming,
      spoofingScore = clampedSpoofing,
      gpsNetworkDivergenceM = divergenceM,
      reasons = reasons
    )
  }

  fun haversineMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
    val dLat = Math.toRadians(lat2 - lat1)
    val dLon = Math.toRadians(lon2 - lon1)
    val rLat1 = Math.toRadians(lat1)
    val rLat2 = Math.toRadians(lat2)
    val a = sin(dLat / 2) * sin(dLat / 2) +
      cos(rLat1) * cos(rLat2) * sin(dLon / 2) * sin(dLon / 2)
    val c = 2 * atan2(sqrt(a), sqrt(1 - a))
    return EARTH_RADIUS_M * c
  }
}
