package com.gpsjammer.detector.ui.main

import com.gpsjammer.detector.gnss.BandMetric
import com.gpsjammer.detector.gnss.GnssTelemetryState
import com.gpsjammer.detector.gnss.ThreatLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MainScreenViewModelTest {
  @Test
  fun defaultTelemetryState_startsWaitingWithZeroScores() {
    val state = GnssTelemetryState()
    assertEquals(ThreatLevel.WAITING, state.threatLevel)
    assertEquals(0, state.interferenceScore)
    assertEquals(0, state.jammingScore)
    assertEquals(0, state.spoofingScore)
  }

  @Test
  fun bandMetric_agcDeltaComputedWhenBaselinePresent() {
    val withBaseline = BandMetric("L1", 1575.42, agcDb = -18.5, baselineAgcDb = -12.0, avgCn0DbHz = 28.0, satCount = 5)
    assertEquals(-6.5, withBaseline.agcDeltaDb!!, 0.001)

    val withoutBaseline = BandMetric("L5", 1176.45, agcDb = -10.0, baselineAgcDb = null, avgCn0DbHz = 32.0, satCount = 4)
    assertNull(withoutBaseline.agcDeltaDb)
  }
}
