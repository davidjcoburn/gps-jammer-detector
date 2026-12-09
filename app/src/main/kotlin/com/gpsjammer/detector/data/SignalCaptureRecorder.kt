package com.gpsjammer.detector.data

import android.content.Context
import android.os.Build
import com.gpsjammer.detector.gnss.ThreatLevel
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

data class CaptureSummary(
  val fileName: String,
  val triggerSource: String,
  val peakJammingScore: Int,
  val peakSpoofingScore: Int,
  val minAgcDb: Double?,
  val maxAgcDropDb: Double?,
  val minCn0DbHz: Double?,
  val maxDivergenceM: Float?,
  val clockDiscontinuities: Int,
  val fingerprintSummary: String,
  val latitude: Double?,
  val longitude: Double?,
  val locationProvider: String?
)

class SignalCaptureRecorder(
  private val context: Context,
  private val onCaptureCompleted: (CaptureSummary) -> Unit = {}
) {
  companion object {
    private const val PRE_TRIGGER_EPOCHS = 20
    private const val PRE_TRIGGER_NAV_MSGS = 40
    private const val DEFAULT_POST_TRIGGER_MS = 30_000L
    private const val AUTO_TRIGGER_COOLDOWN_MS = 60_000L
    private const val CAPTURES_DIR = "captures"

    fun capturesDir(context: Context): File =
      File(context.applicationContext.filesDir, CAPTURES_DIR).apply { mkdirs() }

    fun getCaptureFile(context: Context, fileName: String): File? {
      val file = File(capturesDir(context), fileName)
      return if (file.exists() && file.isFile) file else null
    }
  }

  private val preTriggerEpochs = ArrayDeque<String>(PRE_TRIGGER_EPOCHS)
  private val preTriggerNavMsgs = ArrayDeque<String>(PRE_TRIGGER_NAV_MSGS)

  private var activeWriter: BufferedWriter? = null
  private var activeFileName: String? = null
  private var activeTriggerSource: String = ""
  private var captureEndMs: Long = 0L
  private var lastAutoTriggerMs: Long = 0L
  private var epochsWritten: Int = 0

  // Running stats for on-device fingerprint summary
  private var peakJammingScore = 0
  private var peakSpoofingScore = 0
  private var minAgcDb: Double? = null
  private var worstAgcDropDb: Double? = null
  private var minCn0DbHz: Double? = null
  private var maxDivergenceM: Float? = null
  private var totalDiscontinuities = 0
  private val agcSeries = mutableListOf<Double>()
  private val affectedBands = mutableSetOf<String>()
  private var lastLat: Double? = null
  private var lastLon: Double? = null
  private var lastProvider: String? = null

  val isRecording: Boolean
    get() = activeWriter != null

  val currentEpochCount: Int
    get() = epochsWritten

  var lastCompletedFileName: String? = null
    private set

  @Synchronized
  fun startCapture(
    triggerSource: String,
    hardwareModel: String,
    baselineAgcDb: Double?,
    baselineCn0DbHz: Double?,
    durationMs: Long = DEFAULT_POST_TRIGGER_MS
  ): Boolean {
    if (activeWriter != null) return false
    val now = System.currentTimeMillis()
    val stamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date(now))
    val safeTag = triggerSource
      .lowercase(Locale.US)
      .replace(Regex("[^a-z0-9]+"), "_")
      .trim('_')
      .take(24)
      .ifEmpty { "capture" }
    var fileName = "gnss_${stamp}_${safeTag}.jsonl"
    var file = File(capturesDir(context), fileName)
    var suffix = 1
    while (file.exists()) {
      fileName = "gnss_${stamp}_${suffix}_${safeTag}.jsonl"
      file = File(capturesDir(context), fileName)
      suffix++
    }

    return runCatching {
      val writer = BufferedWriter(FileWriter(file, false))
      val header = JSONObject().apply {
        put("type", "header")
        put("schemaVersion", 1)
        put("capturedAtMs", now)
        put("hardwareModel", hardwareModel)
        put("androidSdk", Build.VERSION.SDK_INT)
        put("triggerSource", triggerSource)
        baselineAgcDb?.let { put("baselineAgcDb", it) }
        baselineCn0DbHz?.let { put("baselineCn0DbHz", it) }
      }
      writer.write(header.toString())
      writer.newLine()

      preTriggerEpochs.forEach { line ->
        writer.write(line)
        writer.newLine()
      }
      preTriggerNavMsgs.forEach { line ->
        writer.write(line)
        writer.newLine()
      }
      writer.flush()

      activeWriter = writer
      activeFileName = fileName
      activeTriggerSource = triggerSource
      captureEndMs = now + durationMs
      epochsWritten = preTriggerEpochs.size
      resetStats()
      true
    }.getOrElse {
      false
    }
  }

  @Synchronized
  fun recordNavMessage(
    tsMs: Long,
    svid: Int,
    type: Int,
    submessageId: Int,
    status: Int,
    data: ByteArray
  ) {
    val hex = data.joinToString("") { "%02x".format(it) }
    val line = JSONObject().apply {
      put("type", "nav_msg")
      put("tsMs", tsMs)
      put("svid", svid)
      put("msgType", type)
      put("submessageId", submessageId)
      put("status", status)
      put("dataHex", hex)
    }.toString()

    if (preTriggerNavMsgs.size >= PRE_TRIGGER_NAV_MSGS) {
      preTriggerNavMsgs.removeFirst()
    }
    preTriggerNavMsgs.addLast(line)

    activeWriter?.let { w ->
      runCatching {
        w.write(line)
        w.newLine()
      }
    }
  }

  @Synchronized
  fun recordEpoch(
    epochJson: String,
    tsMs: Long,
    threatLevel: ThreatLevel,
    jammingScore: Int,
    spoofingScore: Int,
    primaryAgcDb: Double?,
    worstBandAgcDropDb: Double?,
    affectedBandNames: List<String>,
    avgCn0DbHz: Double?,
    divergenceM: Float?,
    discontinuityDelta: Int,
    lat: Double?,
    lon: Double?,
    provider: String?,
    hardwareModel: String,
    baselineAgcDb: Double?,
    baselineCn0DbHz: Double?
  ) {
    if (preTriggerEpochs.size >= PRE_TRIGGER_EPOCHS) {
      preTriggerEpochs.removeFirst()
    }
    preTriggerEpochs.addLast(epochJson)

    // Auto-start capture on live jamming/spoofing transition
    if (activeWriter == null &&
      (threatLevel == ThreatLevel.LIKELY_JAMMING || threatLevel == ThreatLevel.POSSIBLE_SPOOFING) &&
      (tsMs - lastAutoTriggerMs) >= AUTO_TRIGGER_COOLDOWN_MS
    ) {
      lastAutoTriggerMs = tsMs
      startCapture(
        triggerSource = "Auto: ${threatLevel.label}",
        hardwareModel = hardwareModel,
        baselineAgcDb = baselineAgcDb,
        baselineCn0DbHz = baselineCn0DbHz
      )
    }

    val writer = activeWriter ?: return
    runCatching {
      writer.write(epochJson)
      writer.newLine()
      writer.flush()
    }
    epochsWritten++

    peakJammingScore = max(peakJammingScore, jammingScore)
    peakSpoofingScore = max(peakSpoofingScore, spoofingScore)
    primaryAgcDb?.let {
      minAgcDb = if (minAgcDb == null) it else min(minAgcDb!!, it)
      agcSeries.add(it)
    }
    worstBandAgcDropDb?.let {
      worstAgcDropDb = if (worstAgcDropDb == null) it else min(worstAgcDropDb!!, it)
    }
    affectedBands.addAll(affectedBandNames)
    avgCn0DbHz?.let {
      minCn0DbHz = if (minCn0DbHz == null) it else min(minCn0DbHz!!, it)
    }
    divergenceM?.let {
      maxDivergenceM = if (maxDivergenceM == null) it else max(maxDivergenceM!!, it)
    }
    if (discontinuityDelta > 0) {
      totalDiscontinuities += discontinuityDelta
    }
    if (lat != null && lon != null) {
      lastLat = lat
      lastLon = lon
      lastProvider = provider
    }

    if (tsMs >= captureEndMs) {
      finalizeActiveCapture()
    }
  }

  @Synchronized
  fun stopAndFinalizeIfRecording() {
    if (activeWriter != null) {
      finalizeActiveCapture()
    }
  }

  private fun finalizeActiveCapture() {
    val writer = activeWriter ?: return
    val fileName = activeFileName ?: return
    runCatching {
      writer.flush()
      writer.close()
    }
    activeWriter = null
    activeFileName = null
    lastCompletedFileName = fileName

    val summaryText = buildFingerprintSummary()
    val summary = CaptureSummary(
      fileName = fileName,
      triggerSource = activeTriggerSource,
      peakJammingScore = peakJammingScore,
      peakSpoofingScore = peakSpoofingScore,
      minAgcDb = minAgcDb,
      maxAgcDropDb = worstAgcDropDb,
      minCn0DbHz = minCn0DbHz,
      maxDivergenceM = maxDivergenceM,
      clockDiscontinuities = totalDiscontinuities,
      fingerprintSummary = summaryText,
      latitude = lastLat,
      longitude = lastLon,
      locationProvider = lastProvider
    )
    onCaptureCompleted(summary)
  }

  private fun buildFingerprintSummary(): String {
    val parts = mutableListOf<String>()
    if (affectedBands.isNotEmpty()) {
      parts.add("Bands: ${affectedBands.sorted().joinToString("/")}")
    }
    worstAgcDropDb?.let {
      if (it <= -2.5) parts.add("AGC ${"%+.1f".format(it)} dB")
    }
    // Check AGC oscillation (swept/chirp jammer hint): > 2 dB swing across consecutive epochs
    if (agcSeries.size >= 6) {
      val swings = agcSeries.zipWithNext { a, b -> abs(b - a) }
      val bigSwings = swings.count { it >= 2.0 }
      if (bigSwings >= 3) {
        parts.add("AGC oscillating (${bigSwings}x >=2dB steps, possible swept jammer)")
      }
    }
    maxDivergenceM?.let {
      if (it > 150f) parts.add("GPS/Net offset ${it.toInt()} m")
    }
    if (totalDiscontinuities > 0) {
      parts.add("Clock resets: $totalDiscontinuities")
    }
    return if (parts.isEmpty()) {
      "$epochsWritten epochs captured"
    } else {
      "${parts.joinToString(" • ")} ($epochsWritten epochs)"
    }
  }

  private fun resetStats() {
    peakJammingScore = 0
    peakSpoofingScore = 0
    minAgcDb = null
    worstAgcDropDb = null
    minCn0DbHz = null
    maxDivergenceM = null
    totalDiscontinuities = 0
    agcSeries.clear()
    affectedBands.clear()
    lastLat = null
    lastLon = null
    lastProvider = null
  }
}
