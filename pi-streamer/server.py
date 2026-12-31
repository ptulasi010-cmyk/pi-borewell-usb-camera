#!/usr/bin/env python3
"""
Pi 3B+ Wireless USB/UVC Camera Streamer & Control Server
========================================================
Optimized for Raspberry Pi 3B+ (1.4GHz Cortex-A53, 1GB RAM, USB 2.0 + 802.11ac Wi-Fi):
- Zero-reencode V4L2 MJPEG passthrough via FFmpeg (<5% CPU at 720p30/1080p30)
- Automatic fallback to OpenCV V4L2, rpicam-vid (CSI camera), or synthetic Borewell test camera
- TCP_NODELAY multipart MJPEG streaming (/stream.mjpg) & instant snapshots (/snapshot.jpg)
- JSON telemetry (/api/status) & live V4L2 camera reconfiguration (/api/config)
- UDP LAN broadcast responder (port 5055) for zero-config discovery from the Android app
- Interactive Web Monitor (/) mirroring the Android GPU ColorMatrix Auto-AWB & Borewell Preset
"""

from __future__ import annotations

import argparse
import glob
import io
import json
import logging
import math
import os
import shutil
import socket
import struct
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


def list_v4l2_devices() -> list[dict[str, str]]:
    """Enumerate V4L2 video capture devices (/dev/video*)."""
    devices: list[dict[str, str]] = []
    for path in sorted(glob.glob("/dev/video*")):
        dev_name = os.path.basename(path)
        sys_name_path = f"/sys/class/video4linux/{dev_name}/name"
        friendly = path
        if os.path.exists(sys_name_path):
            try:
                with open(sys_name_path, "r", encoding="utf-8") as f:
                    friendly = f.read().strip()
            except OSError:
                pass
        try:
            idx = int(dev_name.replace("video", ""))
            if idx >= 10:
                continue
        except ValueError:
            pass
        devices.append({"device": path, "name": friendly})
    return devices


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


def _generate_borewell_test_jpeg(width: int, height: int, frame_idx: int) -> bytes:
    """
    Generate an animated simulated IR-less Borewell UVC Probe feed (warm red/orange rock cast
    with a moving bright white LED glare hotspot) so GPU ColorMatrix Auto-AWB & Borewell Preset
    can be visually verified live even without physical camera hardware plugged in.
    """
    ts = time.strftime("%H:%M:%S")
    try:
        from PIL import Image, ImageDraw  # type: ignore

        # Render at 1/2 internal resolution and upscale for low CPU usage at 30 FPS
        rw = max(320, width // 2)
        rh = max(180, height // 2)
        # Warm IR-less red/orange rock shaft ambient cast (R=156, G=88, B=52)
        img = Image.new("RGB", (rw, rh), (156, 88, 52))
        draw = ImageDraw.Draw(img)

        cx, cy = rw // 2, rh // 2
        max_r = int(min(rw, rh) * 0.48)
        # Concentric borewell shaft strata rings scrolling with depth
        phase = (frame_idx * 3) % 36
        for r in range(max_r, 24, -18):
            rr = max(12, r - phase // 2)
            shade_scale = 0.55 + 0.45 * (rr / max_r)
            col = (
                min(255, int(182 * shade_scale)),
                min(255, int(98 * shade_scale)),
                min(255, int(58 * shade_scale)),
            )
            outline = (
                min(255, col[0] + 26),
                min(255, col[1] + 18),
                min(255, col[2] + 14),
            )
            draw.ellipse([cx - rr, cy - rr, cx + rr, cy + rr], fill=col, outline=outline, width=2)

        # Dark central shaft cavity
        cavity_r = max(18, int(min(rw, rh) * 0.13))
        draw.ellipse(
            [cx - cavity_r, cy - cavity_r, cx + cavity_r, cy + cavity_r],
            fill=(38, 22, 16),
            outline=(110, 62, 38),
            width=2,
        )

        # Simulated white LED ring glare hotspot drifting gently along shaft wall
        gx = int(cx + math.cos(frame_idx * 0.06) * (rw * 0.20))
        gy = int(cy + math.sin(frame_idx * 0.05) * (rh * 0.16))
        for halo_r, rgb in [
            (int(min(rw, rh) * 0.18), (225, 165, 125)),
            (int(min(rw, rh) * 0.12), (246, 224, 204)),
            (int(min(rw, rh) * 0.07), (255, 252, 248)),
        ]:
            draw.ellipse([gx - halo_r, gy - halo_r, gx + halo_r, gy + halo_r], fill=rgb)

        # Water table / mineral veins marker lines
        depth_m = 12.4 + (frame_idx % 300) * 0.02
        draw.rectangle([8, 8, rw - 9, rh - 9], outline=(215, 140, 95), width=2)
        draw.text((18, 14), f"PI 3B+ BOREWELL UVC PROBE SIM  [{width}x{height}]", fill=(255, 245, 235))
        draw.text((18, 32), f"DEPTH {depth_m:05.2f}m   {ts}   FRAME #{frame_idx}", fill=(255, 225, 190))

        if (rw, rh) != (width, height):
            img = img.resize((width, height), Image.Resampling.BILINEAR)
        buf = io.BytesIO()
        img.save(buf, format="JPEG", quality=82)
        return buf.getvalue()
    except ImportError:
        pass

    comment = f"PI3B+{width}x{height}#{frame_idx}@{ts}".encode("ascii")
    com_seg = b"\xff\xfe" + struct.pack(">H", len(comment) + 2) + comment
    minimal_jpeg_body = bytes.fromhex(
        "ffe000104a46494600010101004800480000"
        "ffdb004300100b0c0e0c0a100e0d0e1211101318281a181616183123251d283a333d3c39333837"
        "40485c4e404457453738506d51575f626768673e4d71797064785c656763"
        "ffc0000b080010001001011100"
        "ffc4001f0000010501010101010100000000000000000102030405060708090a0b"
        "ffc400b5100002010303020403050504040000017d010203000411051221314106135161072271"
        "14328191a1082342b1c11552d1f02433627282090a161718191a25262728292a3435363738393a"
        "434445664748494a535455565758595a636465666768696a737475767778797a83848586878889"
        "8a92939495969798999aa2a3a4a5a6a7a8a9aab2b3b4b5b6b7b8b9bac2c3c4c5c6c7c8c9cad2d3"
        "d4d5d6d7d8d9dae1e2e3e4e5e6e7e8e9eaf1f2f3f4f5f6f7f8f9fa"
        "ffda0008010100003f00d2cf20ffd9"
    )
    return SOI + com_seg + minimal_jpeg_body


class CameraFrameHub:
    """Thread-safe frame broadcaster supporting multiple concurrent Android viewers."""

    def __init__(
        self,
        device: str,
        width: int,
        height: int,
        fps: int,
        quality: int = 85,
        rtsp_port: int = 8554,
        force_test_pattern: bool = False,
    ) -> None:
        self.device = device
        self.width = width
        self.height = height
        self.fps = fps
        self.quality = quality
        self.rtsp_port = rtsp_port
        self.force_test_pattern = force_test_pattern

        self.backend = "initializing"
        self.camera_name = "USB Camera"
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
        if device and device != self.device:
            self.device = device
            need_restart = True
        if width and height and (width != self.width or height != self.height):
            self.width = int(width)
            self.height = int(height)
            need_restart = True
        if fps and fps != self.fps:
            self.fps = max(1, min(60, int(fps)))
            need_restart = True

        if need_restart:
            LOG.info("Reconfiguring camera -> %s %dx%d @ %dfps", self.device, self.width, self.height, self.fps)
            self.stop()
            self.start()

        ctrl_res = {}
        if controls:
            ctrl_res = apply_v4l2_controls(self.device, controls)
            self.controls.update(ctrl_res.get("applied", {}))

        return {"restarted": need_restart, "controls": ctrl_res, "status": self.status_dict(8080)}

    def _publish_frame(self, jpeg: bytes, fps_measure: float) -> None:
        with self._cond:
            self._latest_jpeg = jpeg
            self._frame_seq += 1
            self._fps_actual = round(fps_measure, 1)
            self._cond.notify_all()

    def wait_next_frame(self, last_seq: int, timeout: float = 2.0) -> tuple[int, bytes | None]:
        with self._cond:
            if self._frame_seq == last_seq:
                self._cond.wait(timeout=timeout)
            return self._frame_seq, self._latest_jpeg

    def get_snapshot(self) -> bytes | None:
        with self._cond:
            return self._latest_jpeg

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
            "device": self.device,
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
            "rtsp_active": is_port_open("127.0.0.1", self.rtsp_port),
            "apk_available": apk_exists,
            "available_devices": devs,
            "controls": self.controls,
        }

    def _detect_camera_name(self) -> None:
        for d in list_v4l2_devices():
            if d["device"] == self.device:
                self.camera_name = d["name"]
                return
        if self.force_test_pattern or not os.path.exists(self.device):
            self.camera_name = "Borewell UVC Probe (Simulated)"

    def _capture_loop(self) -> None:
        while not self._stop_evt.is_set():
            self._detect_camera_name()
            if not self.force_test_pattern and os.path.exists(self.device):
                if shutil.which("ffmpeg"):
                    ok = self._run_ffmpeg_v4l2(passthrough_mjpeg=True)
                    if not ok and not self._stop_evt.is_set():
                        self._run_ffmpeg_v4l2(passthrough_mjpeg=False)
                    continue
                if self._try_opencv_v4l2():
                    continue
            elif not self.force_test_pattern and shutil.which("rpicam-vid"):
                self._run_rpicam_mjpeg()
                continue

            self._run_synthetic_loop()

    def _stream_jpegs_from_pipe(self, cmd: list[str], backend_label: str) -> bool:
        LOG.info("Starting capture [%s]: %s", backend_label, " ".join(cmd))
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

    def _run_ffmpeg_v4l2(self, passthrough_mjpeg: bool) -> bool:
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
                self.device,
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
            self.device,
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

    def _try_opencv_v4l2(self) -> bool:
        try:
            import cv2  # type: ignore
        except ImportError:
            return False

        self.backend = "opencv-v4l2"
        cap = cv2.VideoCapture(self.device, cv2.CAP_V4L2)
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

    def _run_synthetic_loop(self) -> None:
        self.backend = "borewell-test-simulator"
        LOG.info(
            "Running simulated Borewell UVC camera (%dx%d @ %dfps). Plug in /dev/video0 on Pi 3B+ for live UVC capture.",
            self.width,
            self.height,
            self.fps,
        )
        interval = 1.0 / max(1, self.fps)
        idx = 0
        t_window = time.monotonic()
        frames = 0
        fps_est = float(self.fps)
        while not self._stop_evt.is_set():
            t0 = time.monotonic()
            idx += 1
            jpeg = _generate_borewell_test_jpeg(self.width, self.height, idx)
            frames += 1
            now = time.monotonic()
            if now - t_window >= 1.0:
                fps_est = frames / (now - t_window)
                frames = 0
                t_window = now
            self._publish_frame(jpeg, fps_est)
            sleep_for = interval - (time.monotonic() - t0)
            if sleep_for > 0:
                self._stop_evt.wait(sleep_for)


WEB_PREVIEW_HTML = """<!doctype html>
<html lang="en">
<head>
  <meta charset="utf-8" />
  <meta name="viewport" content="width=device-width,initial-scale=1" />
  <title>Pi 3B+ USB Camera & GPU Auto-AWB Live Monitor</title>
  <style>
    :root { color-scheme: dark; }
    * { box-sizing: border-box; }
    body { margin: 0; font-family: system-ui, -apple-system, sans-serif; background: #070b12; color: #e5ecf6; }
    header {
      padding: 12px 18px; background: #101724; border-bottom: 1px solid #1e2a40;
      display: flex; flex-wrap: wrap; gap: 10px; justify-content: space-between; align-items: center;
    }
    .pill {
      background: #073830; color: #22e6c3; padding: 5px 12px; border-radius: 999px;
      font-size: 12px; font-weight: 700; letter-spacing: 0.3px; display: inline-flex; align-items: center; gap: 7px;
    }
    .dot { width: 8px; height: 8px; border-radius: 50%; background: #22e6c3; display: inline-block; }
    main { max-width: 1080px; margin: 14px auto; padding: 0 14px 28px; }
    .stage {
      position: relative; background: #04060a; border: 1px solid #1e2a40; border-radius: 16px;
      overflow: hidden; min-height: 380px; display: flex; align-items: center; justify-content: center;
    }
    .video-row { display: flex; width: 100%; justify-content: center; align-items: center; }
    .video-row img {
      width: 100%; max-height: 64vh; object-fit: contain; display: block;
      filter: url(#gpuAwbFilter); transition: transform 0.18s ease;
    }
    .video-row.sbs img { width: 50%; }
    .grid-overlay {
      position: absolute; inset: 0; pointer-events: none; display: none;
      background-image:
        linear-gradient(to right, transparent 33.3%, rgba(255,255,255,0.24) 33.3%, rgba(255,255,255,0.24) 33.5%, transparent 33.5%, transparent 66.6%, rgba(255,255,255,0.24) 66.6%, rgba(255,255,255,0.24) 66.8%, transparent 66.8%),
        linear-gradient(to bottom, transparent 33.3%, rgba(255,255,255,0.24) 33.3%, rgba(255,255,255,0.24) 33.5%, transparent 33.5%, transparent 66.6%, rgba(255,255,255,0.24) 66.6%, rgba(255,255,255,0.24) 66.8%, transparent 66.8%);
    }
    .hud-bottom {
      position: absolute; left: 14px; bottom: 12px; background: rgba(0,0,0,0.62);
      padding: 5px 10px; border-radius: 7px; font-family: ui-monospace, monospace; font-size: 12px; color: #f1f5f9;
    }
    .dock {
      margin-top: 12px; background: #101724; border: 1px solid #1e2a40; border-radius: 16px; padding: 14px;
    }
    .chips { display: flex; flex-wrap: wrap; gap: 8px; align-items: center; }
    button, a.dl-btn {
      background: #182235; color: #e5ecf6; border: 1px solid #293852; border-radius: 999px;
      padding: 7px 14px; font-size: 12.5px; font-weight: 600; cursor: pointer; text-decoration: none;
      display: inline-flex; align-items: center; gap: 6px;
    }
    button:hover, a.dl-btn:hover { border-color: #22e6c3; }
    button.active { background: rgba(34,230,195,0.18); color: #22e6c3; border-color: #22e6c3; }
    a.dl-btn.primary { background: #22e6c3; color: #04221c; border-color: #22e6c3; font-weight: 700; }
    .stats { margin-top: 12px; display: grid; grid-template-columns: repeat(auto-fit, minmax(190px, 1fr)); gap: 10px; }
    .card { background: #101724; border: 1px solid #1e2a40; border-radius: 12px; padding: 12px; }
    .label { color: #8b9bb4; font-size: 11px; text-transform: uppercase; letter-spacing: 0.5px; }
    .val { font-size: 14px; font-weight: 600; margin-top: 4px; font-family: ui-monospace, monospace; word-break: break-all; }
  </style>
</head>
<body>
  <!-- Exact GPU 4x5 ColorMatrix matching Android ColorFilterUtil.kt -->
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
      <strong>Pi 3B+ Wireless USB Camera Monitor</strong>
      <span class="pill"><span class="dot"></span><span id="backend">LIVE • MJPEG</span></span>
    </div>
    <div style="display:flex;gap:8px;flex-wrap:wrap">
      <a class="dl-btn primary" href="/download/pi-usb-camera.apk" id="apkBtn">Download Android APK</a>
      <a class="dl-btn" href="/download/pi-3b-streamer.tar.gz">Download Pi 3B+ Bundle (.tar.gz)</a>
    </div>
  </header>

  <main>
    <div class="stage">
      <div class="video-row" id="videoRow">
        <img id="streamLeft" src="/stream.mjpg" crossorigin="anonymous" alt="Live Pi 3B+ USB Camera Stream" />
        <img id="streamRight" src="/stream.mjpg" crossorigin="anonymous" alt="Right Eye SBS" style="display:none" />
      </div>
      <div class="grid-overlay" id="gridOverlay"></div>
      <div class="hud-bottom" id="hudOverlay">Initializing GPU Auto-AWB...</div>
    </div>

    <div class="dock">
      <div class="chips">
        <button id="btnAwb" class="active" onclick="cycleAwb()">AWB: AUTO</button>
        <button id="btnRot" onclick="rotate90()">Rotate 0°</button>
        <button id="btnMirror" onclick="toggleMirror()">Mirror</button>
        <button id="btnSbs" onclick="toggleSbs()">SBS / FPV</button>
        <button id="btnGrid" onclick="toggleGrid()">Grid</button>
        <button onclick="saveCorrectedSnapshot()">Capture Snapshot (.jpg)</button>
        <button onclick="setPiRes(640,480,30)">640×480</button>
        <button onclick="setPiRes(1280,720,30)">1280×720</button>
        <button onclick="setPiRes(1920,1080,30)">1920×1080</button>
      </div>
    </div>

    <div class="stats">
      <div class="card"><div class="label">Camera / Backend</div><div class="val" id="cam">-</div></div>
      <div class="card"><div class="label">Resolution & Framerate</div><div class="val" id="res">-</div></div>
      <div class="card"><div class="label">GPU AWB Matrix Gains</div><div class="val" id="awbStats">-</div></div>
      <div class="card"><div class="label">Android Stream URL</div><div class="val" id="mjpeg">-</div></div>
    </div>
  </main>

  <canvas id="sampleCanvas" width="16" height="16" style="display:none"></canvas>
  <script>
    const BOREWELL_PRESET = { rGain: 0.82, gGain: 0.98, bGain: 1.20, brightnessOffset: -12.0, contrast: 1.08 };
    let awbMode = 'AUTO'; // AUTO -> BOREWELL -> OFF
    let cb = { ...BOREWELL_PRESET };
    let rot = 0, mirror = false, sbs = false, grid = false;
    let camLabel = 'Borewell UVC Probe';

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
      // SVG feColorMatrix offset column is normalized 0..1 (Android Compose ColorMatrix is 0..255)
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

    // Exact port of estimateAutoBalance() from Android ColorFilterUtil.kt (500ms 16x16 Gray-World + LED Glare Guard)
    function sampleAutoBalance() {
      if (awbMode !== 'AUTO') return;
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

    function toggleGrid() {
      grid = !grid;
      document.getElementById('btnGrid').classList.toggle('active', grid);
      document.getElementById('gridOverlay').style.display = grid ? 'block' : 'none';
    }

    function saveCorrectedSnapshot() {
      const img = document.getElementById('streamLeft');
      if (!img.naturalWidth) return;
      const c = document.createElement('canvas');
      c.width = img.naturalWidth;
      c.height = img.naturalHeight;
      const ctx = c.getContext('2d');
      ctx.filter = 'url(#gpuAwbFilter)';
      ctx.drawImage(img, 0, 0);
      const a = document.createElement('a');
      a.download = `IMG_${Date.now()}.jpg`;
      a.href = c.toDataURL('image/jpeg', 0.95);
      a.click();
    }

    async function setPiRes(w, h, fps) {
      await fetch('/api/config', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ width: w, height: h, fps })
      });
      setTimeout(() => {
        document.getElementById('streamLeft').src = '/stream.mjpg?t=' + Date.now();
        document.getElementById('streamRight').src = '/stream.mjpg?t=' + Date.now();
      }, 400);
    }

    async function pollStatus() {
      try {
        const r = await fetch('/api/status');
        const s = await r.json();
        camLabel = s.camera_name;
        document.getElementById('backend').textContent = `LIVE • ${s.backend} (${s.clients} clients)`;
        document.getElementById('cam').textContent = `${s.camera_name} (${s.device})`;
        document.getElementById('res').textContent = `${s.width}×${s.height} @ ${s.fps_actual} FPS`;
        document.getElementById('mjpeg').textContent = s.mjpeg_url;
        document.getElementById('apkBtn').style.display = s.apk_available ? 'inline-flex' : 'none';
      } catch (_) {}
    }

    setInterval(() => {
      const now = new Date().toISOString().replace('T', ' ').slice(0, 19);
      const badge = (awbMode === 'OFF') ? 'AWB OFF' :
        `AWB:${awbMode} [R${cb.rGain.toFixed(2)} G${cb.gGain.toFixed(2)} B${cb.bGain.toFixed(2)} E${cb.brightnessOffset >= 0 ? '+' : ''}${cb.brightnessOffset.toFixed(0)}]`;
      document.getElementById('hudOverlay').textContent = `${now}  •  ${camLabel}  •  ${badge}`;
    }, 500);

    applyGpuMatrix();
    setInterval(sampleAutoBalance, 500);
    pollStatus();
    setInterval(pollStatus, 2000);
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
                _, jpeg = hub.wait_next_frame(0, timeout=2.0)
            if jpeg is None:
                self._send_json(HTTPStatus.SERVICE_UNAVAILABLE, {"error": "No camera frame ready yet"})
                return
            self.send_response(HTTPStatus.OK)
            self.send_header("Content-Type", "image/jpeg")
            self.send_header("Content-Length", str(len(jpeg)))
            self.send_header("Cache-Control", "no-store, no-cache, must-revalidate, max-age=0")
            self.end_headers()
            self.wfile.write(jpeg)
            return

        if path in ("/stream.mjpg", "/video", "/mjpeg"):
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
                while True:
                    seq, jpeg = hub.wait_next_frame(seq, timeout=2.0)
                    if not jpeg:
                        continue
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
    p.add_argument("--device", default="/dev/video0", help="V4L2 USB camera device (default: /dev/video0)")
    p.add_argument("--width", type=int, default=1280, help="Capture width (default: 1280)")
    p.add_argument("--height", type=int, default=720, help="Capture height (default: 720)")
    p.add_argument("--fps", type=int, default=30, help="Target FPS (default: 30)")
    p.add_argument("--quality", type=int, default=85, help="JPEG quality when encoding raw YUYV (default: 85)")
    p.add_argument("--test-pattern", action="store_true", help="Force synthetic Borewell camera stream for testing")
    return p.parse_args()


def main() -> None:
    args = parse_args()
    hub = CameraFrameHub(
        device=args.device,
        width=args.width,
        height=args.height,
        fps=args.fps,
        quality=args.quality,
        rtsp_port=args.rtsp_port,
        force_test_pattern=args.test_pattern,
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
    LOG.info("Pi 3B+ USB Camera Streamer ready!")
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
