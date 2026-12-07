package com.gpsjammer.detector.ui.main

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import com.gpsjammer.detector.background.RfBurstCaptureService
import com.gpsjammer.detector.data.IncidentStore
import com.gpsjammer.detector.data.RfIncident
import com.gpsjammer.detector.data.WatchdogStatus
import com.gpsjammer.detector.gnss.GnssJammingMonitor
import com.gpsjammer.detector.gnss.GnssTelemetryState
import kotlinx.coroutines.flow.StateFlow

class MainScreenViewModel(application: Application) : AndroidViewModel(application) {
  init {
    IncidentStore.init(application.applicationContext)
  }

  private val monitor = GnssJammingMonitor(application.applicationContext)
  val telemetry: StateFlow<GnssTelemetryState> = monitor.state
  val watchdogStatus: StateFlow<WatchdogStatus> = IncidentStore.watchdogStatus
  val incidents: StateFlow<List<RfIncident>> = IncidentStore.incidents

  fun startMonitoring() {
    monitor.start()
  }

  fun stopMonitoring() {
    monitor.stop()
  }

  fun calibrateBaseline() {
    monitor.calibrateBaselineNow()
  }

  fun resetTrail() {
    monitor.resetTrail()
  }

  fun startManualCapture() {
    monitor.startManualCapture("Manual 30s Capture")
  }

  fun triggerManualBurst() {
    RfBurstCaptureService.trigger(
      context = getApplication<Application>().applicationContext,
      triggerSource = "Manual 25s Burst Test",
      force = true
    )
  }

  fun clearIncidents() {
    IncidentStore.clearIncidents(getApplication<Application>().applicationContext)
  }

  override fun onCleared() {
    super.onCleared()
    monitor.stop()
  }
}
