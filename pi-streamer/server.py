#!/usr/bin/env python3
"""
Pi 3B+ Wireless USB/UVC Camera Streamer & Control Server
========================================================
Real-camera hot-plug streaming server for Raspberry Pi 3B+:
- Automatically detects USB/UVC cameras (/dev/video*) when plugged in and resumes on hot-plug
- Zero-reencode V4L2 MJPEG passthrough via FFmpeg (<5% CPU at 720p30/1080p30)
- Automatic fallback to YUYV->MJPEG encode, OpenCV V4L2, or rpicam-vid (Pi CSI camera)
- No synthetic/animated frames: strictly streams real camera hardware when connected
- TCP_NODELAY multipart MJPEG streaming (/stream.mjpg) & instant snapshots (/snapshot.jpg)
- JSON telemetry (/api/status) & live V4L2 camera reconfiguration (/api/config)
- UDP LAN broadcast responder (port 5055) for zero-config discovery from the Android app
"""

from __future__ import annotations

import argparse
import glob
import json
import logging
import os
import shutil
import socket
import subprocess
import threading
import time
from http import HTTPStatus
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from typing import Any
from urllib.parse import urlparse

logging.basicConfig(
    level=logging.INFO,
    format="%(asctime)s [%(levelname)s] %(message)s",
)
LOG = logging.getLogger("pi-usbcam")

DISCOVERY_PORT = 5055
DISCOVERY_MAGIC = b"PI_USBCAM_DISCOVER"

SOI = b"\xff\xd8"
EOI = b"\xff\xd9"

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
DIST_DIR = os.path.abspath(os.path.join(SCRIPT_DIR, "..", "dist"))


def get_primary_ip() -> str:
    """Detect the Pi's primary LAN / hotspot IPv4 address."""
    try:
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
            s.connect(("10.255.255.255", 1))
            return s.getsockname()[0]
    except OSError:
        return "127.0.0.1"


def read_pi_cpu_temp() -> float | None:
    """Read Raspberry Pi SoC temperature in Celsius if available."""
    thermal = "/sys/class/thermal/thermal_zone0/temp"
    try:
        if os.path.exists(thermal):
            with open(thermal, "r", encoding="utf-8") as f:
                return round(int(f.read().strip()) / 1000.0, 1)
    except (OSError, ValueError):
        pass
    return None


def is_port_open(host: str, port: int, timeout: float = 0.15) -> bool:
    try:
        with socket.create_connection((host, port), timeout=timeout):
            return True
    except OSError:
        return False


def _is_video_capture_node(device_path: str) -> bool:
    """Return True if V4L2 node supports actual video capture (skips UVC metadata-only nodes)."""
    if not os.path.exists(device_path):
        return False
    if not shutil.which("v4l2-ctl"):
        return True
    try:
        res = subprocess.run(
            ["v4l2-ctl", "-d", device_path, "--list-formats"],
            capture_output=True,
            text=True,
            timeout=2,
            check=False,
        )
        # Video capture nodes list pixel formats like [0]: 'MJPG' or 'YUYV'
        return "[0]:" in res.stdout
    except Exception:
        return True


def list_v4l2_devices() -> list[dict[str, str]]:
    """Enumerate connected physical V4L2 video capture devices (/dev/video0..9)."""
    devices: list[dict[str, str]] = []
    for path in sorted(glob.glob("/dev/video*")):
        dev_name = os.path.basename(path)
        # Skip Pi BCM2835 internal codec/ISP nodes (/dev/video10+)
        try:
            idx = int(dev_name.replace("video", ""))
            if idx >= 10:
                continue
        except ValueError:
            continue

        if not _is_video_capture_node(path):
            continue

        sys_name_path = f"/sys/class/video4linux/{dev_name}/name"
        friendly = path
        if os.path.exists(sys_name_path):
            try:
                with open(sys_name_path, "r", encoding="utf-8") as f:
                    friendly = f.read().strip()
            except OSError:
                pass
        devices.append({"device": path, "name": friendly})
    return devices


def has_csi_camera() -> bool:
    """Check if a Raspberry Pi CSI camera is connected via rpicam-vid --list-cameras."""
    if not shutil.which("rpicam-vid"):
        return False
    try:
        res = subprocess.run(
            ["rpicam-vid", "--list-cameras"],
            capture_output=True,
            text=True,
            timeout=3,
            check=False,
        )
        return "Available cameras" in res.stdout and "No cameras available" not in res.stdout
    except Exception:
        return False


def apply_v4l2_controls(device: str, controls: dict[str, int]) -> dict[str, Any]:
    """Apply V4L2 hardware controls (brightness, contrast, saturation, etc.) via v4l2-ctl."""
    applied: dict[str, int] = {}
    if not controls or not shutil.which("v4l2-ctl") or not os.path.exists(device):
        return {"applied": applied, "supported": False}

    allowed = {
        "brightness",
        "contrast",
        "saturation",
        "sharpness",
        "gain",
        "Backlight_compensation",
        "exposure_auto",
        "exposure_absolute",
        "focus_auto",
        "focus_absolute",
    }
    pairs = []
    for k, v in controls.items():
        if k in allowed and isinstance(v, (int, float)):
            iv = int(v)
            pairs.append(f"{k}={iv}")
            applied[k] = iv

    if pairs:
        cmd = ["v4l2-ctl", "-d", device, "-c", ",".join(pairs)]
        subprocess.run(cmd, check=False, capture_output=True, timeout=3)
    return {"applied": applied, "supported": True}


class CameraFrameHub:
    """Thread-safe live camera broadcaster with automatic USB hot-plug detection."""

    def __init__(
        self,
        preferred_device: str,
        width: int,
        height: int,
        fps: int,
        quality: int = 85,
        rtsp_port: int = 8554,
    ) -> None:
        self.preferred_device = preferred_device
        self.active_device = preferred_device
        self.width = width
        self.height = height
        self.fps = fps
        self.quality = quality
        self.rtsp_port = rtsp_port

        self.camera_connected = False
        self.backend = "waiting-for-camera"
        self.camera_name = "No USB Camera Connected"
        self.controls: dict[str, int] = {}

        self._cond = threading.Condition()
        self._latest_jpeg: bytes | None = None
        self._frame_seq: int = 0
        self._fps_actual: float = 0.0
        self._clients: int = 0
        self._started_at = time.time()

        self._stop_evt = threading.Event()
        self._worker: threading.Thread | None = None
        self._proc: subprocess.Popen[bytes] | None = None
        self._lock = threading.Lock()

    def start(self) -> None:
        with self._lock:
            self._stop_evt.clear()
            self._worker = threading.Thread(target=self._capture_loop, daemon=True)
            self._worker.start()

    def stop(self) -> None:
        self._stop_evt.set()
        if self._proc and self._proc.poll() is None:
            try:
                self._proc.terminate()
                self._proc.wait(timeout=2)
            except Exception:
                self._proc.kill()
        with self._cond:
            self._cond.notify_all()
        if self._worker and self._worker.is_alive():
            self._worker.join(timeout=3)

    def reconfigure(
        self,
        device: str | None = None,
        width: int | None = None,
        height: int | None = None,
        fps: int | None = None,
        controls: dict[str, int] | None = None,
    ) -> dict[str, Any]:
        need_restart = False
        if device and device != self.preferred_device:
            self.preferred_device = device
            need_restart = True
        if width and height and (width != self.width or height != self.height):
            self.width = int(width)
            self.height = int(height)
            need_restart = True
        if fps and fps != self.fps:
            self.fps = max(1, min(60, int(fps)))
            need_restart = True

        if need_restart:
            LOG.info("Reconfiguring camera -> %s %dx%d @ %dfps", self.preferred_device, self.width, self.height, self.fps)
            self.stop()
            self.start()

        ctrl_res = {}
        if controls:
            ctrl_res = apply_v4l2_controls(self.active_device, controls)
            self.controls.update(ctrl_res.get("applied", {}))

        return {"restarted": need_restart, "controls": ctrl_res, "status": self.status_dict(8080)}

    def _publish_frame(self, jpeg: bytes, fps_measure: float) -> None:
        with self._cond:
            self.camera_connected = True
            self._latest_jpeg = jpeg
            self._frame_seq += 1
            self._fps_actual = round(fps_measure, 1)
            self._cond.notify_all()

    def _set_disconnected_state(self) -> None:
        with self._cond:
            self.camera_connected = False
            self.backend = "waiting-for-camera"
            self.camera_name = "No USB Camera Connected"
            self._latest_jpeg = None
            self._fps_actual = 0.0
            self._cond.notify_all()

    def wait_next_frame(self, last_seq: int, timeout: float = 2.0) -> tuple[int, bytes | None]:
        with self._cond:
            if self._frame_seq == last_seq and self.camera_connected:
                self._cond.wait(timeout=timeout)
            return self._frame_seq, self._latest_jpeg

    def get_snapshot(self) -> bytes | None:
        with self._cond:
            return self._latest_jpeg if self.camera_connected else None

    def client_connected(self) -> None:
        with self._cond:
            self._clients += 1

    def client_disconnected(self) -> None:
        with self._cond:
            self._clients = max(0, self._clients - 1)

    def status_dict(self, http_port: int) -> dict[str, Any]:
        ip = get_primary_ip()
        devs = list_v4l2_devices()
        apk_exists = os.path.exists(os.path.join(DIST_DIR, "pi-usb-camera.apk"))
        return {
            "hostname": socket.gethostname(),
            "ip": ip,
            "http_port": http_port,
            "rtsp_port": self.rtsp_port,
            "camera_connected": self.camera_connected,
            "device": self.active_device,
            "camera_name": self.camera_name,
            "backend": self.backend,
            "width": self.width,
            "height": self.height,
            "fps_target": self.fps,
            "fps_actual": self._fps_actual,
            "clients": self._clients,
            "frame_seq": self._frame_seq,
            "cpu_temp_c": read_pi_cpu_temp(),
            "uptime_sec": int(time.time() - self._started_at),
            "mjpeg_url": f"http://{ip}:{http_port}/stream.mjpg",
            "snapshot_url": f"http://{ip}:{http_port}/snapshot.jpg",
            "rtsp_url": f"rtsp://{ip}:{self.rtsp_port}/cam",
            "rtsp_active": is_port_open("127.0.0.1", self.rtsp_port) and self.camera_connected,
            "apk_available": apk_exists,
            "available_devices": devs,
            "controls": self.controls,
        }

    def _resolve_connected_v4l2_device(self) -> tuple[str, str] | None:
        """Pick preferred V4L2 device if plugged in, otherwise auto-select first connected USB camera."""
        devs = list_v4l2_devices()
        for d in devs:
            if d["device"] == self.preferred_device:
                return d["device"], d["name"]
        if devs:
            return devs[0]["device"], devs[0]["name"]
        return None

    def _capture_loop(self) -> None:
        logged_waiting = False
        while not self._stop_evt.is_set():
            found = self._resolve_connected_v4l2_device()
            if found is not None:
                logged_waiting = False
                dev_path, dev_name = found
                self.active_device = dev_path
                self.camera_name = dev_name
                LOG.info("USB camera detected: %s (%s)", dev_name, dev_path)

                if shutil.which("ffmpeg"):
                    ok = self._run_ffmpeg_v4l2(dev_path, passthrough_mjpeg=True)
                    if not ok and not self._stop_evt.is_set() and os.path.exists(dev_path):
                        self._run_ffmpeg_v4l2(dev_path, passthrough_mjpeg=False)
                else:
                    self._try_opencv_v4l2(dev_path)

                # If we exited the capture process, the camera was unplugged or reconfigured
                self._set_disconnected_state()
                self._stop_evt.wait(0.8)
                continue

            if has_csi_camera():
                logged_waiting = False
                self.active_device = "csi0"
                self.camera_name = "Raspberry Pi CSI Camera"
                self._run_rpicam_mjpeg()
                self._set_disconnected_state()
                self._stop_evt.wait(1.0)
                continue

            # No physical camera attached yet — wait silently and hot-plug as soon as connected
            self._set_disconnected_state()
            if not logged_waiting:
                LOG.info("Waiting for USB/UVC camera to be connected (polling /dev/video*)...")
                logged_waiting = True
            self._stop_evt.wait(1.0)

    def _stream_jpegs_from_pipe(self, cmd: list[str], backend_label: str) -> bool:
        LOG.info("Starting live capture [%s]: %s", backend_label, " ".join(cmd))
        self.backend = backend_label
        try:
            self._proc = subprocess.Popen(
                cmd,
                stdout=subprocess.PIPE,
                stderr=subprocess.DEVNULL,
                bufsize=0,
            )
        except OSError as exc:
            LOG.warning("Failed to start %s: %s", backend_label, exc)
            return False

        buf = bytearray()
        got_any = False
        t_window = time.monotonic()
        frames_in_window = 0
        fps_est = float(self.fps)

        assert self._proc.stdout is not None
        stdout = self._proc.stdout
        try:
            while not self._stop_evt.is_set():
                chunk = stdout.read(32768)
                if not chunk:
                    break
                buf.extend(chunk)
                while True:
                    start = buf.find(SOI)
                    if start == -1:
                        if len(buf) > 2:
                            del buf[:-2]
                        break
                    end = buf.find(EOI, start + 2)
                    if end == -1:
                        if start > 0:
                            del buf[:start]
                        break
                    jpeg = bytes(buf[start : end + 2])
                    del buf[: end + 2]
                    got_any = True
                    frames_in_window += 1
                    now = time.monotonic()
                    elapsed = now - t_window
                    if elapsed >= 1.0:
                        fps_est = frames_in_window / elapsed
                        frames_in_window = 0
                        t_window = now
                    self._publish_frame(jpeg, fps_est)
        finally:
            if self._proc and self._proc.poll() is None:
                self._proc.terminate()
        return got_any

    def _run_ffmpeg_v4l2(self, device_path: str, passthrough_mjpeg: bool) -> bool:
        if passthrough_mjpeg:
            cmd = [
                "ffmpeg",
                "-hide_banner",
                "-loglevel",
                "error",
                "-fflags",
                "nobuffer",
                "-flags",
                "low_delay",
                "-f",
                "v4l2",
                "-input_format",
                "mjpeg",
                "-framerate",
                str(self.fps),
                "-video_size",
                f"{self.width}x{self.height}",
                "-i",
                device_path,
                "-c:v",
                "copy",
                "-f",
                "image2pipe",
                "pipe:1",
            ]
            return self._stream_jpegs_from_pipe(cmd, "ffmpeg-v4l2-mjpeg-copy")

        qscale = max(2, min(15, int((100 - self.quality) / 6) + 2))
        cmd = [
            "ffmpeg",
            "-hide_banner",
            "-loglevel",
            "error",
            "-fflags",
            "nobuffer",
            "-flags",
            "low_delay",
            "-f",
            "v4l2",
            "-framerate",
            str(self.fps),
            "-video_size",
            f"{self.width}x{self.height}",
            "-i",
            device_path,
            "-c:v",
            "mjpeg",
            "-q:v",
            str(qscale),
            "-f",
            "image2pipe",
            "pipe:1",
        ]
        return self._stream_jpegs_from_pipe(cmd, "ffmpeg-v4l2-yuyv-encode")

    def _run_rpicam_mjpeg(self) -> bool:
        cmd = [
            "rpicam-vid",
            "-t",
            "0",
            "--nopreview",
            "--codec",
            "mjpeg",
            "--width",
            str(self.width),
            "--height",
            str(self.height),
            "--framerate",
            str(self.fps),
            "--quality",
            str(self.quality),
            "--flush",
            "-o",
            "-",
        ]
        return self._stream_jpegs_from_pipe(cmd, "rpicam-vid-mjpeg")

    def _try_opencv_v4l2(self, device_path: str) -> bool:
        try:
            import cv2  # type: ignore
        except ImportError:
            return False

        self.backend = "opencv-v4l2"
        cap = cv2.VideoCapture(device_path, cv2.CAP_V4L2)
        if not cap.isOpened():
            return False
        cap.set(cv2.CAP_PROP_FOURCC, cv2.VideoWriter_fourcc(*"MJPG"))
        cap.set(cv2.CAP_PROP_BUFFERSIZE, 1)
        cap.set(cv2.CAP_PROP_FRAME_WIDTH, self.width)
        cap.set(cv2.CAP_PROP_FRAME_HEIGHT, self.height)
        cap.set(cv2.CAP_PROP_FPS, self.fps)

        t_window = time.monotonic()
        frames = 0
        fps_est = float(self.fps)
        try:
            while not self._stop_evt.is_set():
                ok, frame = cap.read()
                if not ok:
                    break
                ok_enc, enc = cv2.imencode(".jpg", frame, [int(cv2.IMWRITE_JPEG_QUALITY), self.quality])
                if not ok_enc:
                    continue
                frames += 1
                now = time.monotonic()
                if now - t_window >= 1.0:
                    fps_est = frames / (now - t_window)
                    frames = 0
                    t_window = now
                self._publish_frame(enc.tobytes(), fps_est)
        finally:
            cap.release()
        return True


WEB_PREVIEW_HTML = """<!doctype html>
<html lang="en">
<head>
  <meta charset="utf-8" />
  <meta name="viewport" content="width=device-width,initial-scale=1" />
  <title>Pi 3B+ Live USB Camera Monitor</title>
  <style>
    :root { color-scheme: dark; }
    * { box-sizing: border-box; }
    body { margin: 0; font-family: system-ui, -apple-system, sans-serif; background: #070b12; color: #e5ecf6; }
    header {
      padding: 12px 18px; background: #101724; border-bottom: 1px solid #1e2a40;
      display: flex; flex-wrap: wrap; gap: 10px; justify-content: space-between; align-items: center;
    }
    .pill {
      background: #1a2436; color: #94a3b8; padding: 5px 12px; border-radius: 999px;
      font-size: 12px; font-weight: 700; display: inline-flex; align-items: center; gap: 7px;
    }
    .pill.live { background: #073830; color: #22e6c3; }
    .dot { width: 8px; height: 8px; border-radius: 50%; background: currentColor; display: inline-block; }
    main { max-width: 1080px; margin: 14px auto; padding: 0 14px 28px; }
    .stage {
      position: relative; background: #04060a; border: 1px solid #1e2a40; border-radius: 16px;
      overflow: hidden; min-height: 380px; display: flex; align-items: center; justify-content: center;
    }
    .waiting-box { text-align: center; padding: 36px 24px; max-width: 460px; }
    .waiting-box h3 { margin: 0 0 8px; font-size: 18px; color: #f8fafc; }
    .waiting-box p { margin: 0; font-size: 13.5px; color: #94a3b8; line-height: 1.5; }
    .video-row { display: none; width: 100%; justify-content: center; align-items: center; }
    .video-row img {
      width: 100%; max-height: 64vh; object-fit: contain; display: block;
      filter: url(#gpuAwbFilter);
    }
    .video-row.sbs img { width: 50%; }
    .dock {
      margin-top: 12px; background: #101724; border: 1px solid #1e2a40; border-radius: 16px; padding: 14px;
    }
    .chips { display: flex; flex-wrap: wrap; gap: 8px; align-items: center; }
    button, a.dl-btn {
      background: #182235; color: #e5ecf6; border: 1px solid #293852; border-radius: 999px;
      padding: 7px 14px; font-size: 12.5px; font-weight: 600; cursor: pointer; text-decoration: none;
      display: inline-flex; align-items: center; gap: 6px;
    }
    button.active { background: rgba(34,230,195,0.18); color: #22e6c3; border-color: #22e6c3; }
    a.dl-btn.primary { background: #22e6c3; color: #04221c; border-color: #22e6c3; font-weight: 700; }
    .stats { margin-top: 12px; display: grid; grid-template-columns: repeat(auto-fit, minmax(200px, 1fr)); gap: 10px; }
    .card { background: #101724; border: 1px solid #1e2a40; border-radius: 12px; padding: 12px; }
    .label { color: #8b9bb4; font-size: 11px; text-transform: uppercase; }
    .val { font-size: 14px; font-weight: 600; margin-top: 4px; font-family: ui-monospace, monospace; word-break: break-all; }
  </style>
</head>
<body>
  <svg width="0" height="0" style="position:absolute">
    <defs>
      <filter id="gpuAwbFilter" color-interpolation-filters="sRGB">
        <feColorMatrix id="feMatrix" type="matrix"
          values="1 0 0 0 0  0 1 0 0 0  0 0 1 0 0  0 0 0 1 0" />
      </filter>
    </defs>
  </svg>

  <header>
    <div style="display:flex;align-items:center;gap:10px">
      <strong>Pi 3B+ Live USB Camera</strong>
      <span class="pill" id="statusPill"><span class="dot"></span><span id="backend">WAITING FOR USB CAMERA</span></span>
    </div>
    <div style="display:flex;gap:8px;flex-wrap:wrap">
      <a class="dl-btn primary" href="/download/pi-usb-camera.apk" id="apkBtn">Download Android APK</a>
      <a class="dl-btn" href="/download/pi-3b-streamer.tar.gz">Download Pi 3B+ Bundle (.tar.gz)</a>
    </div>
  </header>

  <main>
    <div class="stage">
      <div class="waiting-box" id="waitingBox">
        <h3>Waiting for USB Camera Connection</h3>
        <p>No physical USB/UVC camera is currently detected on <code>/dev/video*</code>.<br/>
        As soon as you plug your USB camera into the Raspberry Pi 3B+, the live video stream will start automatically.</p>
      </div>
      <div class="video-row" id="videoRow">
        <img id="streamLeft" crossorigin="anonymous" alt="Live USB Camera Stream" />
        <img id="streamRight" crossorigin="anonymous" alt="Right Eye SBS" style="display:none" />
      </div>
    </div>

    <div class="dock">
      <div class="chips">
        <button id="btnAwb" class="active" onclick="cycleAwb()">AWB: AUTO</button>
        <button id="btnRot" onclick="rotate90()">Rotate 0°</button>
        <button id="btnMirror" onclick="toggleMirror()">Mirror</button>
        <button id="btnSbs" onclick="toggleSbs()">SBS / FPV</button>
        <button onclick="setPiRes(640,480,30)">640×480</button>
        <button onclick="setPiRes(1280,720,30)">1280×720</button>
        <button onclick="setPiRes(1920,1080,30)">1920×1080</button>
      </div>
    </div>

    <div class="stats">
      <div class="card"><div class="label">USB Camera Hardware</div><div class="val" id="cam">Waiting for /dev/video0...</div></div>
      <div class="card"><div class="label">Resolution & Live FPS</div><div class="val" id="res">-</div></div>
      <div class="card"><div class="label">GPU AWB Matrix Gains</div><div class="val" id="awbStats">-</div></div>
      <div class="card"><div class="label">Android Stream URL</div><div class="val" id="mjpeg">-</div></div>
    </div>
  </main>

  <canvas id="sampleCanvas" width="16" height="16" style="display:none"></canvas>
  <script>
    const BOREWELL_PRESET = { rGain: 0.82, gGain: 0.98, bGain: 1.20, brightnessOffset: -12.0, contrast: 1.08 };
    let awbMode = 'AUTO';
    let cb = { ...BOREWELL_PRESET };
    let rot = 0, mirror = false, sbs = false, wasConnected = false;

    function clamp(v, lo, hi) { return Math.max(lo, Math.min(hi, v)); }

    function applyGpuMatrix() {
      const fe = document.getElementById('feMatrix');
      if (awbMode === 'OFF') {
        fe.setAttribute('values', '1 0 0 0 0  0 1 0 0 0  0 0 1 0 0  0 0 0 1 0');
        document.getElementById('awbStats').textContent = 'OFF (Raw UVC Stream)';
        return;
      }
      const s = (awbMode === 'BOREWELL') ? BOREWELL_PRESET : cb;
      const c = s.contrast;
      const tNorm = ((-0.5 * c + 0.5) * 255.0 + s.brightnessOffset) / 255.0;
      const vals = [
        (s.rGain * c).toFixed(4), 0, 0, 0, tNorm.toFixed(4),
        0, (s.gGain * c).toFixed(4), 0, 0, tNorm.toFixed(4),
        0, 0, (s.bGain * c).toFixed(4), 0, tNorm.toFixed(4),
        0, 0, 0, 1, 0
      ].join(' ');
      fe.setAttribute('values', vals);
      document.getElementById('awbStats').textContent =
        `R:${s.rGain.toFixed(2)} G:${s.gGain.toFixed(2)} B:${s.bGain.toFixed(2)} Off:${s.brightnessOffset.toFixed(0)}`;
    }

    function sampleAutoBalance() {
      if (awbMode !== 'AUTO' || !wasConnected) return;
      const img = document.getElementById('streamLeft');
      if (!img.complete || img.naturalWidth === 0) return;
      const cvs = document.getElementById('sampleCanvas');
      const ctx = cvs.getContext('2d', { willReadFrequently: true });
      ctx.drawImage(img, 0, 0, 16, 16);
      const data = ctx.getImageData(0, 0, 16, 16).data;

      let sumR = 0, sumG = 0, sumB = 0, brightCount = 0;
      for (let i = 0; i < data.length; i += 4) {
        const r = data[i], g = data[i + 1], b = data[i + 2];
        sumR += r; sumG += g; sumB += b;
        if (0.299 * r + 0.587 * g + 0.114 * b > 225) brightCount++;
      }
      const meanR = Math.max(1, sumR / 256);
      const meanG = Math.max(1, sumG / 256);
      const meanB = Math.max(1, sumB / 256);
      const avg = (meanR + meanG + meanB) / 3.0;

      const targetR = clamp(avg / meanR, 0.60, 1.55);
      const targetG = clamp(avg / meanG, 0.75, 1.35);
      const targetB = clamp(avg / meanB, 0.60, 1.65);

      const glarePenalty = (brightCount > 24) ? -Math.min(35, (brightCount - 24) * 1.2) : 0;
      const luma = 0.299 * meanR + 0.587 * meanG + 0.114 * meanB;
      const targetOffset = clamp((118.0 - luma) * 0.35 + glarePenalty, -45, 25);

      const alpha = 0.15;
      cb = {
        rGain: cb.rGain + (targetR - cb.rGain) * alpha,
        gGain: cb.gGain + (targetG - cb.gGain) * alpha,
        bGain: cb.bGain + (targetB - cb.bGain) * alpha,
        brightnessOffset: cb.brightnessOffset + (targetOffset - cb.brightnessOffset) * alpha,
        contrast: Math.abs(targetOffset) > 15 ? 1.12 : 1.05
      };
      applyGpuMatrix();
    }

    function cycleAwb() {
      awbMode = (awbMode === 'AUTO') ? 'BOREWELL' : (awbMode === 'BOREWELL' ? 'OFF' : 'AUTO');
      const btn = document.getElementById('btnAwb');
      btn.textContent = 'AWB: ' + awbMode;
      btn.classList.toggle('active', awbMode !== 'OFF');
      applyGpuMatrix();
    }

    function updateTransforms() {
      const sx = mirror ? -1 : 1;
      const tf = `rotate(${rot}deg) scaleX(${sx})`;
      document.getElementById('streamLeft').style.transform = tf;
      document.getElementById('streamRight').style.transform = tf;
    }

    function rotate90() {
      rot = (rot + 90) % 360;
      const btn = document.getElementById('btnRot');
      btn.textContent = `Rotate ${rot}°`;
      btn.classList.toggle('active', rot !== 0);
      updateTransforms();
    }

    function toggleMirror() {
      mirror = !mirror;
      document.getElementById('btnMirror').classList.toggle('active', mirror);
      updateTransforms();
    }

    function toggleSbs() {
      sbs = !sbs;
      document.getElementById('btnSbs').classList.toggle('active', sbs);
      document.getElementById('videoRow').classList.toggle('sbs', sbs);
      document.getElementById('streamRight').style.display = sbs ? 'block' : 'none';
    }

    async function setPiRes(w, h, fps) {
      await fetch('/api/config', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ width: w, height: h, fps })
      });
    }

    async function pollStatus() {
      try {
        const r = await fetch('/api/status');
        const s = await r.json();
        const pill = document.getElementById('statusPill');
        pill.classList.toggle('live', !!s.camera_connected);
        document.getElementById('backend').textContent = s.camera_connected
          ? `LIVE • ${s.backend}`
          : 'WAITING FOR USB CAMERA';
        document.getElementById('cam').textContent = s.camera_connected
          ? `${s.camera_name} (${s.device})`
          : 'Not connected — plug USB camera into Pi';
        document.getElementById('res').textContent = s.camera_connected
          ? `${s.width}×${s.height} @ ${s.fps_actual} FPS`
          : `${s.width}×${s.height} (target ${s.fps_target} FPS)`;
        document.getElementById('mjpeg').textContent = s.mjpeg_url;
        document.getElementById('apkBtn').style.display = s.apk_available ? 'inline-flex' : 'none';

        if (s.camera_connected && !wasConnected) {
          wasConnected = true;
          document.getElementById('waitingBox').style.display = 'none';
          document.getElementById('videoRow').style.display = 'flex';
          document.getElementById('streamLeft').src = '/stream.mjpg?t=' + Date.now();
          document.getElementById('streamRight').src = '/stream.mjpg?t=' + Date.now();
        } else if (!s.camera_connected && wasConnected) {
          wasConnected = false;
          document.getElementById('streamLeft').removeAttribute('src');
          document.getElementById('streamRight').removeAttribute('src');
          document.getElementById('videoRow').style.display = 'none';
          document.getElementById('waitingBox').style.display = 'block';
        }
      } catch (_) {}
    }

    applyGpuMatrix();
    setInterval(sampleAutoBalance, 500);
    pollStatus();
    setInterval(pollStatus, 1500);
  </script>
</body>
</html>
"""


class LowLatencyHTTPServer(ThreadingHTTPServer):
    daemon_threads = True
    allow_reuse_address = True

    def __init__(self, server_address: tuple[str, int], handler_cls: type[BaseHTTPRequestHandler], hub: CameraFrameHub):
        super().__init__(server_address, handler_cls)
        self.hub = hub
        self.http_port = server_address[1]


class StreamRequestHandler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def setup(self) -> None:
        try:
            self.request.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        except OSError:
            pass
        super().setup()

    def log_message(self, fmt: str, *args: Any) -> None:
        return

    def _send_json(self, code: int, payload: dict[str, Any]) -> None:
        raw = json.dumps(payload).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(raw)))
        self.send_header("Cache-Control", "no-store")
        self.send_header("Access-Control-Allow-Origin", "*")
        self.end_headers()
        self.wfile.write(raw)

    def _serve_dist_file(self, filename: str, content_type: str) -> None:
        full_path = os.path.join(DIST_DIR, filename)
        if not os.path.isfile(full_path):
            self._send_json(HTTPStatus.NOT_FOUND, {"error": f"{filename} not found in dist/"})
            return
        size = os.path.getsize(full_path)
        self.send_response(HTTPStatus.OK)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(size))
        self.send_header("Content-Disposition", f'attachment; filename="{filename}"')
        self.end_headers()
        with open(full_path, "rb") as f:
            shutil.copyfileobj(f, self.wfile, length=65536)

    def do_OPTIONS(self) -> None:
        self.send_response(HTTPStatus.NO_CONTENT)
        self.send_header("Access-Control-Allow-Origin", "*")
        self.send_header("Access-Control-Allow-Methods", "GET, POST, OPTIONS")
        self.send_header("Access-Control-Allow-Headers", "Content-Type")
        self.end_headers()

    def do_GET(self) -> None:
        server: LowLatencyHTTPServer = self.server  # type: ignore[assignment]
        hub = server.hub
        path = urlparse(self.path).path

        if path in ("/", "/index.html"):
            raw = WEB_PREVIEW_HTML.encode("utf-8")
            self.send_response(HTTPStatus.OK)
            self.send_header("Content-Type", "text/html; charset=utf-8")
            self.send_header("Content-Length", str(len(raw)))
            self.end_headers()
            self.wfile.write(raw)
            return

        if path == "/download/pi-usb-camera.apk":
            self._serve_dist_file("pi-usb-camera.apk", "application/vnd.android.package-archive")
            return

        if path == "/download/pi-3b-streamer.tar.gz":
            self._serve_dist_file("pi-3b-streamer.tar.gz", "application/gzip")
            return

        if path == "/api/status":
            self._send_json(HTTPStatus.OK, hub.status_dict(server.http_port))
            return

        if path in ("/snapshot.jpg", "/snapshot"):
            jpeg = hub.get_snapshot()
            if jpeg is None:
                self._send_json(HTTPStatus.SERVICE_UNAVAILABLE, {"error": "No USB camera connected"})
                return
            self.send_response(HTTPStatus.OK)
            self.send_header("Content-Type", "image/jpeg")
            self.send_header("Content-Length", str(len(jpeg)))
            self.send_header("Cache-Control", "no-store, no-cache, must-revalidate, max-age=0")
            self.end_headers()
            self.wfile.write(jpeg)
            return

        if path in ("/stream.mjpg", "/video", "/mjpeg"):
            if not hub.camera_connected:
                self._send_json(HTTPStatus.SERVICE_UNAVAILABLE, {"error": "Waiting for USB camera connection"})
                return

            self.send_response(HTTPStatus.OK)
            self.send_header("Age", "0")
            self.send_header("Cache-Control", "no-cache, private")
            self.send_header("Pragma", "no-cache")
            self.send_header("Connection", "close")
            self.send_header("Content-Type", "multipart/x-mixed-replace; boundary=frame")
            self.end_headers()

            hub.client_connected()
            seq = 0
            try:
                while hub.camera_connected:
                    seq, jpeg = hub.wait_next_frame(seq, timeout=2.0)
                    if not hub.camera_connected or not jpeg:
                        break
                    header = (
                        b"--frame\r\n"
                        b"Content-Type: image/jpeg\r\n"
                        + f"Content-Length: {len(jpeg)}\r\n\r\n".encode("ascii")
                    )
                    self.wfile.write(header)
                    self.wfile.write(jpeg)
                    self.wfile.write(b"\r\n")
                    self.wfile.flush()
            except (BrokenPipeError, ConnectionResetError, OSError):
                pass
            finally:
                hub.client_disconnected()
            return

        self._send_json(HTTPStatus.NOT_FOUND, {"error": f"Unknown endpoint: {path}"})

    def do_POST(self) -> None:
        server: LowLatencyHTTPServer = self.server  # type: ignore[assignment]
        hub = server.hub
        path = urlparse(self.path).path

        if path == "/api/config":
            length = int(self.headers.get("Content-Length", "0"))
            body = self.rfile.read(length) if length > 0 else b"{}"
            try:
                req = json.loads(body.decode("utf-8"))
            except json.JSONDecodeError:
                self._send_json(HTTPStatus.BAD_REQUEST, {"error": "Invalid JSON body"})
                return

            result = hub.reconfigure(
                device=req.get("device"),
                width=req.get("width"),
                height=req.get("height"),
                fps=req.get("fps"),
                controls=req.get("controls"),
            )
            self._send_json(HTTPStatus.OK, result)
            return

        self._send_json(HTTPStatus.NOT_FOUND, {"error": f"Unknown endpoint: {path}"})


def run_udp_discovery_responder(hub: CameraFrameHub, http_port: int, discovery_port: int, stop_evt: threading.Event) -> None:
    """Reply to Android app UDP LAN broadcast packets so the phone finds the Pi 3B+ automatically."""
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    try:
        sock.bind(("0.0.0.0", discovery_port))
        sock.settimeout(1.0)
    except OSError as exc:
        LOG.warning("UDP discovery responder could not bind port %d: %s", discovery_port, exc)
        return

    LOG.info("UDP auto-discovery responder listening on UDP :%d", discovery_port)
    try:
        while not stop_evt.is_set():
            try:
                data, addr = sock.recvfrom(1024)
            except socket.timeout:
                continue
            except OSError:
                break
            if data.strip().startswith(DISCOVERY_MAGIC):
                status = hub.status_dict(http_port)
                reply = json.dumps(
                    {
                        "service": "pi-usbcam",
                        "hostname": status["hostname"],
                        "camera_connected": status["camera_connected"],
                        "camera_name": status["camera_name"],
                        "http_port": http_port,
                        "rtsp_port": status["rtsp_port"],
                        "rtsp_active": status["rtsp_active"],
                        "width": status["width"],
                        "height": status["height"],
                        "fps": status["fps_target"],
                        "cpu_temp_c": status["cpu_temp_c"],
                    }
                ).encode("utf-8")
                sock.sendto(reply, addr)
    finally:
        sock.close()


def parse_args() -> argparse.Namespace:
    p = argparse.ArgumentParser(description="Pi 3B+ Wireless USB/UVC Camera Streamer")
    p.add_argument("--host", default="0.0.0.0", help="HTTP bind address (default: 0.0.0.0)")
    p.add_argument("--port", type=int, default=8080, help="HTTP stream & API port (default: 8080)")
    p.add_argument("--rtsp-port", type=int, default=8554, help="Companion MediaMTX RTSP port (default: 8554)")
    p.add_argument("--discovery-port", type=int, default=DISCOVERY_PORT, help="UDP discovery port (default: 5055)")
    p.add_argument("--device", default="/dev/video0", help="Preferred V4L2 USB camera device (default: /dev/video0)")
    p.add_argument("--width", type=int, default=1280, help="Capture width (default: 1280)")
    p.add_argument("--height", type=int, default=720, help="Capture height (default: 720)")
    p.add_argument("--fps", type=int, default=30, help="Target FPS (default: 30)")
    p.add_argument("--quality", type=int, default=85, help="JPEG quality when encoding raw YUYV (default: 85)")
    return p.parse_args()


def main() -> None:
    args = parse_args()
    hub = CameraFrameHub(
        preferred_device=args.device,
        width=args.width,
        height=args.height,
        fps=args.fps,
        quality=args.quality,
        rtsp_port=args.rtsp_port,
    )
    hub.start()

    stop_evt = threading.Event()
    disc_thread = threading.Thread(
        target=run_udp_discovery_responder,
        args=(hub, args.port, args.discovery_port, stop_evt),
        daemon=True,
    )
    disc_thread.start()

    httpd = LowLatencyHTTPServer((args.host, args.port), StreamRequestHandler, hub)
    ip = get_primary_ip()
    LOG.info("Pi 3B+ Live USB Camera Streamer ready!")
    LOG.info("  MJPEG Stream : http://%s:%d/stream.mjpg", ip, args.port)
    LOG.info("  Snapshot URL : http://%s:%d/snapshot.jpg", ip, args.port)
    LOG.info("  Status API   : http://%s:%d/api/status", ip, args.port)
    LOG.info("  Web Monitor  : http://%s:%d/", ip, args.port)

    try:
        httpd.serve_forever()
    except KeyboardInterrupt:
        LOG.info("Shutting down...")
    finally:
        stop_evt.set()
        httpd.server_close()
        hub.stop()


if __name__ == "__main__":
    main()
