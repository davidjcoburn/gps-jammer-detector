package com.gpsjammer.detector.gnss

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GnssThreatAnalyzerTest {

  @Test
  fun cleanSkyView_returnsClear() {
    val result = GnssThreatAnalyzer.analyze(
      ThreatAnalysisInput(
        bands = listOf(BandMetric("L1", 1575.42, -12.0, -12.0, 35.0, 8)),
        avgCn0DbHz = 35.0,
        baselineCn0DbHz = 35.0,
        allCn0DbHz = listOf(26.0, 30.0, 34.0, 38.0, 41.0, 42.0),
        satCn0Elevations = listOf(
          SatCn0Elevation(26.0, 12f),
          SatCn0Elevation(28.0, 15f),
          SatCn0Elevation(40.0, 65f),
          SatCn0Elevation(42.0, 72f)
        ),
        hasPrimaryAgc = true,
        gpsFix = LocationFixSnapshot(37.422, -122.084, 5f, 10_000L),
        networkFix = LocationFixSnapshot(37.4221, -122.0841, 25f, 10_500L),
        clockInput = ClockAnomalyInput(120.0, 0, 10_000L, 10_000L)
      )
    )

    assertEquals(ThreatLevel.CLEAR, result.threatLevel)
    assertEquals(0, result.jammingScore)
    assertEquals(0, result.spoofingScore)
  }

  @Test
  fun strongAgcDropAndCn0Drop_returnsLikelyJamming() {
    val result = GnssThreatAnalyzer.analyze(
      ThreatAnalysisInput(
        bands = listOf(BandMetric("L1", 1575.42, -20.0, -12.0, 22.0, 4)),
        avgCn0DbHz = 22.0,
        baselineCn0DbHz = 35.0,
        allCn0DbHz = listOf(20.0, 21.0, 23.0, 24.0),
        satCn0Elevations = emptyList(),
        hasPrimaryAgc = true,
        gpsFix = null,
        networkFix = LocationFixSnapshot(37.422, -122.084, 30f, 10_000L),
        clockInput = null
      )
    )

    assertEquals(ThreatLevel.LIKELY_JAMMING, result.threatLevel)
    assertTrue(result.jammingScore >= 55)
    assertEquals(0, result.spoofingScore)
  }

  @Test
  fun gpsNetworkDivergenceAndFlatElevationCn0_returnsPossibleSpoofing() {
    val result = GnssThreatAnalyzer.analyze(
      ThreatAnalysisInput(
        bands = listOf(BandMetric("L1", 1575.42, -12.2, -12.0, 39.0, 8)),
        avgCn0DbHz = 39.0,
        baselineCn0DbHz = 36.0,
        allCn0DbHz = listOf(38.0, 39.0, 39.5, 38.5, 40.0, 39.0),
        satCn0Elevations = listOf(
          SatCn0Elevation(38.5, 10f),
          SatCn0Elevation(39.0, 14f),
          SatCn0Elevation(39.0, 68f),
          SatCn0Elevation(39.5, 75f)
        ),
        hasPrimaryAgc = true,
        gpsFix = LocationFixSnapshot(37.422, -122.084, 5f, 10_000L),
        networkFix = LocationFixSnapshot(37.432, -122.084, 25f, 11_000L), // ~1.1 km away
        clockInput = ClockAnomalyInput(50.0, 0, 10_000L, 10_000L)
      )
    )

    assertEquals(ThreatLevel.POSSIBLE_SPOOFING, result.threatLevel)
    assertTrue(result.spoofingScore >= 60)
    assertTrue((result.gpsNetworkDivergenceM ?: 0f) > 900f)
  }

  @Test
  fun clockDiscontinuityAndTimeOffset_flagsSpoofing() {
    val result = GnssThreatAnalyzer.analyze(
      ThreatAnalysisInput(
        bands = listOf(BandMetric("L1", 1575.42, -12.0, -12.0, 36.0, 6)),
        avgCn0DbHz = 36.0,
        baselineCn0DbHz = 36.0,
        allCn0DbHz = listOf(30.0, 33.0, 36.0, 38.0, 39.0, 40.0),
        satCn0Elevations = emptyList(),
        hasPrimaryAgc = true,
        gpsFix = null,
        networkFix = null,
        clockInput = ClockAnomalyInput(
          driftNanosPerSecond = 8_500.0,
          discontinuityDelta = 1,
          gnssTimeMs = 1_000_000L,
          systemTimeMs = 1_200_000L // 200s offset
        )
      )
    )

    assertEquals(ThreatLevel.POSSIBLE_SPOOFING, result.threatLevel)
    assertTrue(result.spoofingScore >= 60)
  }

  @Test
  fun drivingWithStaleNetworkFix_returnsClear() {
    // Reproduces highway driving (30 m/s) where network fix lags by 6s (~180-200 m behind GPS).
    val result = GnssThreatAnalyzer.analyze(
      ThreatAnalysisInput(
        bands = listOf(BandMetric("L1", 1575.42, -12.0, -12.0, 35.0, 8)),
        avgCn0DbHz = 35.0,
        baselineCn0DbHz = 35.0,
        allCn0DbHz = listOf(26.0, 30.0, 34.0, 38.0, 41.0, 42.0),
        satCn0Elevations = emptyList(),
        hasPrimaryAgc = true,
        gpsFix = LocationFixSnapshot(42.0018, -71.200, 6f, 16_000L, speedMps = 30f), // ~200m north
        networkFix = LocationFixSnapshot(42.0000, -71.200, 73f, 10_000L),
        clockInput = ClockAnomalyInput(10.0, 0, 16_000L, 16_000L)
      )
    )

    assertEquals(ThreatLevel.CLEAR, result.threatLevel)
    assertEquals(0, result.spoofingScore)
  }

  @Test
  fun coarseCellTowerNetworkFix_doesNotFlagPossibleSpoofing() {
    // Reproduces a coarse 400m cell-tower fix ~2.7 km away from accurate GPS.
    val result = GnssThreatAnalyzer.analyze(
      ThreatAnalysisInput(
        bands = listOf(BandMetric("L1", 1575.42, -12.0, -12.0, 35.0, 8)),
        avgCn0DbHz = 35.0,
        baselineCn0DbHz = 35.0,
        allCn0DbHz = listOf(26.0, 30.0, 34.0, 38.0, 41.0, 42.0),
        satCn0Elevations = emptyList(),
        hasPrimaryAgc = true,
        gpsFix = LocationFixSnapshot(42.0403, -71.2438, 7.3f, 10_000L, speedMps = 17.1f),
        networkFix = LocationFixSnapshot(42.0320, -71.2130, 400f, 10_020L),
        clockInput = ClockAnomalyInput(6.0, 0, 10_020L, 10_020L)
      )
    )

    assertEquals(ThreatLevel.ELEVATED, result.threatLevel)
    assertTrue(result.spoofingScore < 45)
  }

  @Test
  fun veryStaleNetworkFix_ignoredForDivergence() {
    val result = GnssThreatAnalyzer.analyze(
      ThreatAnalysisInput(
        bands = listOf(BandMetric("L1", 1575.42, -12.0, -12.0, 35.0, 8)),
        avgCn0DbHz = 35.0,
        baselineCn0DbHz = 35.0,
        allCn0DbHz = listOf(26.0, 30.0, 34.0, 38.0, 41.0, 42.0),
        satCn0Elevations = emptyList(),
        hasPrimaryAgc = true,
        gpsFix = LocationFixSnapshot(42.0050, -71.200, 6f, 22_000L, speedMps = 20f),
        networkFix = LocationFixSnapshot(42.0000, -71.200, 50f, 10_000L), // 12s older
        clockInput = ClockAnomalyInput(10.0, 0, 22_000L, 22_000L)
      )
    )

    assertEquals(ThreatLevel.CLEAR, result.threatLevel)
    assertEquals(0, result.spoofingScore)
  }

  @Test
  fun transientSecondaryBandAgcDip_withNormalL1AndCn0_isElevatedOnly() {
    val result = GnssThreatAnalyzer.analyze(
      ThreatAnalysisInput(
        bands = listOf(
          BandMetric("L1", 1575.42, 20.0, 20.0, 26.0, 12),
          BandMetric("L5", 1176.45, 14.0, 20.0, 24.0, 6)
        ),
        avgCn0DbHz = 25.0,
        baselineCn0DbHz = 25.5,
        allCn0DbHz = listOf(22.0, 24.0, 26.0, 28.0),
        satCn0Elevations = emptyList(),
        hasPrimaryAgc = true,
        gpsFix = null,
        networkFix = null,
        clockInput = null,
        consecutiveSecondaryAgcDropEpochs = 1
      )
    )

    assertEquals(ThreatLevel.ELEVATED, result.threatLevel)
    assertEquals(30, result.jammingScore)
  }

  @Test
  fun sustainedSecondaryBandAgcDip_escalatesToLikelyJamming() {
    val result = GnssThreatAnalyzer.analyze(
      ThreatAnalysisInput(
        bands = listOf(
          BandMetric("L1", 1575.42, 20.0, 20.0, 26.0, 12),
          BandMetric("1207 MHz", 1207.14, 14.0, 20.0, 24.0, 6)
        ),
        avgCn0DbHz = 25.0,
        baselineCn0DbHz = 25.5,
        allCn0DbHz = listOf(22.0, 24.0, 26.0, 28.0),
        satCn0Elevations = emptyList(),
        hasPrimaryAgc = true,
        gpsFix = null,
        networkFix = null,
        clockInput = null,
        consecutiveSecondaryAgcDropEpochs = 3
      )
    )

    assertEquals(ThreatLevel.LIKELY_JAMMING, result.threatLevel)
    assertEquals(55, result.jammingScore)
  }

  @Test
  fun highwayDrivingWithFrozenNetworkCoordinate_doesNotFlagPossibleSpoofing() {
    // Reproduces 2026-12-15 17:10:50 event: GPS moving at 29 m/s (~65 mph) with 5.6 m accuracy,
    // while Network re-emits the same 100 m coordinate with a refreshed timestamp.
    val result = GnssThreatAnalyzer.analyze(
      ThreatAnalysisInput(
        bands = listOf(BandMetric("L1", 1575.42, 20.0, 20.0, 33.0, 12)),
        avgCn0DbHz = 33.0,
        baselineCn0DbHz = 28.0,
        allCn0DbHz = listOf(26.0, 30.0, 33.0, 36.0, 39.0, 41.0),
        satCn0Elevations = listOf(
          SatCn0Elevation(26.0, 12f),
          SatCn0Elevation(28.0, 15f),
          SatCn0Elevation(39.0, 65f),
          SatCn0Elevation(41.0, 72f)
        ),
        hasPrimaryAgc = true,
        gpsFix = LocationFixSnapshot(41.9535, -71.3193, 5.6f, 42_000L, speedMps = 28.8f),
        networkFix = LocationFixSnapshot(
          latitude = 41.9577,
          longitude = -71.2995,
          accuracyM = 100f,
          timestampMs = 39_000L,
          positionTimestampMs = 10_000L // Coordinate has not moved in 32s
        ),
        clockInput = ClockAnomalyInput(12.0, 0, 42_000L, 42_000L)
      )
    )

    assertEquals(ThreatLevel.CLEAR, result.threatLevel)
    assertEquals(0, result.spoofingScore)
  }

  @Test
  fun unreportedZeroElevationSatellites_doNotTriggerFlatElevationSpoofing() {
    // Reproduces 2026-12-17 captures: BeiDou sats with elevDeg=0 (unknown ephemeris) and high C/N0
    // must not be treated as low-elevation satellites matching zenith strength.
    val result = GnssThreatAnalyzer.analyze(
      ThreatAnalysisInput(
        bands = listOf(BandMetric("L1", 1575.42, 20.0, 20.0, 33.5, 12)),
        avgCn0DbHz = 33.5,
        baselineCn0DbHz = 27.9,
        allCn0DbHz = listOf(24.5, 25.0, 35.1, 36.0, 42.3, 47.7),
        satCn0Elevations = listOf(
          SatCn0Elevation(24.5, 11f),
          SatCn0Elevation(25.0, 17f),
          SatCn0Elevation(42.3, 0f),
          SatCn0Elevation(47.7, 0f),
          SatCn0Elevation(35.1, 58f),
          SatCn0Elevation(36.0, 68f)
        ),
        hasPrimaryAgc = true,
        gpsFix = LocationFixSnapshot(41.9713, -71.5083, 5.6f, 10_000L, speedMps = 11.5f),
        networkFix = null,
        clockInput = ClockAnomalyInput(3.7, 0, 10_000L, 10_000L)
      )
    )

    assertEquals(ThreatLevel.CLEAR, result.threatLevel)
    assertEquals(0, result.spoofingScore)
  }
}
