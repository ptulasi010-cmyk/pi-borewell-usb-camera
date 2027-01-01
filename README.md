# Pi 3B+ Borewell Wireless USB Camera & Android Monitor

End-to-end wireless Borewell / UVC camera inspection system for **Raspberry Pi 3B+** (MacroSilicon / UVC capture card) and **Android** (Moto G57 Power 5G, Galaxy Tab S9 FE, Android 8.0+).

```
[ MacroSilicon / UVC Cam ] ──USB 2.0──▶ [ Raspberry Pi 3B+ ] ══Wi-Fi / Hotspot══▶ [ Android Borewell App ]
  (/dev/video0..5)                       • Multi-Port Flask (:5000, :8080, :80)    • Auto-Probes 5000 / 8080 / 80
                                         • Optical-Flow Depth (ft & m, ±10%)       • Gold Live Depth Badge (0.0 ft)
                                         • Preserved Color Matrix & HSV            • Slide-Out Borewell Controls Drawer
                                         • Pi SD Capture + /system Power           • GPU Display Filters + Auto-AWB
                                         • UDP :5055 Auto-Discovery                • Depth-Stamped MP4 & Snapshots
```

---

## Preserved Borewell Features Integrated into the Android App

1. **Multi-Port Automatic Discovery & Connection (`5000`, `8080`, `80`):**
   - Automatically scans and connects across **Flask `:5000`**, **HTTP `:8080`**, and **Port `:80`** (`/video_feed` and `/stream.mjpg`) via both UDP broadcast (`:5055`) and active HTTP probing—working seamlessly with both your original Flask script and the upgraded `borewell_server.py`.
2. **Optical-Flow Borewell Depth & Telemetry (`GET /telemetry`, `POST /adjust_depth`):**
   - Top-right gold **`0.0 ft`** pill badge (tap to toggle `ft` + `m`), plus a 2×2 live telemetry grid in the **Borewell Controls (`☰`)** slide-out drawer showing **Depth (`m` + `±10%` range)**, **Speed (`m/s`)**, **Pi 3B+ CPU Temp (`°C`)**, and **FPS / Tracked Optical-Flow Points**.
   - Manual depth calibration buttons: **`-10 ft`**, **`-1 ft`**, **`+1 ft`**, **`+10 ft`**, and **`Reset`**.
3. **Preserved Exact Default Color Settings (`GET /get_color`, `POST /set_color`, GPU `ColorMatrix`):**
   - **`● Color Mode` / `○ B&W Mode`** toggle and collapsible **Preserved Sliders** panel matching every parameter:
     - *Pi Backend Color Matrix:* `r_ratio = 0.79`, `g_ratio = 0.95`, `b_ratio = 0.41`, `sat = 1.61`, `hue = 0`
     - *Android GPU Display Filters (`0%` Pi CPU):* `css_bright = 108%`, `css_contrast = 88%`, `css_sat = 110%`, `css_hue = 0°`, `css_sepia = 8%`, `yellow_bal = -19`
   - Also includes **`FILTER: AUTO AWB`** (500 ms smoothed Gray-World white balance + white LED glare guard) and one-tap **Reset Preserved Defaults**.
4. **Offline Borewell Site GPS & EXIF Geotagging (`GPS: ON / LOCKED / OFF`):**
   - Uses your phone/tablet's built-in hardware GNSS/GPS satellite receiver—works **100% offline** in rural field sites even while Wi-Fi is connected to the Raspberry Pi 3B+ Hotspot.
   - Displays live `Latitude / Longitude`, `Altitude (m)`, and `Accuracy (±m)` on the live HUD and inside the **Borewell Site GPS** drawer card, with one-tap **Copy GPS** (copies `GPS + Depth` survey summary) and **Maps Pin** (`geo:` intent).
   - Automatically burns GPS coordinates + Borewell depth onto recorded `.mp4` videos and `.jpg` snapshots, writes standard **EXIF GPS metadata** into `.jpg` headers, and syncs site coordinates to the Pi 3B+ (`POST /set_gps`).
5. **Depth-Stamped Recording & Snapshots + Optional Pi SD Recording:**
   - **Red `RECORD` button:** Hardware-encodes H.264 `.mp4` directly to Android Gallery (`Movies/PiUsbCamera`) with live depth (`ft` / `m`), velocity (`m/s`), GPS coordinates, and timestamp watermarked onto the video, plus optional tandem recording onto the Pi's `/home/pi/captures` (`POST /toggle_record` + `/download/<file>`).
   - **Blue `SNAP` button:** Saves high-resolution `.jpg` snapshots (`borewell_snap_YYYYMMDD_HHMMSS.jpg`) to `Pictures/PiUsbCamera` with live Borewell depth + GPS watermark and EXIF GPS tags.
6. **Raspberry Pi System Power (`POST /system`):**
   - Confirmation-protected **Reboot** and **Shutdown** buttons inside the Borewell Controls drawer.

---

## 1. Raspberry Pi 3B+ Setup

Copy `pi-3b-streamer.tar.gz` to your Raspberry Pi 3B+, plug in your MacroSilicon USB capture card or UVC camera, and run:

```bash
tar -xzf pi-3b-streamer.tar.gz
cd pi-streamer
chmod +x setup_pi.sh pi_hotspot.sh borewell_server.py
./setup_pi.sh
```

`borewell_server.py` starts automatically on boot via `systemd` (`pi-usbcam.service`), listening simultaneously on ports **`5000`**, **`8080`**, and **`80`**!

*(Optional standalone field Wi-Fi Hotspot without a router: `./pi_hotspot.sh "Borewell-Pi3B" "picamera123" bg` -> Pi IP `10.42.0.1`)*

---

## 2. Android App Installation

Install `dist/pi-usb-camera.apk` onto your Android phone or tablet:

```bash
adb install -r dist/pi-usb-camera.apk
```

Open **Pi USB Camera**, tap **Connect Pi -> Scan Wi-Fi** (or enter your Pi's IP—it will automatically detect port `5000`, `8080`, or `80`), and open the top-left **`☰` Borewell Controls** drawer to access telemetry, manual depth offsets, preserved color sliders, and Pi power controls.
