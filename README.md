# AAscreen simulator prototype

GPL-3.0-only experimental Linux/JVM phone-side projection. This milestone sends an existing H.264
elementary stream to the included simulated head unit over loopback TCP, reports its touch input,
and handles video focus. It does **not** capture a desktop, encode video, play audio, connect over
Wi-Fi, discover a car, or implement a complete phone UI. Kia Rio IV 2021 head-unit wireless support
and compatibility are unverified. Do not use this prototype while driving.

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

## Verify

```sh
sh ./gradlew :app:test
sh ./gradlew build
```

## Source and license

`aap/src/main` and the selected desktop head-unit implementation under
`app/src/main/kotlin/net/prototux/aare/headunit` are derived from
[prototux/AARE](https://github.com/prototux/AARE), revision
`9a82bb056faf87413f98d423982bdc592669ccd6`, GPL-3.0-only. The wrapper is from the
same revision. Local changes add client-side certificate pinning to the upstream protocol and
require it in the simulator. The app's Annex-B approach was informed by upstream's PhoneSim but
is adapted to reject unsupported multi-slice input. See `LICENSE` for the GPL.
