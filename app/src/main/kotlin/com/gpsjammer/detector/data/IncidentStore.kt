package com.gpsjammer.detector.data

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

enum class IncidentDiagnosis(val label: String) {
  LIKELY_JAMMING("LIKELY JAMMING"),
  ELEVATED_NOISE("ELEVATED NOISE"),
  OBSTRUCTION_OR_TUNNEL("TUNNEL / OBSTRUCTION"),
  POSSIBLE_SPOOFING("POSSIBLE SPOOFING"),
  CLEAR("CLEAR")
}

data class RfIncident(
  val id: Long,
  val timestampMs: Long,
  val triggerSource: String,
  val diagnosis: IncidentDiagnosis,
  val peakScore: Int,
  val spoofingScore: Int = 0,
  val minAgcDb: Double?,
  val agcDropDb: Double?,
  val minCn0DbHz: Double?,
  val latitude: Double?,
  val longitude: Double?,
  val locationProvider: String?,
  val summary: String,
  val captureFileName: String? = null,
  val fingerprintSummary: String? = null
)

data class WatchdogStatus(
  val listenerConnected: Boolean = false,
  val mapsNavActive: Boolean = false,
  val passiveGpsArmed: Boolean = false,
  val burstRunning: Boolean = false,
  val lastTriggerReason: String? = null,
  val lastTriggerMs: Long = 0L
)

data class SavedBaseline(
  val primaryAgcDb: Double?,
  val cn0DbHz: Double?
)

object IncidentStore {
  private const val PREFS_NAME = "gps_jammer_watchdog_prefs"
  private const val KEY_INCIDENTS = "incidents_json"
  private const val KEY_BASELINE_AGC = "baseline_agc_db"
  private const val KEY_BASELINE_CN0 = "baseline_cn0_dbhz"
  private const val MAX_INCIDENTS = 50

  private val _incidents = MutableStateFlow<List<RfIncident>>(emptyList())
  val incidents: StateFlow<List<RfIncident>> = _incidents.asStateFlow()

  private val _watchdogStatus = MutableStateFlow(WatchdogStatus())
  val watchdogStatus: StateFlow<WatchdogStatus> = _watchdogStatus.asStateFlow()

  @Volatile
  private var initialized = false

  fun init(context: Context) {
    if (initialized) return
    synchronized(this) {
      if (initialized) return
      _incidents.value = loadIncidents(context.applicationContext)
      initialized = true
    }
  }

  fun updateWatchdogStatus(transform: (WatchdogStatus) -> WatchdogStatus) {
    _watchdogStatus.value = transform(_watchdogStatus.value)
  }

  fun saveBaseline(context: Context, agcDb: Double?, cn0DbHz: Double?) {
    val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    val editor = prefs.edit()
    if (agcDb != null && agcDb.isFinite()) {
      editor.putFloat(KEY_BASELINE_AGC, agcDb.toFloat())
    }
    if (cn0DbHz != null && cn0DbHz.isFinite()) {
      editor.putFloat(KEY_BASELINE_CN0, cn0DbHz.toFloat())
    }
    editor.apply()
  }

  fun loadBaseline(context: Context): SavedBaseline {
    val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    val agc = if (prefs.contains(KEY_BASELINE_AGC)) prefs.getFloat(KEY_BASELINE_AGC, 0f).toDouble() else null
    val cn0 = if (prefs.contains(KEY_BASELINE_CN0)) prefs.getFloat(KEY_BASELINE_CN0, 0f).toDouble() else null
    return SavedBaseline(agc, cn0)
  }

  fun addIncident(context: Context, incident: RfIncident) {
    init(context)
    val updated = (listOf(incident) + _incidents.value).take(MAX_INCIDENTS)
    _incidents.value = updated
    persistIncidents(context.applicationContext, updated)
  }

  fun clearIncidents(context: Context) {
    _incidents.value = emptyList()
    val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    prefs.edit().remove(KEY_INCIDENTS).apply()
  }

  private fun persistIncidents(context: Context, list: List<RfIncident>) {
    val arr = JSONArray()
    list.forEach { item ->
      val obj = JSONObject().apply {
        put("id", item.id)
        put("timestampMs", item.timestampMs)
        put("triggerSource", item.triggerSource)
        put("diagnosis", item.diagnosis.name)
        put("peakScore", item.peakScore)
        put("spoofingScore", item.spoofingScore)
        item.minAgcDb?.let { put("minAgcDb", it) }
        item.agcDropDb?.let { put("agcDropDb", it) }
        item.minCn0DbHz?.let { put("minCn0DbHz", it) }
        item.latitude?.let { put("latitude", it) }
        item.longitude?.let { put("longitude", it) }
        item.locationProvider?.let { put("locationProvider", it) }
        put("summary", item.summary)
        item.captureFileName?.let { put("captureFileName", it) }
        item.fingerprintSummary?.let { put("fingerprintSummary", it) }
      }
      arr.put(obj)
    }
    val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    prefs.edit().putString(KEY_INCIDENTS, arr.toString()).apply()
  }

  private fun loadIncidents(context: Context): List<RfIncident> {
    val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    val raw = prefs.getString(KEY_INCIDENTS, null) ?: return emptyList()
    return runCatching {
      val arr = JSONArray(raw)
      buildList {
        for (i in 0 until arr.length()) {
          val obj = arr.getJSONObject(i)
          val diagName = obj.optString("diagnosis", IncidentDiagnosis.CLEAR.name)
          val diagnosis = runCatching { IncidentDiagnosis.valueOf(diagName) }
            .getOrDefault(IncidentDiagnosis.CLEAR)
          add(
            RfIncident(
              id = obj.optLong("id", i.toLong()),
              timestampMs = obj.optLong("timestampMs", 0L),
              triggerSource = obj.optString("triggerSource", "Unknown"),
              diagnosis = diagnosis,
              peakScore = obj.optInt("peakScore", 0),
              spoofingScore = obj.optInt("spoofingScore", 0),
              minAgcDb = if (obj.has("minAgcDb")) obj.getDouble("minAgcDb") else null,
              agcDropDb = if (obj.has("agcDropDb")) obj.getDouble("agcDropDb") else null,
              minCn0DbHz = if (obj.has("minCn0DbHz")) obj.getDouble("minCn0DbHz") else null,
              latitude = if (obj.has("latitude")) obj.getDouble("latitude") else null,
              longitude = if (obj.has("longitude")) obj.getDouble("longitude") else null,
              locationProvider = if (obj.has("locationProvider")) obj.getString("locationProvider") else null,
              summary = obj.optString("summary", ""),
              captureFileName = if (obj.has("captureFileName")) obj.getString("captureFileName") else null,
              fingerprintSummary = if (obj.has("fingerprintSummary")) obj.getString("fingerprintSummary") else null
            )
          )
        }
      }
    }.getOrDefault(emptyList())
  }
}
