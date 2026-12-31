#!/usr/bin/env bash
# One-command Raspberry Pi 3B+ installer for Borewell USB Camera & Optical-Flow Depth Server
# Listens simultaneously on ports 5000, 8080, and 80 + UDP :5055 auto-discovery.

set -euo pipefail

INSTALL_DIR="/opt/pi-usbcam"

echo "=== Installing dependencies for Pi 3B+ Borewell Camera Server ==="
sudo apt-get update
sudo apt-get install -y python3 python3-flask python3-opencv python3-numpy ffmpeg v4l-utils curl tar

sudo mkdir -p "${INSTALL_DIR}" /home/pi/captures
sudo cp borewell_server.py server.py start_rtsp.sh mediamtx.yml "${INSTALL_DIR}/"
sudo chmod +x "${INSTALL_DIR}/borewell_server.py" "${INSTALL_DIR}/server.py" "${INSTALL_DIR}/start_rtsp.sh"

sudo cp pi-usbcam.service /etc/systemd/system/pi-usbcam.service
sudo systemctl daemon-reload
sudo systemctl enable --now pi-usbcam.service

PI_IP="$(hostname -I | awk '{print $1}')"
echo ""
echo "=========================================================="
echo " Pi 3B+ Borewell Wireless Camera Server is RUNNING!"
echo "   Port 5000 : http://${PI_IP}:5000/video_feed"
echo "   Port 8080 : http://${PI_IP}:8080/video_feed"
echo "   Port 80   : http://${PI_IP}/video_feed"
echo "   Telemetry : http://${PI_IP}:5000/telemetry"
echo "=========================================================="
