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
}
