#!/usr/bin/env bash
# Publishes USB/UVC camera (/dev/video0) or Pi CSI camera to MediaMTX RTSP (rtsp://127.0.0.1:8554/cam)
# Tuned specifically for Raspberry Pi 3B+ BCM2837 VideoCore IV hardware H.264 encoder (h264_v4l2m2m).

set -euo pipefail

DEVICE="${CAM_DEVICE:-/dev/video0}"
WIDTH="${CAM_WIDTH:-1280}"
HEIGHT="${CAM_HEIGHT:-720}"
FPS="${CAM_FPS:-30}"
BITRATE="${CAM_BITRATE:-2500k}"
RTSP_TARGET="${RTSP_TARGET:-rtsp://127.0.0.1:8554/cam}"

if [[ -e "${DEVICE}" ]]; then
  # Check if USB camera natively outputs H.264 (zero Pi CPU encoding!)
  if command -v v4l2-ctl >/dev/null 2>&1 && v4l2-ctl -d "${DEVICE}" --list-formats 2>/dev/null | grep -qi "H264"; then
    echo "[pi-usbcam] Native H.264 UVC stream detected on ${DEVICE} — using zero-CPU passthrough"
    exec ffmpeg -hide_banner -loglevel warning \
      -fflags nobuffer -flags low_delay \
      -f v4l2 -input_format h264 -framerate "${FPS}" -video_size "${WIDTH}x${HEIGHT}" -i "${DEVICE}" \
      -c:v copy \
      -f rtsp -rtsp_transport tcp "${RTSP_TARGET}"
  fi

  # Check if Pi 3B+ VideoCore IV hardware H.264 V4L2 M2M encoder (/dev/video11) is available
  if [[ -e /dev/video11 ]] && ffmpeg -hide_banner -encoders 2>/dev/null | grep -q "h264_v4l2m2m"; then
    echo "[pi-usbcam] Encoding ${DEVICE} via Pi 3B+ hardware h264_v4l2m2m -> ${RTSP_TARGET}"
    exec ffmpeg -hide_banner -loglevel warning \
      -fflags nobuffer -flags low_delay \
      -f v4l2 -input_format mjpeg -framerate "${FPS}" -video_size "${WIDTH}x${HEIGHT}" -i "${DEVICE}" \
      -pix_fmt yuv420p -c:v h264_v4l2m2m -num_output_buffers 16 -num_capture_buffers 8 -b:v "${BITRATE}" \
      -f rtsp -rtsp_transport tcp "${RTSP_TARGET}"
  fi

  # Software ultrafast zerolatency libx264 fallback (use 640x480 or 1280x720 on Pi 3B+ if HW encoder unavailable)
  echo "[pi-usbcam] Encoding ${DEVICE} via libx264 ultrafast zerolatency -> ${RTSP_TARGET}"
  exec ffmpeg -hide_banner -loglevel warning \
    -fflags nobuffer -flags low_delay \
    -f v4l2 -framerate "${FPS}" -video_size "${WIDTH}x${HEIGHT}" -i "${DEVICE}" \
    -pix_fmt yuv420p -c:v libx264 -preset ultrafast -tune zerolatency -g "${FPS}" -b:v "${BITRATE}" \
    -f rtsp -rtsp_transport tcp "${RTSP_TARGET}"
fi

# Fallback to Raspberry Pi CSI ribbon camera if no USB V4L2 camera is plugged in
if command -v rpicam-vid >/dev/null 2>&1; then
  echo "[pi-usbcam] Streaming Pi CSI camera via rpicam-vid -> ${RTSP_TARGET}"
  exec bash -c "rpicam-vid -t 0 --nopreview --inline --width ${WIDTH} --height ${HEIGHT} --framerate ${FPS} --codec h264 -o - | \
    ffmpeg -hide_banner -loglevel warning -fflags nobuffer -f h264 -i - -c:v copy -f rtsp -rtsp_transport tcp ${RTSP_TARGET}"
fi

echo "[pi-usbcam] ERROR: No /dev/video0 USB camera or rpicam-vid CSI camera found." >&2
exit 1
