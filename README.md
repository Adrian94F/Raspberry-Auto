# AAscreen simulator prototype

GPL-3.0-only experimental Linux/JVM phone-side projection. This milestone sends an existing H.264
elementary stream to the included simulated head unit over loopback TCP, reports its touch input,
and handles video focus. It does **not** capture a desktop, encode video, play audio, or implement a
complete phone UI. An experimental wireless mode (see "Wireless Android Auto service") connects to a
car over Bluetooth and Wi-Fi, but it has not been tested with a real car. Kia Rio IV 2021 head-unit
wireless support and compatibility are unverified. Do not use this prototype while driving.

## Requirements and setup

JDK 21, network access on the first Gradle run (wrapper and dependencies); no Android SDK or
installed Gradle is needed. The wrapper verifies the Gradle distribution checksum. Commands below
are for Linux; use `gradlew.bat` instead of `sh ./gradlew` on Windows.

### Raspberry Pi OS (Bash)

Use the 64-bit Raspberry Pi OS (`uname -m` should report `aarch64`) and JDK 21.
Run the dependency installer from the project root:

```bash
bash ./install-dependencies.sh
```

The script installs JDK 21, Git, curl, unzip and Python 3, then downloads the exact
Gradle version configured by the wrapper. On Raspberry Pi OS releases whose base APT
repository does not contain OpenJDK 21, it installs Temurin 21 from the signed
Adoptium repository. No separate system Gradle installation is needed. It supports
APT, DNF, Zypper, Pacman, APK and Homebrew. To verify dependencies without changing
the system, run `bash ./install-dependencies.sh --check-only`.

The Gradle build downloads a native `protoc`; its configured release does not provide a
32-bit ARM binary. Building and running on a Raspberry Pi have not yet been verified.
Copy the project, including `tests/test-pattern.h264`, to the Pi and run these commands
from its root directory:

```bash
java -version
bash ./gradlew :app:installDist
bash ./app/build/install/app/bin/app --init-credentials simulator-credentials
```

The last command is needed only once and fails if the directory already exists. Start the
phone-side prototype in one terminal:

```bash
bash ./app/build/install/app/bin/app --video tests/test-pattern.h264 --port 5277
```

In another terminal, from the same directory, run the simulated head unit:

```bash
bash ./app/build/install/app/bin/app --simulator --port 5277 --touch 320,240 --output received.h264
```

The output file must not already exist. Check the phone terminal for `Session RUNNING`,
`Video focus: PROJECTED` and input events. Stop both processes with Ctrl-C. The simulator
writes the received stream to a file; it does not display a window. This does not yet
connect to a real head unit.

Create a **new**, private credentials directory (its parent must exist):

```sh
sh ./gradlew :app:run --args="--init-credentials simulator-credentials"
```

This generates independent phone and simulated head-unit identities, not third-party keys. Existing
directories are never overwritten. On POSIX, the directory is mode 0700 and private keys mode 0600;
on Windows, inherited ACLs apply. Keep the directory private and out of version control; deleting it
invalidates the pair. Both endpoints load their own key and explicitly pin the other generated
certificate; unknown or expired certificates are rejected, without trust-on-first-use. Do not
share the private keys. The included simulator is for a trusted local machine.

Provide a raw Annex-B H.264 stream of at most 64 MiB with SPS and PPS before the first IDR picture,
one slice per picture, 1280x720, 30 fps. There is no decoding, resolution verification, timing
metadata, live input or frame-rate conversion. The full file is loaded into memory and looped;
the sender uses a fixed approximate 30 fps. For example, on a machine with ffmpeg installed:

```sh
ffmpeg -f lavfi -i testsrc=size=1280x720:rate=30 -t 10 -pix_fmt yuv420p -c:v libx264 -profile:v baseline -x264-params "slices=1:keyint=30:scenecut=0" -f h264 demo.h264
```

In one terminal:

```sh
sh ./gradlew :app:run --args="--video demo.h264 --port 5277"
```

It listens **only on 127.0.0.1**, not all interfaces, and serves one connection at a time.
Default port is 5277. Relative paths resolve from this project directory. Specify a different
credentials directory with `--credentials <directory>` on both sides.

In another terminal:

```sh
sh ./gradlew :app:run --args="--simulator --port 5277 --touch 320,240 --output received.h264"
```

The simulator connects to 127.0.0.1; `--output` writes received codec configuration and video
bytes to a **new** file (it will not overwrite), but does not display/decode them. `--touch x,y`
sends one down/up pair in 1280x720 video coordinates after the first frame; the phone logs input.
These options are optional. Stop each process with Ctrl-C. The first terminal logs readiness,
session state and focus; the second logs reception. This tests the simulator protocol path, not
real head-unit interoperability or wireless operation.

## Wireless Android Auto service (Raspberry Pi, experimental)

The Raspberry Pi acts as the **phone**. Being visible for Bluetooth pairing is only the first step;
wireless Android Auto also needs:

1. **Pairing (bonding)** with the car. The installed agent accepts pairing only from the configured
   car and confirms the passkey automatically (it is logged; compare it with the car's screen).
2. **Hands-free (HFP)**. Many cars start wireless Android Auto only once a phone's hands-free profile
   is connected, so PipeWire runs a hands-free audio gateway for the service user.
3. **The Android Auto Bluetooth service** (RFCOMM, UUID `4de17a00-52cb-11e6-bdf4-0800200c9a66`). The
   Raspberry Pi starts this connection, which is why the car's Bluetooth name (or address) is
   configured. Over it, the car sends its Wi-Fi hotspot name, password and server address.
4. **Joining the car's Wi-Fi hotspot** through NetworkManager. The password is not saved. Car
   hotspots are usually **5 GHz**. The Raspberry Pi 3 Model B has 2.4 GHz Wi-Fi only, so it needs a
   5 GHz USB Wi-Fi adapter (set `WIFI_INTERFACE`, for example `wlan1`). While that interface is on
   the car's hotspot it is not on your home network, so use Ethernet or another adapter for SSH.
5. **The Android Auto session** over TCP/TLS to the car. The phone identity is a self-signed certificate
   created on first start; the car's certificate is trusted on first use and pinned in
   `/var/lib/aascreen/headunit-pins`. Whether a given car accepts a non-Google phone certificate is
   unverified.

The projected picture is the looped H.264 file from `VIDEO`. Its resolution must match
`VIDEO_RESOLUTION` and one the car offers (many 8-inch head units use 800x480). For example:

```sh
ffmpeg -f lavfi -i testsrc=size=800x480:rate=30 -t 10 -pix_fmt yuv420p -c:v libx264 -profile:v baseline -x264-params "slices=1:keyint=30:scenecut=0" -f h264 car-800x480.h264
```

### Install

On 64-bit Raspberry Pi OS Bookworm or newer, preferably Lite, with NetworkManager (the default), run
as your normal user from the project directory:

```bash
bash ./install-service.sh --car-name "EXACT CAR BLUETOOTH NAME" --wifi-interface wlan1
```

The installer builds the app and installs Bluetooth, PipeWire and Wi-Fi tools. It creates the
`aascreen` system user and installs these files:

- the app and helper in `/opt/aascreen`;
- the configuration in `/etc/aascreen/aascreen.conf`;
- the services `aascreen-bt-agent` (pairing agent) and `aascreen` (projection), started at boot;
- a polkit rule that lets `aascreen` control NetworkManager;
- a WirePlumber hands-free configuration.

It also sets the Bluetooth class to "smartphone" in `/etc/bluetooth/main.conf` after making a
`.aascreen-backup` copy. Finally, it warns when the Wi-Fi interface has no 5 GHz support or
carries your current connection.

Settings (`/etc/aascreen/aascreen.conf`, restart both services after a change):

| Key | Meaning |
| --- | --- |
| `CAR_BT_NAME` | The car's Bluetooth name, exact and case-sensitive. Required unless `CAR_BT_ADDRESS` is set. |
| `CAR_BT_ADDRESS` | Optional `AA:BB:CC:DD:EE:FF`; when set it is used instead of the name. |
| `PHONE_NAME` | The name the car sees for the Raspberry Pi (default `AAscreen`). |
| `BT_DISCOVERABLE` | `auto` (visible until the car is paired, default), `always` or `never`. |
| `BT_PIN` / `BT_SCAN_SECONDS` | Legacy PIN answer (`0000`); scan time when the car is unknown (30). |
| `WIFI_INTERFACE` | Interface that joins the car's hotspot (`wlan0`). |
| `VIDEO` / `VIDEO_RESOLUTION` | H.264 stream and its size: `800x480`, `1280x720` (default) or `1920x1080`. |
| `RETRY_SECONDS` | Pause between connection attempts (10). |
| `LOG_FILE` | Timestamped debug log file; empty (default) keeps the output in the systemd journal only. |
| `OLED_I2C_BUS` / `OLED_I2C_ADDRESS` | Optional status OLED: I2C bus (`1`, default) or `off`, and address (`0x3C`). |

### Status display (optional)

A 0.96" 128x64 SSD1306 I2C OLED, for example the GM009605 board, shows the current step:
Bluetooth, pairing, Wi-Fi, Android Auto session, and errors with the next retry. Connect it to the
Raspberry Pi header:

| OLED pin | Raspberry Pi pin |
| --- | --- |
| `VDD` (VCC) | pin 1 (3.3 V) |
| `GND` | pin 6 (GND) |
| `SCK` (SCL) | pin 5 (GPIO3, SCL) |
| `SDA` | pin 3 (GPIO2, SDA) |

The installer installs `i2c-tools`, enables I2C with `raspi-config` (a reboot may be needed the
first time) and adds `aascreen` to the `i2c` group. Check the display with `i2cdetect -y 1`; it
usually answers at `3c`. The display is optional: without it, or when it is unplugged, the service
works the same and logs `Status display not available` once. A display plugged in later shows the
status within a few seconds. Set `OLED_I2C_BUS=off` to turn it off.

Pair either from the car or from the Raspberry Pi:

- **From the car:** open its Bluetooth menu and add a phone named `PHONE_NAME`.
- **From the Raspberry Pi:** put the car in pairing mode. The service scans for `CAR_BT_NAME`
  and pairs by itself.

After pairing, the Raspberry Pi hides itself (`BT_DISCOVERABLE=auto`) and reconnects whenever the
car is in range. Logs: `journalctl -u aascreen -u aascreen-bt-agent -f`. Remove with
`bash ./install-service.sh --uninstall`. This keeps the configuration, the phone keys and the
pinned car certificate.

### Debug log file

To debug problems, add `--log` when installing. You can also re-run with
`bash ./install-service.sh --log --skip-build` on an installed Raspberry Pi. Both services then
append to `/var/log/aascreen/aascreen.log`, and each line starts with a timestamp:

- the app's output, including the Android Auto protocol and Wi-Fi steps;
- the Bluetooth connection helper's messages, prefixed with `bt:`;
- the pairing agent's messages, prefixed with `agent:`.

Read it with `sudo tail -f /var/log/aascreen/aascreen.log`. logrotate keeps five compressed
10 MB files. Turn the log off with `--no-log`. The log contains the car's Bluetooth addresses
and Wi-Fi name, but never the Wi-Fi password.

What the log covers:

- **Bluetooth:** pairing requests and passkeys, what was accepted or rejected and why, the car
  connecting and disconnecting, and the services the car offers. Look there for `Hands-Free` and
  `Android Auto wireless`.
- **Bluetooth errors:** BlueZ error names, for example `org.bluez.Error.Failed: br-connection-profile-unavailable`.
- **Wi-Fi:** if joining the car's Wi-Fi fails, a scan shows whether the interface sees the car's
  network and on which frequency.

For problems that happen before the Android Auto exchange starts, for example the car reporting
that the phone is not responding, also record the raw Bluetooth traffic:

```bash
bash ./install-service.sh --bt-trace --skip-build
```

`btmon` then writes `/var/log/aascreen/hci-<start time>.btsnoop`. Open it in Wireshark: it shows,
for example, whether the car looks up an Android Auto service on the Raspberry Pi. Each
Bluetooth restart starts a new file, and files older than 7 days are removed. These files contain
the Bluetooth pairing keys, so share them with care. Turn the trace off with `--no-bt-trace`.

## Verify

```sh
sh ./gradlew :app:test
sh ./gradlew build
python3 -m unittest tests.test_bt_helper -v
```

## Source and license

`aap/src/main` and the selected desktop head-unit implementation under
`app/src/main/kotlin/net/prototux/aare/headunit` are derived from
[prototux/AARE](https://github.com/prototux/AARE), revision
`9a82bb056faf87413f98d423982bdc592669ccd6`, GPL-3.0-only. The wrapper is from the
same revision. Local changes add client-side certificate pinning to the upstream protocol and
require it in the simulator. The app's Annex-B approach was informed by upstream's PhoneSim but
is adapted to reject unsupported multi-slice input. See `LICENSE` for the GPL.
