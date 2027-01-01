#!/usr/bin/env python3
"""
Raspberry Pi 3B+ Borewell Camera Server (Preserved Optical-Flow + Color Matrix Edition)
=======================================================================================
Preserves all original MacroSilicon USB capture, Lucas-Kanade optical-flow depth tracking,
exact default color settings (color_cfg), Pi recording/snapshot routes, and power controls,
while serving across ports (5000 & 8080, plus optional port 80 when run as root) and
replying to UDP :5055 discovery for the companion Android app.
"""

import argparse
import json
import os
import shutil
import socket
import subprocess
import threading
import time
from datetime import datetime

import cv2
import numpy as np
from flask import Flask, Response, jsonify, render_template_string, request, send_file
from werkzeug.serving import make_server

app = Flask(__name__)

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
DIST_DIR = os.path.abspath(os.path.join(SCRIPT_DIR, "..", "dist"))
DEFAULT_SAVE_DIR = "/home/pi/captures" if os.path.isdir("/home/pi") else os.path.join(SCRIPT_DIR, "captures")
SAVE_DIR = os.environ.get("BOREWELL_SAVE_DIR", DEFAULT_SAVE_DIR)
os.makedirs(SAVE_DIR, exist_ok=True)

DISCOVERY_PORT = 5055
DISCOVERY_MAGIC = b"PI_USBCAM_DISCOVER"

state_lock = threading.Lock()
latest_frame = None
latest_jpeg = None
camera_connected = False
recording = False
video_writer = None
record_filename = None
smoothed_fps = 15.0

PIXELS_PER_METER = 100.0  # Calibrate during field test
TOLERANCE = 0.10          # ±10% range
total_px = 0.0
manual_offset_ft = 0.0

# Preserved exact default color settings
DEFAULT_COLOR_CFG = {
    "color_mode": True,      # True = Color, False = B&W
    "r_ratio": 0.79,
    "g_ratio": 0.95,
    "b_ratio": 0.41,
    "sat": 1.61,
    "hue": 0.0,
    "css_bright": 108.0,
    "css_contrast": 88.0,
    "css_sat": 110.0,
    "css_hue": 0.0,
    "css_sepia": 8.0,
    "yellow_bal": -19.0,
}
color_cfg = DEFAULT_COLOR_CFG.copy()

telemetry = {
    "depth_m": 0.0,
    "depth_ft": 0.0,
    "min_depth_m": 0.0,
    "max_depth_m": 0.0,
    "velocity_mps": 0.0,
    "fps": 0.0,
    "tracked_points": 0,
    "cpu_temp_c": 0.0,
    "recording": False,
    "camera_connected": False,
    "status": "Searching camera...",
}


def get_primary_ip() -> str:
    try:
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
            s.connect(("10.255.255.255", 1))
            return s.getsockname()[0]
    except OSError:
        return "127.0.0.1"


def get_cpu_temp() -> float:
    try:
        with open("/sys/class/thermal/thermal_zone0/temp", "r", encoding="utf-8") as f:
            return round(int(f.read().strip()) / 1000.0, 1)
    except Exception:
        return 0.0


def apply_color_matrix(frame: np.ndarray, cfg: dict) -> np.ndarray:
    if not cfg["color_mode"]:
        gray = cv2.cvtColor(frame, cv2.COLOR_BGR2GRAY)
        return cv2.cvtColor(gray, cv2.COLOR_GRAY2BGR)

    # Apply BGR ratios (Color Matrix)
    f = frame.astype(np.float32)
    f[:, :, 0] *= float(cfg["b_ratio"])
    f[:, :, 1] *= float(cfg["g_ratio"])
    f[:, :, 2] *= float(cfg["r_ratio"])
    f = np.clip(f, 0, 255).astype(np.uint8)

    # Apply HSV Saturation and Hue
    hsv = cv2.cvtColor(f, cv2.COLOR_BGR2HSV).astype(np.float32)
    hsv[:, :, 0] = (hsv[:, :, 0] + float(cfg["hue"])) % 180.0
    hsv[:, :, 1] = np.clip(hsv[:, :, 1] * float(cfg["sat"]), 0, 255)
    return cv2.cvtColor(hsv.astype(np.uint8), cv2.COLOR_HSV2BGR)


def open_capture_card():
    for idx in range(6):
        dev_path = f"/dev/video{idx}"
        if not os.path.exists(dev_path):
            continue
        cap = cv2.VideoCapture(idx, cv2.CAP_V4L2)
        if cap.isOpened():
            cap.set(cv2.CAP_PROP_FOURCC, cv2.VideoWriter_fourcc(*"MJPG"))
            cap.set(cv2.CAP_PROP_FRAME_WIDTH, 640)
            cap.set(cv2.CAP_PROP_FRAME_HEIGHT, 480)
            ret, frame = cap.read()
            if ret and frame is not None and frame.size > 0:
                print(f"[INFO] Opened USB capture card on /dev/video{idx}", flush=True)
                return cap, idx
            cap.release()
    return None, -1


def camera_loop():
    """Single background thread owning the MacroSilicon / UVC USB capture card."""
    global latest_frame, latest_jpeg, camera_connected, total_px, smoothed_fps

    feature_params = dict(maxCorners=80, qualityLevel=0.3, minDistance=7, blockSize=7)
    lk_params = dict(
        winSize=(15, 15),
        maxLevel=2,
        criteria=(cv2.TERM_CRITERIA_EPS | cv2.TERM_CRITERIA_COUNT, 10, 0.03),
    )

    while True:
        cap, dev_idx = open_capture_card()
        if cap is None:
            with state_lock:
                camera_connected = False
                latest_frame = None
                latest_jpeg = None
                telemetry["camera_connected"] = False
                telemetry["fps"] = 0.0
                telemetry["tracked_points"] = 0
                telemetry["cpu_temp_c"] = get_cpu_temp()
                telemetry["status"] = "No USB Camera Found"
            time.sleep(1.5)
            continue

        ret, old_frame = cap.read()
        if not ret or old_frame is None:
            cap.release()
            time.sleep(1.0)
            continue

        old_gray = cv2.cvtColor(old_frame, cv2.COLOR_BGR2GRAY)
        p0 = cv2.goodFeaturesToTrack(old_gray, mask=None, **feature_params)
        prev_time = time.time()

        while True:
            ret, raw_frame = cap.read()
            if not ret or raw_frame is None:
                with state_lock:
                    camera_connected = False
                    latest_jpeg = None
                    telemetry["camera_connected"] = False
                    telemetry["status"] = "Signal Lost - Reconnecting..."
                break

            now = time.time()
            dt = max(now - prev_time, 1e-4)
            fps = 1.0 / dt
            prev_time = now

            frame_gray = cv2.cvtColor(raw_frame, cv2.COLOR_BGR2GRAY)

            if p0 is None or len(p0) < 10:
                p0 = cv2.goodFeaturesToTrack(old_gray, mask=None, **feature_params)

            velocity_mps = 0.0
            tracked = 0
            tracked_pts = []

            if p0 is not None:
                p1, st, _ = cv2.calcOpticalFlowPyrLK(old_gray, frame_gray, p0, None, **lk_params)
                if p1 is not None:
                    good_new = p1[st == 1]
                    good_old = p0[st == 1]
                    tracked = len(good_new)

                    dy_list = []
                    for new, old in zip(good_new, good_old):
                        a, b = new.ravel()
                        c, d = old.ravel()
                        dy_list.append(b - d)
                        tracked_pts.append((int(a), int(b)))

                    if dy_list:
                        median_dy = float(np.median(dy_list))
                        if abs(median_dy) > 1.0:
                            with state_lock:
                                total_px = max(0.0, total_px + median_dy)
                            velocity_mps = (median_dy / PIXELS_PER_METER) / dt

                    p0 = good_new.reshape(-1, 1, 2)

            with state_lock:
                cfg_copy = color_cfg.copy()
                smoothed_fps = (0.85 * smoothed_fps) + (0.15 * fps)
                base_depth_m = total_px / PIXELS_PER_METER
                est_ft = max(0.0, (base_depth_m * 3.28084) + manual_offset_ft)
                est_m = est_ft / 3.28084
                min_d = est_m * (1.0 - TOLERANCE)
                max_d = est_m * (1.0 + TOLERANCE)
                is_rec = recording
                camera_connected = True

                telemetry.update(
                    {
                        "depth_m": round(est_m, 2),
                        "depth_ft": round(est_ft, 1),
                        "min_depth_m": round(min_d, 2),
                        "max_depth_m": round(max_d, 2),
                        "velocity_mps": round(velocity_mps, 3),
                        "fps": round(smoothed_fps, 1),
                        "tracked_points": tracked,
                        "cpu_temp_c": get_cpu_temp(),
                        "recording": is_rec,
                        "camera_connected": True,
                        "status": f"Live (/dev/video{dev_idx})",
                    }
                )

            frame = apply_color_matrix(raw_frame, cfg_copy)
            for pt in tracked_pts:
                cv2.circle(frame, pt, 3, (0, 255, 0), -1)

            ok, buffer = cv2.imencode(".jpg", frame, [int(cv2.IMWRITE_JPEG_QUALITY), 75])

            with state_lock:
                latest_frame = frame.copy()
                if ok:
                    latest_jpeg = buffer.tobytes()
                if recording and video_writer is not None:
                    video_writer.write(frame)

            old_gray = frame_gray.copy()

        cap.release()
        time.sleep(1.0)


def generate_frames():
    """Streams live encoded JPEG frames with Content-Length headers when camera is connected."""
    while True:
        with state_lock:
            is_conn = camera_connected
            frame_bytes = latest_jpeg
        if not is_conn or frame_bytes is None:
            break
        header = (
            b"--frame\r\n"
            b"Content-Type: image/jpeg\r\n"
            + f"Content-Length: {len(frame_bytes)}\r\n\r\n".encode("ascii")
        )
        yield header + frame_bytes + b"\r\n"
        time.sleep(0.03)


@app.route("/telemetry")
def get_telemetry():
    with state_lock:
        return jsonify(telemetry)


@app.route("/api/status")
def api_status_compat():
    """Unified status endpoint combining Borewell telemetry and stream metadata."""
    ip = get_primary_ip()
    port = request.host.split(":")[1] if ":" in request.host else "5000"
    apk_exists = os.path.isfile(os.path.join(DIST_DIR, "pi-usb-camera.apk"))
    with state_lock:
        data = dict(telemetry)
        data.update(
            {
                "hostname": socket.gethostname(),
                "ip": ip,
                "http_port": int(port),
                "camera_name": telemetry["status"],
                "device": "/dev/video0",
                "backend": "borewell-optical-flow",
                "width": 640,
                "height": 480,
                "fps_target": 30,
                "fps_actual": telemetry["fps"],
                "mjpeg_url": f"http://{ip}:{port}/video_feed",
                "snapshot_url": f"http://{ip}:{port}/snapshot",
                "apk_available": apk_exists,
                "color": dict(color_cfg),
            }
        )
    return jsonify(data)


@app.route("/get_color")
def get_color():
    with state_lock:
        return jsonify(color_cfg)


@app.route("/set_color", methods=["POST"])
def set_color():
    data = request.get_json(silent=True) or {}
    with state_lock:
        if data.get("reset"):
            color_cfg.update(DEFAULT_COLOR_CFG)
        for k in color_cfg:
            if k in data:
                if k == "color_mode":
                    color_cfg[k] = bool(data[k])
                else:
                    color_cfg[k] = float(data[k])
        return jsonify({"ok": True, "color": dict(color_cfg)})


@app.route("/adjust_depth", methods=["POST"])
def adjust_depth():
    global total_px, manual_offset_ft
    data = request.get_json(silent=True) or {}
    action = data.get("action")
    with state_lock:
        if action == "reset":
            total_px = 0.0
            manual_offset_ft = 0.0
        elif action == "delta":
            delta_ft = float(data.get("ft", 0.0))
            manual_offset_ft += delta_ft
        base_depth_m = total_px / PIXELS_PER_METER
        est_ft = max(0.0, (base_depth_m * 3.28084) + manual_offset_ft)
        est_m = est_ft / 3.28084
        telemetry["depth_ft"] = round(est_ft, 1)
        telemetry["depth_m"] = round(est_m, 2)
        telemetry["min_depth_m"] = round(est_m * (1.0 - TOLERANCE), 2)
        telemetry["max_depth_m"] = round(est_m * (1.0 + TOLERANCE), 2)
        cur_ft = telemetry["depth_ft"]
        cur_m = telemetry["depth_m"]
    return jsonify({"ok": True, "depth_ft": cur_ft, "depth_m": cur_m})


@app.route("/set_gps", methods=["POST"])
def set_gps():
    data = request.get_json(silent=True) or {}
    if "lat" not in data or "lon" not in data:
        return jsonify({"ok": False, "error": "Missing lat/lon"}), 400
    with state_lock:
        telemetry["gps_lat"] = round(float(data["lat"]), 6)
        telemetry["gps_lon"] = round(float(data["lon"]), 6)
        if "alt_m" in data and data["alt_m"] is not None:
            telemetry["gps_alt_m"] = round(float(data["alt_m"]), 1)
        if "acc_m" in data and data["acc_m"] is not None:
            telemetry["gps_acc_m"] = round(float(data["acc_m"]), 1)
    return jsonify({"ok": True})


@app.route("/snapshot", methods=["GET", "POST"])
@app.route("/snapshot.jpg", methods=["GET"])
def snapshot():
    with state_lock:
        if not camera_connected or latest_frame is None:
            return jsonify({"ok": False, "error": "No live camera frame available"}), 503
        ok, buf = cv2.imencode(".jpg", latest_frame, [int(cv2.IMWRITE_JPEG_QUALITY), 92])
    if not ok:
        return jsonify({"ok": False, "error": "Encode failed"}), 500
    fname = f"borewell_snap_{datetime.now().strftime('%Y%m%d_%H%M%S')}.jpg"
    return Response(
        buf.tobytes(),
        mimetype="image/jpeg",
        headers={"Content-Disposition": f'attachment; filename="{fname}"'},
    )


@app.route("/toggle_record", methods=["POST"])
def toggle_record():
    global recording, video_writer, record_filename
    with state_lock:
        if not recording:
            if not camera_connected or latest_frame is None:
                return jsonify({"ok": False, "error": "No live camera frame"}), 400
            h, w = latest_frame.shape[:2]
            record_filename = f"rec_{datetime.now().strftime('%Y%m%d_%H%M%S')}.mp4"
            path = os.path.join(SAVE_DIR, record_filename)
            fourcc = cv2.VideoWriter_fourcc(*"mp4v")
            rec_fps = max(5.0, min(30.0, round(smoothed_fps, 1)))
            video_writer = cv2.VideoWriter(path, fourcc, rec_fps, (w, h))
            recording = True
            telemetry["recording"] = True
            return jsonify({"ok": True, "recording": True, "file": record_filename})
        else:
            recording = False
            telemetry["recording"] = False
            if video_writer is not None:
                video_writer.release()
                video_writer = None
            return jsonify({"ok": True, "recording": False, "file": record_filename})


@app.route("/download/<fname>")
def download_file(fname):
    safe_name = os.path.basename(fname)
    # Serve packaged Android APK or Pi tarball if requested
    dist_candidate = os.path.join(DIST_DIR, safe_name)
    if safe_name in ("pi-usb-camera.apk", "pi-3b-streamer.tar.gz") and os.path.isfile(dist_candidate):
        return send_file(dist_candidate, as_attachment=True, download_name=safe_name)

    path = os.path.join(SAVE_DIR, safe_name)
    if not os.path.exists(path):
        return "File not found", 404
    try:
        return send_file(path, as_attachment=True, download_name=safe_name)
    finally:
        def cleanup(p):
            time.sleep(300)
            if os.path.exists(p):
                os.remove(p)

        threading.Thread(target=cleanup, args=(path,), daemon=True).start()


@app.route("/system", methods=["POST"])
def system_power():
    data = request.get_json(silent=True) or {}
    action = data.get("action")
    if action == "reboot":
        threading.Thread(
            target=lambda: (time.sleep(1), subprocess.run(["sudo", "reboot"], check=False)),
            daemon=True,
        ).start()
        return jsonify({"ok": True, "msg": "Rebooting Raspberry Pi..."})
    elif action == "shutdown":
        threading.Thread(
            target=lambda: (time.sleep(1), subprocess.run(["sudo", "shutdown", "-h", "now"], check=False)),
            daemon=True,
        ).start()
        return jsonify({"ok": True, "msg": "Shutting down Raspberry Pi..."})
    return jsonify({"ok": False, "error": "Invalid action"}), 400


@app.route("/video_feed")
@app.route("/stream.mjpg")
def video_feed():
    with state_lock:
        is_conn = camera_connected and latest_jpeg is not None
    if not is_conn:
        return jsonify({"ok": False, "error": "Waiting for USB camera connection"}), 503
    return Response(generate_frames(), mimetype="multipart/x-mixed-replace; boundary=frame")


@app.route("/")
def index():
    return render_template_string(BOREWELL_HTML)


BOREWELL_HTML = """<!DOCTYPE html>
<html>
<head>
  <meta charset="utf-8">
  <meta name="viewport" content="width=device-width, initial-scale=1, maximum-scale=1, user-scalable=no">
  <title>Borewell Cam</title>
  <style>
    * { box-sizing: border-box; -webkit-tap-highlight-color: transparent; }
    body {
      margin: 0; background: #000; color: #eee;
      font-family: system-ui, -apple-system, sans-serif;
      overflow: hidden; touch-action: manipulation;
    }
    .video-container {
      position: relative; width: 100vw; height: 100vh; height: 100dvh;
      display: flex; align-items: center; justify-content: center; background: #000;
    }
    #stream-img { width: 100%; height: 100%; object-fit: contain; display: none; }
    .waiting-msg {
      text-align: center; padding: 28px; max-width: 420px; color: #aaa;
    }
    .waiting-msg h3 { color: #ffd54f; margin: 0 0 8px; }
    .apk-bar {
      margin-top: 16px; display: flex; gap: 10px; justify-content: center; flex-wrap: wrap;
    }
    .apk-link {
      background: #00e5ff; color: #041f26; text-decoration: none; font-weight: bold;
      padding: 8px 14px; border-radius: 999px; font-size: 0.82rem;
    }
    .apk-link.sec { background: #263238; color: #eee; border: 1px solid #455a64; }
    .menu-btn {
      position: fixed; top: 12px; left: 12px; z-index: 20;
      width: 42px; height: 42px; border-radius: 50%;
      border: 1px solid rgba(255,255,255,0.25);
      background: rgba(20,20,20,0.75); color: #fff;
      font-size: 20px; cursor: pointer; display: flex;
      align-items: center; justify-content: center;
    }
    .depth-badge {
      position: fixed; top: 14px; right: 14px; z-index: 15;
      background: rgba(0, 0, 0, 0.72); border: 1.5px solid #ffd54f;
      color: #ffd54f; padding: 5px 12px; border-radius: 18px;
      font-weight: bold; font-size: 1rem;
    }
    .toast {
      position: fixed; top: 64px; left: 50%; transform: translateX(-50%);
      background: rgba(0,0,0,0.85); color: #80e27e; padding: 6px 14px;
      border-radius: 14px; font-size: 0.85rem; z-index: 25;
      display: none; border: 1px solid #333; white-space: nowrap;
    }
    .bottom-bar {
      position: fixed; bottom: max(20px, env(safe-area-inset-bottom)); left: 0; right: 0;
      display: flex; justify-content: center; gap: 36px; z-index: 15;
    }
    .action-wrap { display: flex; flex-direction: column; align-items: center; gap: 4px; }
    .circle-btn {
      width: 62px; height: 62px; border-radius: 50%;
      border: 3px solid rgba(255,255,255,0.85);
      color: #fff; font-size: 22px; cursor: pointer;
      box-shadow: 0 4px 12px rgba(0,0,0,0.6);
      display: flex; align-items: center; justify-content: center;
    }
    .btn-rec { background: #e53935; }
    .btn-rec.active { background: #b71c1c; border-color: #ff8a80; }
    .btn-snap { background: #039be5; }
    .btn-lbl { font-size: 0.72rem; font-weight: bold; letter-spacing: 0.5px; text-shadow: 0 1px 4px #000; }

    .drawer {
      position: fixed; top: 0; left: -320px; width: 306px; height: 100vh; height: 100dvh;
      background: rgba(18, 18, 22, 0.96); border-right: 1px solid #333;
      z-index: 30; transition: left 0.25s ease; overflow-y: auto; padding: 14px;
    }
    .drawer.open { left: 0; }
    .drawer-header {
      display: flex; justify-content: space-between; align-items: center;
      border-bottom: 1px solid #333; padding-bottom: 8px; margin-bottom: 12px;
    }
    .drawer-title { font-weight: bold; font-size: 1rem; color: #00e5ff; }
    .close-btn { background: none; border: none; color: #fff; font-size: 22px; cursor: pointer; }
    .sec-title {
      font-size: 0.72rem; color: #999; text-transform: uppercase;
      letter-spacing: 1px; margin: 12px 0 6px; font-weight: bold;
    }
    .telemetry-grid { display: grid; grid-template-columns: 1fr 1fr; gap: 6px; }
    .t-card {
      background: #222; padding: 7px; border-radius: 8px; border: 1px solid #333; text-align: center;
    }
    .t-lbl { font-size: 0.68rem; color: #aaa; }
    .t-val { font-size: 0.95rem; font-weight: bold; color: #00e5ff; }
    .btn-row { display: flex; gap: 6px; }
    .d-btn {
      flex: 1; padding: 8px 6px; border: none; border-radius: 8px;
      background: #2e3440; color: #fff; font-weight: bold; font-size: 0.8rem; cursor: pointer;
    }
    .d-btn:active { opacity: 0.8; }
    .btn-color { width: 100%; background: #2e7d32; margin-bottom: 6px; }
    .btn-color.bw { background: #546e7a; }
    .btn-toggle-sliders { width: 100%; background: #37474f; margin-bottom: 8px; }
    .slider-box { display: none; background: #16161a; padding: 8px; border-radius: 8px; border: 1px solid #2c2c34; }
    .slider-box.show { display: block; }
    .s-row { margin-bottom: 6px; }
    .s-head { display: flex; justify-content: space-between; font-size: 0.74rem; color: #ccc; }
    input[type=range] { width: 100%; accent-color: #00e5ff; }
    .btn-reboot { background: #ef6c00; }
    .btn-shutdown { background: #c62828; }
  </style>
</head>
<body>
  <button class="menu-btn" onclick="toggleDrawer()">☰</button>
  <div class="depth-badge" id="badge-ft">0.0 ft</div>
  <div class="toast" id="toast"></div>

  <div class="video-container">
    <div class="waiting-msg" id="waiting-msg">
      <h3>Waiting for MacroSilicon / USB Camera</h3>
      <p>Connect your USB capture card or UVC camera to the Raspberry Pi 3B+. The live stream will appear automatically as soon as video signal is detected.</p>
      <div class="apk-bar">
        <a class="apk-link" href="/download/pi-usb-camera.apk">Download Android App (.apk)</a>
        <a class="apk-link sec" href="/download/pi-3b-streamer.tar.gz">Pi 3B+ Bundle (.tar.gz)</a>
      </div>
    </div>
    <img id="stream-img" alt="Live Feed" />
  </div>

  <div class="bottom-bar">
    <div class="action-wrap">
      <button class="circle-btn btn-rec" id="btn-rec" onclick="toggleRec()">●</button>
      <span class="btn-lbl" id="lbl-rec">RECORD</span>
    </div>
    <div class="action-wrap">
      <button class="circle-btn btn-snap" onclick="takeSnap()">📷</button>
      <span class="btn-lbl">SNAP</span>
    </div>
  </div>

  <div class="drawer" id="drawer">
    <div class="drawer-header">
      <span class="drawer-title">Borewell Controls</span>
      <button class="close-btn" onclick="toggleDrawer()">×</button>
    </div>

    <div class="sec-title">Live Telemetry</div>
    <div class="telemetry-grid">
      <div class="t-card"><div class="t-lbl">Depth (m)</div><div class="t-val" id="t-depth">0.00 m</div></div>
      <div class="t-card"><div class="t-lbl">Speed</div><div class="t-val" id="t-vel">0.000 m/s</div></div>
      <div class="t-card"><div class="t-lbl">CPU Temp</div><div class="t-val" id="t-temp">-- °C</div></div>
      <div class="t-card"><div class="t-lbl">FPS / Pts</div><div class="t-val" id="t-fps">-- | --</div></div>
    </div>
    <div style="font-size:0.72rem; color:#80e27e; margin-top:4px; text-align:center;" id="t-status">Connecting...</div>

    <div class="sec-title">Manual Depth</div>
    <div class="btn-row">
      <button class="d-btn" onclick="adjDepth('delta', -10)">-10 ft</button>
      <button class="d-btn" onclick="adjDepth('delta', 10)">+10 ft</button>
      <button class="d-btn" onclick="adjDepth('reset', 0)">Reset</button>
    </div>

    <div class="sec-title">Color &amp; Image</div>
    <button class="d-btn btn-color" id="btn-color-mode" onclick="toggleColorMode()">● Color</button>
    <button class="d-btn btn-toggle-sliders" id="btn-sliders" onclick="toggleSliders()">Show Sliders</button>

    <div class="slider-box" id="slider-box">
      <div class="sec-title" style="margin-top:2px;">Color Matrix (Backend)</div>
      <div class="s-row"><div class="s-head"><span>Red Ratio</span><span id="v-r_ratio">0.79</span></div><input type="range" min="0.2" max="2.0" step="0.01" id="r_ratio" value="0.79" oninput="updateColor()"></div>
      <div class="s-row"><div class="s-head"><span>Green Ratio</span><span id="v-g_ratio">0.95</span></div><input type="range" min="0.2" max="2.0" step="0.01" id="g_ratio" value="0.95" oninput="updateColor()"></div>
      <div class="s-row"><div class="s-head"><span>Blue Ratio</span><span id="v-b_ratio">0.41</span></div><input type="range" min="0.2" max="2.0" step="0.01" id="b_ratio" value="0.41" oninput="updateColor()"></div>
      <div class="s-row"><div class="s-head"><span>Saturation</span><span id="v-sat">1.61</span></div><input type="range" min="0.0" max="3.0" step="0.01" id="sat" value="1.61" oninput="updateColor()"></div>
      <div class="s-row"><div class="s-head"><span>Hue</span><span id="v-hue">0</span></div><input type="range" min="-90" max="90" step="1" id="hue" value="0" oninput="updateColor()"></div>

      <div class="sec-title">Display Filters (CSS / GPU)</div>
      <div class="s-row"><div class="s-head"><span>Brightness</span><span id="v-css_bright">108</span></div><input type="range" min="50" max="200" step="1" id="css_bright" value="108" oninput="updateColor()"></div>
      <div class="s-row"><div class="s-head"><span>Contrast</span><span id="v-css_contrast">88</span></div><input type="range" min="50" max="200" step="1" id="css_contrast" value="88" oninput="updateColor()"></div>
      <div class="s-row"><div class="s-head"><span>Display Sat</span><span id="v-css_sat">110</span></div><input type="range" min="0" max="200" step="1" id="css_sat" value="110" oninput="updateColor()"></div>
      <div class="s-row"><div class="s-head"><span>Display Hue</span><span id="v-css_hue">0</span></div><input type="range" min="-180" max="180" step="1" id="css_hue" value="0" oninput="updateColor()"></div>
      <div class="s-row"><div class="s-head"><span>Sepia</span><span id="v-css_sepia">8</span></div><input type="range" min="0" max="100" step="1" id="css_sepia" value="8" oninput="updateColor()"></div>
      <div class="s-row"><div class="s-head"><span>Yellow Bal</span><span id="v-yellow_bal">-19</span></div><input type="range" min="-100" max="100" step="1" id="yellow_bal" value="-19" oninput="updateColor()"></div>
      <button class="d-btn" style="width:100%;margin-top:6px" onclick="resetColorDefaults()">Reset Preserved Defaults</button>
    </div>

    <div class="sec-title">Downloads</div>
    <div class="btn-row">
      <a class="d-btn" style="text-align:center;text-decoration:none;background:#00838f" href="/download/pi-usb-camera.apk">Android APK</a>
      <a class="d-btn" style="text-align:center;text-decoration:none" href="/download/pi-3b-streamer.tar.gz">Pi Bundle</a>
    </div>

    <div class="sec-title">Raspberry Pi System</div>
    <div class="btn-row">
      <button class="d-btn btn-reboot" onclick="sysCmd('reboot')">Reboot</button>
      <button class="d-btn btn-shutdown" onclick="sysCmd('shutdown')">Shutdown</button>
    </div>
  </div>

  <script>
    let colorMode = true;
    let wasLive = false;
    let colorTimer = null;
    const SLIDER_KEYS = ['r_ratio','g_ratio','b_ratio','sat','hue','css_bright','css_contrast','css_sat','css_hue','css_sepia','yellow_bal'];

    function showToast(msg) {
      const t = document.getElementById('toast');
      t.textContent = msg;
      t.style.display = 'block';
      clearTimeout(t._tid);
      t._tid = setTimeout(() => { t.style.display = 'none'; }, 2400);
    }

    function toggleDrawer() { document.getElementById('drawer').classList.toggle('open'); }
    function toggleSliders() {
      const box = document.getElementById('slider-box');
      box.classList.toggle('show');
      document.getElementById('btn-sliders').textContent = box.classList.contains('show') ? 'Hide Sliders' : 'Show Sliders';
    }

    function applyCssFilter() {
      const br = document.getElementById('css_bright').value;
      const ct = document.getElementById('css_contrast').value;
      const st = document.getElementById('css_sat').value;
      const hu = document.getElementById('css_hue').value;
      const sp = document.getElementById('css_sepia').value;
      document.getElementById('stream-img').style.filter =
        `brightness(${br}%) contrast(${ct}%) saturate(${st}%) hue-rotate(${hu}deg) sepia(${sp}%)`;
    }

    function toggleColorMode() {
      colorMode = !colorMode;
      const b = document.getElementById('btn-color-mode');
      b.textContent = colorMode ? '● Color' : '○ B&W';
      b.classList.toggle('bw', !colorMode);
      updateColor();
    }

    function updateColor() {
      const payload = { color_mode: colorMode };
      SLIDER_KEYS.forEach(k => {
        const v = parseFloat(document.getElementById(k).value);
        document.getElementById('v-' + k).textContent = v;
        payload[k] = v;
      });
      applyCssFilter();
      clearTimeout(colorTimer);
      colorTimer = setTimeout(() => {
        fetch('/set_color', { method: 'POST', headers: {'Content-Type':'application/json'}, body: JSON.stringify(payload) });
      }, 120);
    }

    async function resetColorDefaults() {
      const r = await fetch('/set_color', { method: 'POST', headers: {'Content-Type':'application/json'}, body: JSON.stringify({reset: true}) });
      const d = await r.json();
      if (d.color) syncSliders(d.color);
      showToast('Restored preserved color settings');
    }

    function syncSliders(cfg) {
      colorMode = !!cfg.color_mode;
      const b = document.getElementById('btn-color-mode');
      b.textContent = colorMode ? '● Color' : '○ B&W';
      b.classList.toggle('bw', !colorMode);
      SLIDER_KEYS.forEach(k => {
        if (cfg[k] !== undefined) {
          document.getElementById(k).value = cfg[k];
          document.getElementById('v-' + k).textContent = cfg[k];
        }
      });
      applyCssFilter();
    }

    async function adjDepth(action, ft) {
      await fetch('/adjust_depth', { method: 'POST', headers: {'Content-Type':'application/json'}, body: JSON.stringify({action, ft}) });
      pollTelemetry();
    }

    function takeSnap() {
      if (!wasLive) { showToast('No live camera connected'); return; }
      window.location.href = '/snapshot';
      showToast('Snapshot saved');
    }

    async function toggleRec() {
      const r = await fetch('/toggle_record', { method: 'POST' });
      const d = await r.json();
      if (!d.ok) { showToast(d.error || 'Cannot record'); return; }
      const btn = document.getElementById('btn-rec');
      const lbl = document.getElementById('lbl-rec');
      btn.classList.toggle('active', d.recording);
      lbl.textContent = d.recording ? 'STOP' : 'RECORD';
      if (!d.recording && d.file) {
        showToast('Downloading ' + d.file);
        window.location.href = '/download/' + encodeURIComponent(d.file);
      } else {
        showToast('Recording on Pi...');
      }
    }

    async function sysCmd(action) {
      if (!confirm('Are you sure you want to ' + action + ' Raspberry Pi?')) return;
      const r = await fetch('/system', { method: 'POST', headers: {'Content-Type':'application/json'}, body: JSON.stringify({action}) });
      const d = await r.json();
      showToast(d.msg || action);
    }

    async function pollTelemetry() {
      try {
        const r = await fetch('/telemetry');
        const t = await r.json();
        document.getElementById('badge-ft').textContent = t.depth_ft.toFixed(1) + ' ft';
        document.getElementById('t-depth').textContent = t.depth_m.toFixed(2) + ' m';
        document.getElementById('t-vel').textContent = t.velocity_mps.toFixed(3) + ' m/s';
        document.getElementById('t-temp').textContent = t.cpu_temp_c.toFixed(1) + ' °C';
        document.getElementById('t-fps').textContent = t.fps.toFixed(1) + ' | ' + t.tracked_points;
        document.getElementById('t-status').textContent = t.status;

        const img = document.getElementById('stream-img');
        const wait = document.getElementById('waiting-msg');
        if (t.camera_connected && !wasLive) {
          wasLive = true;
          wait.style.display = 'none';
          img.style.display = 'block';
          img.src = '/video_feed?t=' + Date.now();
        } else if (!t.camera_connected && wasLive) {
          wasLive = false;
          img.removeAttribute('src');
          img.style.display = 'none';
          wait.style.display = 'block';
        }
      } catch (_) {}
    }

    fetch('/get_color').then(r => r.json()).then(syncSliders).catch(() => {});
    pollTelemetry();
    setInterval(pollTelemetry, 1000);
  </script>
</body>
</html>
"""


def run_udp_discovery_responder(primary_port: int, discovery_port: int = DISCOVERY_PORT) -> None:
    """Reply to Android app UDP LAN broadcast packets with active Borewell Cam telemetry & ports."""
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    try:
        sock.bind(("0.0.0.0", discovery_port))
        sock.settimeout(1.0)
    except OSError as exc:
        print(f"[WARN] UDP discovery responder could not bind :{discovery_port}: {exc}", flush=True)
        return

    while True:
        try:
            data, addr = sock.recvfrom(1024)
        except socket.timeout:
            continue
        except OSError:
            break
        if data.strip().startswith(DISCOVERY_MAGIC):
            with state_lock:
                is_conn = camera_connected
                cam_status = telemetry["status"]
                temp_c = telemetry["cpu_temp_c"]
                depth_ft = telemetry["depth_ft"]
            reply = json.dumps(
                {
                    "service": "pi-usbcam",
                    "mode": "borewell",
                    "hostname": socket.gethostname(),
                    "camera_connected": is_conn,
                    "camera_name": cam_status,
                    "http_port": primary_port,
                    "stream_path": "/video_feed",
                    "rtsp_port": 8554,
                    "rtsp_active": False,
                    "width": 640,
                    "height": 480,
                    "fps": 30,
                    "cpu_temp_c": temp_c,
                    "depth_ft": depth_ft,
                }
            ).encode("utf-8")
            sock.sendto(reply, addr)


def serve_on_port(host: str, port: int) -> bool:
    try:
        srv = make_server(host, port, app, threaded=True)
        t = threading.Thread(target=srv.serve_forever, daemon=True)
        t.start()
        print(f"[INFO] Borewell Cam HTTP server listening on http://{host}:{port}/video_feed", flush=True)
        return True
    except PermissionError:
        print(f"[INFO] Skipping privileged port {port} (run with sudo to also bind port 80)", flush=True)
        return False
    except OSError as exc:
        print(f"[WARN] Could not bind port {port}: {exc}", flush=True)
        return False


def main() -> None:
    parser = argparse.ArgumentParser(description="Pi 3B+ Borewell Cam Flask Server")
    parser.add_argument("--host", default="0.0.0.0")
    parser.add_argument(
        "--ports",
        default="5000,8080,80",
        help="Comma-separated HTTP ports to listen on (default: 5000,8080,80)",
    )
    args = parser.parse_args()

    cam_thread = threading.Thread(target=camera_loop, daemon=True)
    cam_thread.start()

    bound_ports: list[int] = []
    for p_str in args.ports.split(","):
        p_str = p_str.strip()
        if not p_str:
            continue
        port = int(p_str)
        if serve_on_port(args.host, port):
            bound_ports.append(port)

    if not bound_ports:
        raise RuntimeError("Could not bind any requested HTTP port!")

    disc_thread = threading.Thread(
        target=run_udp_discovery_responder,
        args=(bound_ports[0], DISCOVERY_PORT),
        daemon=True,
    )
    disc_thread.start()

    try:
        while True:
            time.sleep(3600)
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
