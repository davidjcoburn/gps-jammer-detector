# GPS Jammer Detector

An Android app (built with Kotlin & Jetpack Compose) that uses raw GNSS receiver telemetry—especially **Automatic Gain Control (AGC)** and dual-frequency **L1/L5 C/N0**—to detect nearby GPS/GNSS jamming, distinguish RF interference from physical obstructions (tunnels/garages), and localize interference hotspots.

Designed and tested on **Google Pixel** hardware (Android 13+ / API 33+, tested on Pixel 11 Pro XL / Android 17).

## Features

- **Real-Time RF Status & Jam/Spoof Scores (`0–100`):** Separates `Jam` and `Spoof` scores to classify conditions into `CLEAR`, `ELEVATED NOISE`, `LIKELY JAMMING`, or `ANOMALY / SPOOFING` with live diagnostic reasons.
- **Multi-Signal Spoofing Detection:** Detects GPS vs. Network (Wi-Fi/cell) location divergence, flat $C/N_0$-vs-elevation profiles (low-elevation satellites matching zenith strength), uniformly high $C/N_0$, and `GnssClock` discontinuities, abnormal drift, or time offsets.
- **Dashcam-Style `.jsonl` Raw Observable Capture & Export:** Maintains a 20-epoch pre-trigger ring buffer and auto-records 30 seconds of raw `GnssClock`, per-band AGC, per-satellite `GnssMeasurement` (C/N0, baseband C/N0, Doppler, ADR, multipath), `GnssStatus`, GPS/Network fixes, and `GnssNavigationMessage` bytes on jamming/spoofing (or manually via **Record 30s**). Exports directly from the Incident Log via **Share .jsonl**.
- **Live Signal History Graph:** 90-second dual-trace sparkline plotting **AGC (dB)** and **Average C/N0 (dB-Hz)**.
- **Dual-Frequency RF Band Breakdown:** Separates AGC, baseline delta, and C/N0 across **L1 (`1575.4 MHz`)**, **L5 (`1176.5 MHz`)**, **L2**, **G1**, and **B1I** to spot single-band vs. broadband jammers.
- **Walk / Drive Interference Locator:** Logs geo-tagged interference samples using GPS with automatic **Network (Wi-Fi/cell) fallback** when GPS lock degrades, calculating a weighted **Peak Zone** with distance (m) and compass bearing (°) from your current position.
- **Zero-Drain Background Watchdog (Google Maps / Android Auto / Waze):**
  - Stays asleep at ~0% GPS battery draw while idle.
  - Watches navigation notifications (`NotificationListenerService`) for *"GPS signal lost"* / *"Searching for GPS"* alerts.
  - Arms `LocationManager.PASSIVE_PROVIDER` while navigation is active (piggybacking on Maps' existing GPS fixes at zero extra power) and triggers if fixes stall for >8 seconds.
  - Wakes for a **25-second raw RF burst**, diagnoses **Likely Jamming** vs. **Tunnel / Obstruction**, posts an alert notification, and saves the event to a persistent **Incident Log**.
- **Built-In Section Help:** Tap any dashboard card (`?` badge) for an explanation of what it measures and expanded RF/GNSS abbreviations.

## How Detection Works

| Condition | AGC Behavior | C/N0 Behavior | Diagnosis |
| :--- | :--- | :--- | :--- |
| **Normal Sky View** | Stable near baseline | 30–45 dB-Hz outdoors | `CLEAR` |
| **Tunnel / Garage / Buildings** | Stable (no RF noise rise) | Drops sharply / sats lost | `TUNNEL / OBSTRUCTION` |
| **RF Jammer Nearby** | **Drops ≥ 5.5–6 dB** (front-end turns gain down) | Drops across visible satellites | `LIKELY JAMMING` |
| **Possible Spoofer** | Normal or mildly affected | Normal/high C/N0 + GPS/Network divergence, flat C/N0-vs-elevation, uniform C/N0 (`>42`, `σ<1.8`), or `GnssClock`/time anomalies | `POSSIBLE SPOOFING` |

> **Note on Locating:** Smartphone GNSS antennas are omnidirectional, so a single stationary reading cannot determine bearing. Moving through the area while logging interference scores builds a weighted **Peak Zone** estimate.

## Requirements

- **Android Device:** Android 13 (API 33) or higher with raw GNSS measurements + AGC support (Pixel devices recommended).
- **Build Environment:**
  - JDK 21 (`JAVA_HOME`)
  - Android SDK (`ANDROID_HOME`) with `platforms/android-36`, `build-tools/36.1.0`, and `platform-tools`

## Build & Deploy

```powershell
# Build the debug APK
.\gradlew.bat assembleDebug

# Install onto a connected device with runtime permissions pre-granted
adb install -r -g app\build\outputs\apk\debug\app-debug.apk

# Launch the app
adb shell am start -n com.gpsjammer.detector/.MainActivity
```

## On-Device Setup

1. **Lock a Clean Baseline:** Step outdoors in a clean area and tap **Lock Baseline**—your reference AGC and C/N0 are saved persistently for both live monitoring and background bursts.
2. **Enable Background Watchdog:**
   - Tap **`! Notif Access`** in the **Background Watchdog** card and enable *GPS Jammer Detector*.
   - Ensure **Location** is set to **Allow all the time** (`Bg Location`) and **Notifications** (`Alerts`) are enabled.
   - Tap **`Test 25s Burst`** to verify background capture, diagnosis notification, and Incident Log persistence.
3. *(Optional)* Enable **Force full GNSS measurements** in Android **Developer options** for continuous un-duty-cycled raw measurements.

## Project Structure

- `app/src/main/kotlin/com/gpsjammer/detector/gnss/GnssJammingMonitor.kt` — Raw `GnssMeasurementsEvent`, `GnssStatus`, `GnssNavigationMessage`, independent GPS/Network tracking, and capture recording
- `app/src/main/kotlin/com/gpsjammer/detector/gnss/GnssThreatAnalyzer.kt` — Pure-Kotlin jamming vs. spoofing scorer (AGC/C/N0, elevation correlation, GPS/Network divergence, `GnssClock` anomalies)
- `app/src/main/kotlin/com/gpsjammer/detector/gnss/JammingModels.kt` — Telemetry, band, history, and hotspot data models
- `app/src/main/kotlin/com/gpsjammer/detector/background/MapsWatchdogListenerService.kt` — Google Maps / Android Auto / Waze notification listener + zero-power `PASSIVE_PROVIDER` stall watchdog
- `app/src/main/kotlin/com/gpsjammer/detector/background/RfBurstCaptureService.kt` — 25-second `location` Foreground Service burst analyzer & alert notifications
- `app/src/main/kotlin/com/gpsjammer/detector/data/IncidentStore.kt` — Persistent JSON incident log and saved baseline store
- `app/src/main/kotlin/com/gpsjammer/detector/data/SignalCaptureRecorder.kt` — 20-epoch ring-buffer `.jsonl` recorder and on-device fingerprint summarizer
- `app/src/main/kotlin/com/gpsjammer/detector/ui/main/MainScreen.kt` — Jetpack Compose RF monitor, sparkline chart, locator, watchdog setup, incident log with `.jsonl` export, and `?` help popovers
