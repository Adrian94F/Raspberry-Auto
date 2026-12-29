"""Black-box CLI tests. Run from the repository root with Python's unittest."""

import os
from pathlib import Path
import re
import shutil
import socket
import subprocess
import time
import unittest
import uuid


ROOT = Path(__file__).resolve().parent.parent
TESTS = Path(__file__).resolve().parent
VIDEO = TESTS / "test-pattern.h264"
GRADLE = ROOT / ("gradlew.bat" if os.name == "nt" else "gradlew")
LAUNCHER = os.environ.get("AASCREEN_TEST_LAUNCHER")
WAIT = 90


def nal_units(data):
    starts = list(re.finditer(b"\x00\x00(?:\x00)?\x01", data))
    return [
        data[match.end() : starts[i + 1].start() if i + 1 < len(starts) else len(data)]
        for i, match in enumerate(starts)
        if match.end() < (starts[i + 1].start() if i + 1 < len(starts) else len(data))
    ]


def stop_tree(process):
    if process.poll() is not None:
        return
    if os.name == "nt":
        script = (
            "$all = @(Get-CimInstance Win32_Process | Select-Object ProcessId,ParentProcessId);"
            "function stopChildren([int]$p) {"
            "  foreach ($c in @($all | Where-Object { $_.ParentProcessId -eq $p })) {"
            "    stopChildren $c.ProcessId;"
            "    Stop-Process -Id $c.ProcessId -Force -ErrorAction SilentlyContinue"
            "  }"
            "}; stopChildren " + str(process.pid) + ";"
            "Stop-Process -Id " + str(process.pid) + " -Force -ErrorAction SilentlyContinue"
        )
        subprocess.run(["powershell", "-NoProfile", "-Command", script], timeout=30, check=False)
    else:
        os.killpg(process.pid, 15)
    try:
        process.wait(timeout=15)
    except subprocess.TimeoutExpired:
        process.kill()
        process.wait(timeout=15)


class Process:
    def __init__(self, work, name, args):
        self.path = work / (name + ".log")
        self.log = self.path.open("wb")
        # --args is a Gradle application-plugin argument; quote paths for its parser.
        arg_string = " ".join('"' + str(arg).replace('"', '\\"') + '"' for arg in args)
        if LAUNCHER:
            command = [LAUNCHER] + [str(arg) for arg in args]
        else:
            command = ([str(GRADLE)] if os.name == "nt" else ["sh", str(GRADLE)]) + [
                "--no-daemon", "--console=plain", ":app:run", "--args=" + arg_string,
            ]
        self.proc = subprocess.Popen(
            command,
            cwd=ROOT,
            stdout=self.log,
            stderr=subprocess.STDOUT,
            start_new_session=(os.name != "nt"),
        )

    def output(self):
        self.log.flush()
        return self.path.read_text(encoding="utf-8", errors="replace")

    def close(self):
        stop_tree(self.proc)
        self.log.close()


def wait_for(predicate, seconds=WAIT):
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        if predicate():
            return True
        time.sleep(0.1)
    return False


def free_port():
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


class CliIntegrationTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        if not GRADLE.exists():
            raise unittest.SkipTest("application Gradle wrapper is not present")
        if not VIDEO.exists():
            raise unittest.SkipTest("H.264 fixture is not present")
        cls.work = TESTS / ("run-" + uuid.uuid4().hex)
        cls.work.mkdir()
        cls.processes = []
        cls.creds = cls.work / "trusted"
        cls.other_creds = cls.work / "untrusted"
        try:
            for name, path in (("credentials", cls.creds), ("other-credentials", cls.other_creds)):
                proc = cls.launch(name, ["--init-credentials", path])
                try:
                    result = proc.proc.wait(timeout=180)
                except subprocess.TimeoutExpired:
                    raise AssertionError("credential initialization timed out:\n" + proc.output())
                if result != 0:
                    raise AssertionError("credential initialization failed:\n" + proc.output())
        except BaseException:
            cls.tearDownClass()
            raise

    @classmethod
    def launch(cls, name, args):
        proc = Process(cls.work, name, args)
        cls.processes.append(proc)
        return proc

    @classmethod
    def tearDownClass(cls):
        for proc in reversed(cls.processes):
            proc.close()
        shutil.rmtree(cls.work)

    def start_phone(self, name, port):
        phone = self.launch(name, ["--video", VIDEO, "--port", port, "--credentials", self.creds])
        ready = wait_for(lambda: "listening" in phone.output().lower() or phone.proc.poll() is not None)
        self.assertTrue(ready and phone.proc.poll() is None, "phone did not listen:\n" + phone.output())
        return phone

    def test_valid_session_video_and_touch(self):
        source = nal_units(VIDEO.read_bytes())
        expected = [next(n for n in source if n[0] & 31 == kind) for kind in (7, 8, 5)]
        port = free_port()
        phone = self.start_phone("phone-valid", port)
        received = self.work / "received.h264"
        hu = self.launch("hu-valid", [
            "--simulator", "--port", port, "--credentials", self.creds,
            "--output", received, "--touch", "100,200",
        ])

        def have_video():
            if not received.exists():
                return False
            actual = nal_units(received.read_bytes())
            return all(nal in actual for nal in expected)

        ok = wait_for(lambda: have_video() or phone.proc.poll() is not None or hu.proc.poll() is not None)
        self.assertTrue(ok and have_video(), "no matching SPS, PPS and IDR received:\nphone:\n"
                        + phone.output() + "\nhead unit:\n" + hu.output())
        def have_touch_pair():
            lines = phone.output().splitlines()
            return all(any("touch_event" in line and action in line
                           and re.search(r"\bx:\s*100\b", line)
                           and re.search(r"\by:\s*200\b", line)
                           for line in lines) for action in ("ACTION_DOWN", "ACTION_UP"))

        touch = wait_for(lambda: have_touch_pair()
                         or phone.proc.poll() is not None or hu.proc.poll() is not None, 20)
        self.assertTrue(touch and have_touch_pair(),
                        "phone did not report touch down/up at 100,200:\n"
                        + phone.output() + "\n" + hu.output())
        self.assertIn("Session RUNNING", phone.output())
        self.assertIn("Video focus: PROJECTED", phone.output())

    def test_mismatched_peer_credentials_rejected(self):
        port = free_port()
        phone = self.start_phone("phone-untrusted", port)
        received = self.work / "rejected.h264"
        hu = self.launch("hu-untrusted", [
            "--simulator", "--port", port, "--credentials", self.other_creds, "--output", received,
        ])
        pattern = re.compile(r"(certificate|authentication|handshake|tls|pin).{0,100}"
                             r"(reject|fail|error|mismatch|untrusted|refus|exception|changed)|"
                             r"(reject|fail|error|mismatch|untrusted|refus|exception).{0,100}"
                             r"(certificate|authentication|handshake|tls|pin)", re.I)
        rejected = wait_for(lambda: bool(pattern.search(phone.output() + "\n" + hu.output())), 45)
        self.assertTrue(rejected, "no observable authentication rejection:\n"
                        + phone.output() + "\n" + hu.output())
        self.assertFalse(received.exists() and received.stat().st_size,
                         "untrusted head unit received video")

    def test_missing_video_fails_clearly(self):
        missing = self.work / "does-not-exist.h264"
        phone = self.launch("missing-video", [
            "--video", missing, "--port", free_port(), "--credentials", self.creds,
        ])
        try:
            result = phone.proc.wait(timeout=90)
        except subprocess.TimeoutExpired:
            self.fail("missing video did not fail promptly:\n" + phone.output())
        self.assertNotEqual(0, result, phone.output())
        self.assertRegex(phone.output().lower(), r"(does-not-exist|no such file|not found|missing)")

    def test_out_of_range_port_fails(self):
        phone = self.launch("invalid-port", [
            "--video", VIDEO, "--port", "65536", "--credentials", self.creds,
        ])
        try:
            result = phone.proc.wait(timeout=90)
        except subprocess.TimeoutExpired:
            self.fail("invalid port did not fail promptly:\n" + phone.output())
        self.assertNotEqual(0, result, phone.output())
        self.assertIn("port", phone.output().lower())

    def test_empty_video_fails_clearly(self):
        empty = self.work / "empty.h264"
        empty.write_bytes(b"")
        phone = self.launch("empty-video", [
            "--video", empty, "--port", free_port(), "--credentials", self.creds,
        ])
        try:
            result = phone.proc.wait(timeout=90)
        except subprocess.TimeoutExpired:
            self.fail("empty video did not fail promptly:\n" + phone.output())
        self.assertNotEqual(0, result, phone.output())
        self.assertRegex(phone.output().lower(), r"(empty|sps|pps|annex|video|frame)")


if __name__ == "__main__":
    unittest.main(verbosity=2)
