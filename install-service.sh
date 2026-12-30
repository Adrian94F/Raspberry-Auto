#!/usr/bin/env bash
# Installs AAscreen's wireless Android Auto mode as services that start at boot.
# Target: 64-bit Raspberry Pi OS (Bookworm or newer) with NetworkManager. Run as your normal user.

set -Eeuo pipefail

ROOT_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
PREFIX=/opt/aascreen
CONFIG_DIR=/etc/aascreen
CONFIG="$CONFIG_DIR/aascreen.conf"
STATE_DIR=/var/lib/aascreen
SERVICE_USER=aascreen
UNIT_DIR=/etc/systemd/system
POLKIT_RULE=/etc/polkit-1/rules.d/50-aascreen-networkmanager.rules
WIREPLUMBER_LUA=/etc/wireplumber/bluetooth.lua.d/80-aascreen.lua
WIREPLUMBER_CONF=/etc/wireplumber/wireplumber.conf.d/80-aascreen.conf
BLUEZ_CONF=/etc/bluetooth/main.conf
LOG_DIR=/var/log/aascreen
LOG_PATH="$LOG_DIR/aascreen.log"
LOGROTATE_CONF=/etc/logrotate.d/aascreen
# Bluetooth class of device: phone, smartphone. Some cars only list phones for projection.
PHONE_CLASS=0x5a020c

CAR_NAME=""
CAR_ADDRESS=""
PHONE_NAME=""
WIFI_INTERFACE=""
SKIP_BUILD=false
UNINSTALL=false
LOGGING=""
BT_TRACE=""

usage() {
    cat <<'EOF'
Usage: bash ./install-service.sh [options]

Installs AAscreen as boot services: a Bluetooth agent that keeps the Raspberry Pi visible and
pairable as a phone, and the wireless Android Auto projection that connects to your car.

  --car-name NAME        The car's Bluetooth name, exactly as shown (required on first install).
  --car-address MAC      Optional car Bluetooth address; used instead of the name when set.
  --phone-name NAME      The name the car sees for this Raspberry Pi (default AAscreen).
  --wifi-interface IF    Interface that joins the car's Wi-Fi hotspot (default wlan0).
  --log                  Write a timestamped debug log to /var/log/aascreen/aascreen.log (rotated).
  --no-log               Stop writing the log file (the systemd journal keeps the output).
  --bt-trace             Record all Bluetooth traffic (btmon) to /var/log/aascreen/hci-*.btsnoop for Wireshark.
  --no-bt-trace          Stop recording Bluetooth traffic.
  --skip-build           Install the existing app/build/install/app without building.
  --uninstall            Stop and remove the services and /opt/aascreen (keeps config and keys).
  -h, --help             Show this help.

Settings are stored in /etc/aascreen/aascreen.conf; edit it and restart the services to change them.
EOF
}

die() {
    echo "Error: $*" >&2
    exit 1
}

warn() {
    echo "Warning: $*" >&2
}

while [[ $# -gt 0 ]]; do
    case "$1" in
        --car-name) CAR_NAME="${2:?--car-name needs a value}"; shift 2 ;;
        --car-address) CAR_ADDRESS="${2:?--car-address needs a value}"; shift 2 ;;
        --phone-name) PHONE_NAME="${2:?--phone-name needs a value}"; shift 2 ;;
        --wifi-interface) WIFI_INTERFACE="${2:?--wifi-interface needs a value}"; shift 2 ;;
        --log) LOGGING=on; shift ;;
        --no-log) LOGGING=off; shift ;;
        --bt-trace) BT_TRACE=on; shift ;;
        --no-bt-trace) BT_TRACE=off; shift ;;
        --skip-build) SKIP_BUILD=true; shift ;;
        --uninstall) UNINSTALL=true; shift ;;
        -h|--help) usage; exit 0 ;;
        *) usage >&2; exit 2 ;;
    esac
done

[[ "$(id -u)" -ne 0 ]] || die "run this script as your normal user (for example pi); it uses sudo where needed."
command -v sudo >/dev/null 2>&1 || die "sudo is required."
[[ "$(uname -s)" == "Linux" ]] || die "this installer is for Raspberry Pi OS (Linux)."

uninstall() {
    sudo systemctl disable --now aascreen.service aascreen-bt-agent.service aascreen-btmon.service >/dev/null 2>&1 || true
    sudo rm -f "$UNIT_DIR/aascreen.service" "$UNIT_DIR/aascreen-bt-agent.service" "$UNIT_DIR/aascreen-btmon.service" "$POLKIT_RULE" \
        "$WIREPLUMBER_LUA" "$WIREPLUMBER_CONF" "$LOGROTATE_CONF"
    sudo systemctl daemon-reload
    if id -u "$SERVICE_USER" >/dev/null 2>&1; then
        sudo loginctl disable-linger "$SERVICE_USER" || true
    fi
    if [[ -f "$BLUEZ_CONF.aascreen-backup" ]]; then
        sudo mv "$BLUEZ_CONF.aascreen-backup" "$BLUEZ_CONF"
        sudo systemctl restart bluetooth.service || true
    fi
    if command -v nmcli >/dev/null 2>&1; then
        sudo nmcli connection delete id aascreen-car >/dev/null 2>&1 || true
    fi
    sudo rm -rf "$PREFIX"
    echo "Removed the AAscreen services and $PREFIX."
    echo "Kept $CONFIG_DIR, $STATE_DIR (phone keys, trusted car certificate), $LOG_DIR and the $SERVICE_USER user."
}

if [[ "$UNINSTALL" == true ]]; then
    uninstall
    exit 0
fi

[[ "$(uname -m)" == "aarch64" ]] || die "64-bit Raspberry Pi OS is required (uname -m must report aarch64)."
command -v apt-get >/dev/null 2>&1 || die "APT is required (Raspberry Pi OS)."
for value in "$CAR_NAME" "$CAR_ADDRESS" "$PHONE_NAME" "$WIFI_INTERFACE"; do
    [[ "$value" != *$'\n'* && "$value" != *$'\r'* ]] || die "option values cannot contain line breaks."
done

if ! sudo test -f "$CONFIG" && [[ -z "$CAR_NAME" && -z "$CAR_ADDRESS" ]]; then
    if [[ -t 0 ]]; then
        read -r -p "Car Bluetooth name (exactly as the car or your phone shows it): " CAR_NAME
    fi
    [[ -n "$CAR_NAME" ]] || die "give the car's Bluetooth name with --car-name \"NAME\"."
fi

echo "== Installing JDK and build tools"
bash "$ROOT_DIR/install-dependencies.sh"

echo "== Installing Bluetooth, audio gateway and Wi-Fi tools"
sudo apt-get install -y bluez python3 python3-dbus python3-gi pipewire wireplumber libspa-0.2-bluetooth iw rfkill iproute2 logrotate i2c-tools

echo "== Enabling I2C for the optional status display"
if command -v raspi-config >/dev/null 2>&1; then
    # get_i2c prints 0 when I2C is already enabled.
    if [[ "$(sudo raspi-config nonint get_i2c 2>/dev/null || true)" != 0 ]]; then
        sudo raspi-config nonint do_i2c 0 || warn "could not enable I2C; the status display stays off."
    fi
else
    warn "raspi-config was not found; enable I2C yourself to use the status display."
fi

systemctl is-active --quiet NetworkManager.service ||
    die "NetworkManager must be running (default since Raspberry Pi OS Bookworm; enable it in raspi-config > Advanced Options > Network Config)."
command -v nmcli >/dev/null 2>&1 || die "nmcli was not found."

if [[ "$SKIP_BUILD" == false ]]; then
    echo "== Building the application"
    bash "$ROOT_DIR/gradlew" -p "$ROOT_DIR" :app:installDist
fi
[[ -x "$ROOT_DIR/app/build/install/app/bin/app" ]] || die "app/build/install/app is missing; run without --skip-build."

echo "== Creating the $SERVICE_USER service user"
if ! id -u "$SERVICE_USER" >/dev/null 2>&1; then
    sudo useradd --system --user-group --home-dir "$STATE_DIR" --create-home --shell /usr/sbin/nologin "$SERVICE_USER"
fi
for group in bluetooth netdev audio i2c; do
    if getent group "$group" >/dev/null; then
        sudo usermod -aG "$group" "$SERVICE_USER"
    fi
done
sudo chmod 0700 "$STATE_DIR"

echo "== Installing files"
sudo install -d -m 0755 "$PREFIX" "$PREFIX/bin" "$PREFIX/share"
sudo rm -rf "$PREFIX/app.new"
sudo cp -R "$ROOT_DIR/app/build/install/app" "$PREFIX/app.new"
sudo chown -R root:root "$PREFIX/app.new"
sudo rm -rf "$PREFIX/app"
sudo mv "$PREFIX/app.new" "$PREFIX/app"
sudo install -m 0755 "$ROOT_DIR/deploy/aascreen-bt" "$PREFIX/bin/aascreen-bt"
sudo install -m 0644 "$ROOT_DIR/tests/test-pattern.h264" "$PREFIX/share/test-pattern.h264"
sudo install -m 0644 "$ROOT_DIR/deploy/aascreen.service" "$ROOT_DIR/deploy/aascreen-bt-agent.service" \
    "$ROOT_DIR/deploy/aascreen-btmon.service" "$UNIT_DIR/"
sudo install -d -m 0755 "$(dirname "$POLKIT_RULE")"
sudo install -m 0644 "$ROOT_DIR/deploy/50-aascreen-networkmanager.rules" "$POLKIT_RULE"
sudo install -D -m 0644 "$ROOT_DIR/deploy/aascreen.logrotate" "$LOGROTATE_CONF"

echo "== Writing $CONFIG"
sudo install -d -m 0750 -o root -g "$SERVICE_USER" "$CONFIG_DIR"
if ! sudo test -f "$CONFIG"; then
    sudo install -m 0640 -o root -g "$SERVICE_USER" "$ROOT_DIR/deploy/aascreen.conf" "$CONFIG"
fi

set_config() {
    sudo python3 - "$CONFIG" "$1" "$2" <<'PY'
import re
import sys

path, key, value = sys.argv[1:]
with open(path, encoding="utf-8") as file:
    lines = file.read().splitlines()
entry = f'{key}="{value}"'
for index, line in enumerate(lines):
    if re.match(rf"\s*{key}\s*=", line):
        lines[index] = entry
        break
else:
    lines.append(entry)
with open(path, "w", encoding="utf-8") as file:
    file.write("\n".join(lines) + "\n")
PY
}

# The value of KEY in the config, without surrounding quotes (as the app reads it).
config_value() {
    sudo sed -nE "s/^[[:space:]]*$1[[:space:]]*=[[:space:]]*(.*[^[:space:]])[[:space:]]*\$/\1/p" "$CONFIG" | tail -n 1 |
        sed -E "s/^\"(.*)\"\$/\1/; s/^'(.*)'\$/\1/"
}

[[ -z "$CAR_NAME" ]] || set_config CAR_BT_NAME "$CAR_NAME"
[[ -z "$CAR_ADDRESS" ]] || set_config CAR_BT_ADDRESS "$CAR_ADDRESS"
[[ -z "$PHONE_NAME" ]] || set_config PHONE_NAME "$PHONE_NAME"
[[ -z "$WIFI_INTERFACE" ]] || set_config WIFI_INTERFACE "$WIFI_INTERFACE"
case "$LOGGING" in
    on) set_config LOG_FILE "$LOG_PATH" ;;
    off) set_config LOG_FILE "" ;;
esac
sudo -u "$SERVICE_USER" "$PREFIX/bin/aascreen-bt" check --config "$CONFIG" ||
    die "fix $CONFIG (for example: sudo nano $CONFIG), then run this script again."

echo "== Configuring Bluetooth as a phone"
if [[ -f "$BLUEZ_CONF" ]]; then
    sudo test -f "$BLUEZ_CONF.aascreen-backup" || sudo cp -p "$BLUEZ_CONF" "$BLUEZ_CONF.aascreen-backup"
    if grep -qE '^[[:space:]]*#?[[:space:]]*Class[[:space:]]*=' "$BLUEZ_CONF"; then
        sudo sed -i -E "s/^[[:space:]]*#?[[:space:]]*Class[[:space:]]*=.*/Class = $PHONE_CLASS/" "$BLUEZ_CONF"
    else
        sudo sed -i "/^\[General\]/a Class = $PHONE_CLASS" "$BLUEZ_CONF"
    fi
else
    warn "$BLUEZ_CONF not found; the car may not show the Raspberry Pi as a phone."
fi

echo "== Configuring the hands-free audio gateway (PipeWire)"
wireplumber_version="$(wireplumber --version 2>/dev/null | grep -oE '[0-9]+\.[0-9]+' | head -n 1 || true)"
if [[ "$wireplumber_version" == 0.4 ]]; then
    sudo install -D -m 0644 "$ROOT_DIR/deploy/wireplumber/80-aascreen.lua" "$WIREPLUMBER_LUA"
    sudo rm -f "$WIREPLUMBER_CONF"
else
    sudo install -D -m 0644 "$ROOT_DIR/deploy/wireplumber/80-aascreen.conf" "$WIREPLUMBER_CONF"
    sudo rm -f "$WIREPLUMBER_LUA"
fi
sudo systemctl --global enable pipewire.service wireplumber.service >/dev/null 2>&1 ||
    warn "could not enable PipeWire user services."
sudo loginctl enable-linger "$SERVICE_USER"
service_uid="$(id -u "$SERVICE_USER")"

echo "== Starting services"
sudo rfkill unblock bluetooth || true
sudo systemctl daemon-reload
sudo systemctl restart bluetooth.service
sudo systemctl start "user@$service_uid.service"
sudo systemctl --user -M "$SERVICE_USER@" restart pipewire.service wireplumber.service ||
    warn "could not restart PipeWire for $SERVICE_USER; hands-free may need a reboot."
case "$BT_TRACE" in
    on)
        command -v btmon >/dev/null 2>&1 || die "btmon was not found (it is part of the bluez package)."
        sudo systemctl enable aascreen-btmon.service
        sudo systemctl restart aascreen-btmon.service
        ;;
    off) sudo systemctl disable --now aascreen-btmon.service ;;
esac
sudo systemctl enable aascreen-bt-agent.service aascreen.service
sudo systemctl restart aascreen-bt-agent.service aascreen.service

echo "== Checks"
interface="$(config_value WIFI_INTERFACE)"
interface="${interface:-wlan0}"
if ! ip link show "$interface" >/dev/null 2>&1; then
    warn "Wi-Fi interface $interface does not exist (set WIFI_INTERFACE in $CONFIG)."
else
    phy="$(iw dev "$interface" info 2>/dev/null | awk '/wiphy/ { print "phy" $2 }' || true)"
    [[ -n "$phy" ]] || warn "$interface is not a Wi-Fi interface (set WIFI_INTERFACE in $CONFIG)."
    bands="$( [[ -z "$phy" ]] || iw phy "$phy" info 2>/dev/null || true)"
    if [[ -n "$bands" ]] && ! awk '/\* 5[0-9][0-9][0-9](\.[0-9]+)? MHz/ && !/disabled/ { found = 1 } END { exit !found }' <<<"$bands"; then
        warn "$interface supports 2.4 GHz only. Car hotspots for wireless Android Auto are usually 5 GHz:" \
            "connect a 5 GHz USB Wi-Fi adapter and set WIFI_INTERFACE (Raspberry Pi 3 Model B has 2.4 GHz only)."
    fi
    route="$(ip route get 1.1.1.1 2>/dev/null || true)"
    if [[ "$(awk '{ for (i = 1; i < NF; i++) if ($i == "dev") { print $(i + 1); exit } }' <<<"$route")" == "$interface" ]]; then
        warn "$interface carries this Raspberry Pi's network (and probably your SSH session)." \
            "It leaves that network whenever it joins the car's hotspot; use Ethernet or another adapter for SSH."
    fi
fi
sleep 5
adapter_info="$(bluetoothctl show 2>/dev/null || true)"
if [[ "${adapter_info,,}" == *"handsfree audio gateway"* ]]; then
    echo "Hands-free audio gateway: registered"
else
    warn "the hands-free audio gateway is not registered yet; some cars start Android Auto only after hands-free connects." \
        "Check: sudo systemctl --user -M $SERVICE_USER@ status wireplumber"
fi
systemctl --no-pager --lines=0 status aascreen-bt-agent.service aascreen.service || true

log_file="$(config_value LOG_FILE)"
if [[ -n "$log_file" && "$log_file" != "$LOG_DIR"/* ]]; then
    warn "LOG_FILE=$log_file is outside $LOG_DIR, where the services cannot write."
fi

if systemctl is-enabled --quiet aascreen-btmon.service 2>/dev/null; then
    bt_trace="on, $LOG_DIR/hci-*.btsnoop (open in Wireshark; contains Bluetooth pairing keys, share with care)"
else
    bt_trace="off (enable with: bash ./install-service.sh --bt-trace --skip-build)"
fi

cat <<EOF

Installed. Both services start at boot.
  1. On the car: open Bluetooth > add a phone, and pick "$(config_value PHONE_NAME)",
     or put the car in pairing mode and the Raspberry Pi pairs with the configured car itself.
     Confirm the passkey on the car (it is logged by: journalctl -u aascreen-bt-agent).
  2. Enable wireless Android Auto for this phone in the car if it asks.
Logs:      journalctl -u aascreen -u aascreen-bt-agent -f
Log file:  ${log_file:-off (enable with: bash ./install-service.sh --log --skip-build)}
HCI trace: $bt_trace
Settings:  sudo nano $CONFIG && sudo systemctl restart aascreen-bt-agent aascreen
Remove:    bash ./install-service.sh --uninstall
EOF
