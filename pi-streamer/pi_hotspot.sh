#!/usr/bin/env bash
# Optional standalone Wi-Fi Hotspot creator for Raspberry Pi 3B+ (Raspberry Pi OS Bookworm / NetworkManager)
# Turns the Pi 3B+ into its own 5GHz / 2.4GHz Wi-Fi Access Point (10.42.0.1) so your Android phone
# can connect directly to the Pi anywhere outdoors without needing a home Wi-Fi router!

set -euo pipefail

SSID="${1:-Pi3B-USBCam}"
PASSWORD="${2:-picamera123}"
BAND="${3:-bg}" # Use 'bg' (2.4GHz, maximum range) or 'a' (5GHz on Pi 3B+ CYW43455, lower interference & higher throughput)

if ! command -v nmcli >/dev/null 2>&1; then
  echo "Error: nmcli (NetworkManager) is required (default on Raspberry Pi OS Bookworm)." >&2
  exit 1
fi

echo "Configuring Wi-Fi Hotspot '${SSID}' on wlan0 (Band: ${BAND})..."
sudo nmcli con delete "pi-usbcam-ap" >/dev/null 2>&1 || true
sudo nmcli dev wifi hotspot ifname wlan0 con-name "pi-usbcam-ap" ssid "${SSID}" band "${BAND}" password "${PASSWORD}"
sudo nmcli con modify "pi-usbcam-ap" connection.autoconnect yes

echo ""
echo "Hotspot ready!"
echo "  SSID       : ${SSID}"
echo "  Password   : ${PASSWORD}"
echo "  Pi 3B+ IP  : 10.42.0.1"
echo "  MJPEG URL  : http://10.42.0.1:8080/stream.mjpg"
echo "  RTSP URL   : rtsp://10.42.0.1:8554/cam"
echo "Connect your Android phone to '${SSID}' and tap 'Scan for Pi 3B+' in the app!"
