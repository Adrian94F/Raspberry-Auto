# CLI integration checks

Run from the repository root:

```powershell
python -m unittest discover -s tests -p "test_*.py" -v
```

For concurrently running peers without concurrent Gradle tasks, build the
distribution once with `.\gradlew.bat :app:installDist`, then set
`$env:AASCREEN_TEST_LAUNCHER` to the absolute path of the generated
`app\build\install\app\bin\app.bat` before running the suite. This exercises the
same public application CLI without sharing Gradle build outputs between peers.

Requires Java 21, the project Gradle wrapper and its dependencies. The suite
invokes the wrapper through `sh` on POSIX, so executable permission is not required.
It generates two independent test credential pairs through the public CLI; it
never changes TLS verification. It launches only loopback peers and cleans up
its own processes and per-run files. The readiness check depends on the phone
printing "listening". A free port is selected before launch, so a concurrent
process could claim it first.

`test-pattern.h264` is an original synthetic eight-frame 1280x720, 30 fps,
baseline H.264 Annex-B stream, generated from FFmpeg's `testsrc2` filter with
libx264, one slice per picture. Video is checked by matching received SPS,
PPS and IDR NAL units to the source, not by decoding it. Touch is checked
through the phone's CLI output. This does not establish real vehicle or DHU
interoperability.

## Verified execution (2026-12-29)

- Packaged application launcher: **5 tests passed in 12.255 seconds**.
  Covered source-matching SPS/PPS/IDR delivery and touch, mismatched peer
  certificates with no video delivered, nonexistent video, empty video, and
  an out-of-range port.
- Default Gradle launcher: **1 positive integration test passed in 74.917
  seconds**, using two concurrent `:app:run` processes after sequential
  credential initialization warmed the build. Also confirmed `Session
  RUNNING`, projected video focus and touch down/up at exactly `(100, 200)`.
- After the POSIX `sh` dispatch change, the Windows Gradle integration passed
  again in **49.668 seconds**. A mocked POSIX subprocess check confirmed
  `["sh", "<root>/gradlew", ...]` and a new process session. No Linux runtime
  execution was available.
- Initial concurrent cold-build attempt failed in
  `:aap:processProtoResources`, before any integration cases ran. Coordinating
  with the implementer and warming the build eliminated that conflict.

No runtime video decoding, real head unit, DHU, Android SDK, or vehicle test
was performed. The tests do not establish interoperability with Google's app
or certificates.

Upstream reference: AARE commit
`9a82bb056faf87413f98d423982bdc592669ccd6`, especially
`aap/src/test/kotlin/net/prototux/aare/aap/sim/HeadUnitSimulator.kt`,
`SessionLoopbackTest.kt`, and `headunit/src/test/.../LoopbackTest.kt`.
The upstream test head-unit simulator uses an accept-all client trust manager,
so it is not used for these mutually pinned peer checks.
