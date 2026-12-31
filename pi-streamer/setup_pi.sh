#!/usr/bin/env bash
# One-command Raspberry Pi 3B+ installer for Pi USB Camera Streamer (MJPEG + Optional MediaMTX RTSP)
# Supports Raspberry Pi OS Bookworm / Bullseye (32-bit armhf or 64-bit arm64).

set -euo pipefail

INSTALL_DIR="/opt/pi-usbcam"
MEDIAMTX_VER="v1.11.3"

echo "=== Installing dependencies for Pi 3B+ USB Camera Streamer ==="
sudo apt-get update
sudo apt-get install -y python3 python3-pil ffmpeg v4l-utils curl tar

sudo mkdir -p "${INSTALL_DIR}"
sudo cp server.py start_rtsp.sh mediamtx.yml "${INSTALL_DIR}/"
sudo chmod +x "${INSTALL_DIR}/server.py" "${INSTALL_DIR}/start_rtsp.sh"

# Install MediaMTX lightweight single-binary RTSP server if desired
ARCH="$(uname -m)"
MTX_ARCH=""
if [[ "${ARCH}" == "aarch64" ]]; then
  MTX_ARCH="arm64v8"
elif [[ "${ARCH}" == "armv7l" ]]; then
  MTX_ARCH="armv7"
fi

if [[ -n "${MTX_ARCH}" ]] && [[ ! -x "${INSTALL_DIR}/mediamtx" ]]; then
  echo "=== Downloading MediaMTX (${MTX_ARCH}) for H.264 RTSP support ==="
  TMP_TGZ="/tmp/mediamtx.tar.gz"
  curl -fsSL "https://github.com/bluenviron/mediamtx/releases/download/${MEDIAMTX_VER}/mediamtx_${MEDIAMTX_VER}_linux_${MTX_ARCH}.tar.gz" -o "${TMP_TGZ}"
  sudo tar -xzf "${TMP_TGZ}" -C "${INSTALL_DIR}" mediamtx
  rm -f "${TMP_TGZ}"

  sudo tee /etc/systemd/system/pi-usbcam-rtsp.service >/dev/null <<'EOF'
[Unit]
Description=Pi 3B+ MediaMTX Low-Latency RTSP Server
After=network-online.target

[Service]
Type=simple
WorkingDirectory=/opt/pi-usbcam
ExecStart=/opt/pi-usbcam/mediamtx /opt/pi-usbcam/mediamtx.yml
Restart=always
RestartSec=2

[Install]
WantedBy=multi-user.target
EOF
  sudo systemctl daemon-reload
  sudo systemctl enable --now pi-usbcam-rtsp.service
fi

sudo cp pi-usbcam.service /etc/systemd/system/pi-usbcam.service
sudo systemctl daemon-reload
sudo systemctl enable --now pi-usbcam.service

PI_IP="$(hostname -I | awk '{print $1}')"
echo ""
echo "=========================================================="
echo " Pi 3B+ Wireless USB Camera Streamer is RUNNING!"
echo "   MJPEG URL (Android) : http://${PI_IP}:8080/stream.mjpg"
echo "   RTSP URL  (Android) : rtsp://${PI_IP}:8554/cam"
echo "   Status / Discovery  : UDP :5055 + http://${PI_IP}:8080/api/status"
echo "=========================================================="
