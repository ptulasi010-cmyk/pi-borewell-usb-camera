# Pi 3B+ Wireless USB/UVC Camera & Android Monitor

End-to-end wireless USB/UVC camera streaming system tailored for **Raspberry Pi 3B+** and **Android**, inspired by the *USB Camera* Android app—without ads, third-party trackers, or OTG cable tether limitations on your phone.

```
[ USB / UVC Webcam ] ──USB 2.0──▶ [ Raspberry Pi 3B+ ] ══Wi-Fi / Hotspot══▶ [ Android App ]
  (or HDMI Capture /               • Zero-reencode MJPEG (:8080)             • Auto-Discovery (UDP :5055)
   Pi CSI Camera)                  • HW H.264 RTSP (:8554)                   • Live Low-Latency Monitor
                                   • V4L2 Remote Controls                    • Hardware H.264 MP4 Recording
                                   • UDP Auto-Discovery                      • JPEG Snapshots & SBS FPV View
```

---

## Project Layout

- **`pi-streamer/`** — Raspberry Pi 3B+ wireless streaming & discovery daemon
  - `server.py` — Multi-client `TCP_NODELAY` MJPEG server (`/stream.mjpg`), instant full-res snapshot grabber (`/snapshot.jpg`), live Pi 3B+ telemetry (`/api/status`), V4L2 hardware reconfiguration (`/api/config`), and UDP LAN broadcast discovery responder (`:5055`). Uses zero-reencode V4L2 MJPEG passthrough (`<5%` Pi 3B+ CPU at 720p30/1080p30).
  - `start_rtsp.sh` & `mediamtx.yml` — Hardware-accelerated H.264 RTSP publisher using either the webcam's native H.264 UVC stream or the Pi 3B+'s VideoCore IV hardware encoder (`h264_v4l2m2m`) via MediaMTX (`rtsp://<pi-ip>:8554/cam`).
  - `setup_pi.sh` — One-command installer & `systemd` service setup for Raspberry Pi OS (Bookworm / Bullseye).
  - `pi_hotspot.sh` — Optional Wi-Fi Access Point helper (`10.42.0.1`) so your Android phone connects directly to the Pi 3B+ outdoors without a router.
- **`android-app/`** — Native Android application (Kotlin, Jetpack Compose, AndroidX Media3 RTSP, Hardware `MediaCodec` MP4 Recorder)
  - Automatic Wi-Fi / Hotspot Pi 3B+ discovery
  - Dual streaming engines: **Low-Latency MJPEG** (`:8080/stream.mjpg`) and **Low-Latency H.264 RTSP** (`:8554/cam`)
  - **GPU-Accelerated Auto-AWB & Borewell Preset (`0%` Pi 3B+ CPU cost):** Cycles between `AWB: AUTO` (500 ms smoothed Gray-World white balance + white LED hotspot glare guard on a 16×16 downsample), `AWB: BOREWELL` (manual preset neutralizing warm IR-less red/orange cast & LED glare), and `AWB: OFF` across MJPEG preview, SBS FPV view, Android 12+ RTSP `RenderEffect`, JPEG snapshots, and H.264 MP4 recordings
  - **Record Video (`.mp4`)** saved to `Movies/PiUsbCamera` and **Capture Snapshot (`.jpg`)** saved to `Pictures/PiUsbCamera`
  - Pinch-to-zoom (`1x–5x`), pan, `90°` rotation, horizontal mirror, Side-by-Side (SBS / FPV goggle) mode, rule-of-thirds grid, timestamp watermark, and remote Pi V4L2 resolution/FPS/brightness/contrast controls.

---

## 1. Raspberry Pi 3B+ Setup

1. Plug your USB/UVC webcam (or USB HDMI capture card) into one of the Pi 3B+'s 4 USB Type-A ports.
2. Copy the `pi-streamer/` directory to your Raspberry Pi 3B+ and run the installer:

```bash
cd pi-streamer
chmod +x setup_pi.sh pi_hotspot.sh start_rtsp.sh server.py
./setup_pi.sh
```

This installs `ffmpeg` and `v4l-utils`, downloads `mediamtx` for H.264 RTSP, and enables `pi-usbcam.service` on boot.

### Optional: Direct Phone-to-Pi Wi-Fi Hotspot (No Router Needed)
Because the Raspberry Pi 3B+ features dual-band `802.11ac` Wi-Fi (`CYW43455`), you can turn it into a standalone wireless camera transmitter:

```bash
# 2.4GHz hotspot (longest range):
./pi_hotspot.sh "Pi3B-USBCam" "picamera123" bg

# Or 5GHz hotspot (highest throughput & lowest Wi-Fi interference):
./pi_hotspot.sh "Pi3B-USBCam-5G" "picamera123" a
```

Connect your Android phone to that Wi-Fi SSID—the Pi 3B+ will always be reachable at `10.42.0.1` (`http://10.42.0.1:8080/stream.mjpg` and `rtsp://10.42.0.1:8554/cam`).

### Pi 3B+ Hardware Tips (Avoiding Flicker & Disconnects)
- **Power Supply:** Use a genuine **5V / 2.5A+** power supply on the Pi 3B+. High-draw USB HDMI capture cards or 4K webcams can trigger under-voltage (`vcgencmd get_throttled`) and frame drops on weak cables.
- **USB 2.0 Bandwidth:** All 4 USB ports on the Pi 3B+ share a single 480 Mbps USB 2.0 root hub (`LAN7515`). `1280x720 @ 30fps` or `1920x1080 @ 30fps` in **MJPEG** or native **H.264** fits comfortably (`~15–40 Mbps`) with minimal CPU load.

---

## 2. Android App Setup & Build

### Install Prebuilt Debug APK
Transfer `android-app/app/build/outputs/apk/debug/app-debug.apk` to your Android phone (Android 8.0 / API 26+) and open it to install, or install via ADB:

```bash
adb install -r android-app/app/build/outputs/apk/debug/app-debug.apk
```

### Build from Source
Open `android-app/` in **Android Studio** or build from the command line:

```bash
cd android-app
./gradlew assembleDebug
```

---

## 3. Using the App

1. Ensure your Android phone and Raspberry Pi 3B+ are on the same Wi-Fi network (or connected to the Pi's Wi-Fi hotspot).
2. Open **Pi USB Camera** and tap **Discover & Connect Pi 3B+ -> Scan Wi-Fi**.
3. Tap **Connect MJPEG (:8080)** for ultra-low-latency frame-by-frame UVC MJPEG monitoring, or **RTSP H.264 (:8554)** for bandwidth-efficient H.264 streaming.
4. Use the bottom dock to:
   - Tap the **teal camera button** to save a full-resolution `.jpg` snapshot to `Pictures/PiUsbCamera`.
   - Tap the **center video shutter** to record hardware-encoded H.264 `.mp4` video to `Movies/PiUsbCamera`.
   - Tap **Pi Cam** to remotely switch the Pi 3B+'s capture resolution (`640×480`, `1280×720`, `1920×1080`), framerate, or V4L2 brightness/contrast.
