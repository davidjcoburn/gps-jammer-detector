package com.gpsjammer.detector.gnss

enum class ThreatLevel(val label: String) {
  WAITING("WAITING FOR GNSS"),
  CLEAR("CLEAR"),
  ELEVATED("ELEVATED NOISE"),
  LIKELY_JAMMING("LIKELY JAMMING"),
  POSSIBLE_SPOOFING("ANOMALY / SPOOFING")
}

data class BandMetric(
  val bandName: String,
  val frequencyMhz: Double,
  val agcDb: Double?,
  val baselineAgcDb: Double?,
  val avgCn0DbHz: Double?,
  val satCount: Int
) {
  val agcDeltaDb: Double?
    get() = if (agcDb != null && baselineAgcDb != null) agcDb - baselineAgcDb else null
}

data class HistoryPoint(
  val timestampMs: Long,
  val primaryAgcDb: Double?,
  val avgCn0DbHz: Double?,
  val interferenceScore: Int
)

data class InterferenceSample(
  val timestampMs: Long,
  val latitude: Double,
  val longitude: Double,
  val provider: String,
  val score: Int,
  val primaryAgcDb: Double?,
  val avgCn0DbHz: Double?
)

data class HotspotEstimate(
  val latitude: Double,
  val longitude: Double,
  val peakScore: Int,
  val distanceMeters: Float?,
  val bearingDegrees: Float?,
  val sampleCount: Int
)

data class GnssTelemetryState(
  val isMonitoring: Boolean = false,
  val hasPermission: Boolean = false,
  val hardwareModel: String = "",
  val threatLevel: ThreatLevel = ThreatLevel.WAITING,
  val interferenceScore: Int = 0,
  val jammingScore: Int = 0,
  val spoofingScore: Int = 0,
  val reasons: List<String> = emptyList(),
  val bands: List<BandMetric> = emptyList(),
  val primaryAgcDb: Double? = null,
  val baselineAgcDb: Double? = null,
  val avgCn0DbHz: Double? = null,
  val maxCn0DbHz: Double? = null,
  val avgBasebandCn0DbHz: Double? = null,
  val baselineCn0DbHz: Double? = null,
  val measurementCount: Int = 0,
  val visibleSatellites: Int = 0,
  val usedSatellites: Int = 0,
  val currentLat: Double? = null,
  val currentLon: Double? = null,
  val locationProvider: String? = null,
  val locationAccuracyM: Float? = null,
  val gpsNetworkDivergenceM: Float? = null,
  val clockDriftNsPerSec: Double? = null,
  val clockDiscontinuities: Int = 0,
  val isRecordingCapture: Boolean = false,
  val captureEpochsRecorded: Int = 0,
  val lastCaptureFileName: String? = null,
  val history: List<HistoryPoint> = emptyList(),
  val trail: List<InterferenceSample> = emptyList(),
  val hotspot: HotspotEstimate? = null,
  val lastUpdateMs: Long = 0L
)
