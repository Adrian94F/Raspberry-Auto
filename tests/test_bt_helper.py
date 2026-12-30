"""Tests of deploy/aascreen-bt that need no Bluetooth. Run from the repository root with unittest."""

from importlib.machinery import SourceFileLoader
from importlib.util import module_from_spec, spec_from_loader
import contextlib
import os
from pathlib import Path
import socket
import tempfile
import threading
import types
import unittest
from unittest import mock

HELPER = Path(__file__).resolve().parent.parent / "deploy" / "aascreen-bt"
_loader = SourceFileLoader("aascreen_bt", str(HELPER))
bt = module_from_spec(spec_from_loader(_loader.name, _loader))
_loader.exec_module(bt)


class ConfigTest(unittest.TestCase):
    def test_parses_like_the_app(self):
        config = bt.parse_config(
            '# car\r\nCAR_BT_NAME="Kia Rio = 2021"\r\nCAR_BT_ADDRESS=\r\nPHONE_NAME=\'Pi phone\'\r\nVIDEO_RESOLUTION=800x480\r\n'
        )
        self.assertEqual("Kia Rio = 2021", config["CAR_BT_NAME"])
        self.assertNotIn("CAR_BT_ADDRESS", config)
        self.assertEqual("Pi phone", config["PHONE_NAME"])
        self.assertEqual("auto", config["BT_DISCOVERABLE"])

    def test_accepts_the_shipped_template(self):
        template = (HELPER.parent / "aascreen.conf").read_text(encoding="utf-8")
        with self.assertRaises(ValueError):
            bt.parse_config(template)
        config = bt.parse_config(template.replace('CAR_BT_NAME=""', 'CAR_BT_NAME="Kia Rio"'))
        self.assertEqual("Kia Rio", config["CAR_BT_NAME"])

    def test_rejects_invalid_config(self):
        for text in ("", 'CAR_BT_NAME=""', "CAR_BT_NAME=x\nCAR_NAME=y", "CAR_BT_NAME=x\nCAR_BT_NAME=y",
                     "CAR_BT_ADDRESS=AA:BB", "CAR_BT_NAME=x\nBT_DISCOVERABLE=sometimes", "CAR_BT_NAME",
                     "CAR_BT_NAME=x\nBT_SCAN_SECONDS=1", "CAR_BT_NAME=x\nLOG_FILE=aascreen.log"):
            with self.subTest(text=text), self.assertRaises(ValueError):
                bt.parse_config(text)


class LogTest(unittest.TestCase):
    def test_formats_device_state(self):
        state = bt.device_state({
            "Address": "AA:BB:CC:DD:EE:FF", "Alias": "Kia Rio", "RSSI": -60, "Paired": True, "Connected": False,
            "UUIDs": [bt.AA_WIRELESS_UUID.upper(), "0000111e-0000-1000-8000-00805f9b34fb", "0000abcd-0000-1000-8000-00805f9b34fb"],
        })
        self.assertEqual("Paired=yes, Connected=no, services: 0000abcd-0000-1000-8000-00805f9b34fb, "
                         "Android Auto wireless, Hands-Free", state)
        self.assertEqual("services: none", bt.format_property("UUIDs", []))
        self.assertEqual("Kia Rio (AA:BB:CC:DD:EE:FF)", bt.describe_device({"Name": "Kia Rio", "Address": "AA:BB:CC:DD:EE:FF"}))
    def test_appends_timestamped_lines(self):
        with tempfile.TemporaryDirectory() as directory:
            path = os.path.join(directory, "logs", "aascreen.log")
            with open(os.devnull, "w") as quiet, contextlib.redirect_stderr(quiet):
                bt.open_log(path)
                try:
                    bt.log("Pairing with Kia Rio")
                    bt.log("Trusted the paired car")
                finally:
                    os.close(bt._log_fd)
                    bt._log_fd = None
            with open(path, encoding="utf-8") as file:
                lines = file.read().splitlines()
        self.assertEqual(2, len(lines))
        self.assertRegex(lines[0], r"^\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d\.\d{3}[+-]\d\d:\d\d agent: Pairing with Kia Rio$")
        self.assertTrue(lines[1].endswith(" agent: Trusted the paired car"))


class FakeDBusError(Exception):
    def __init__(self, name, message):
        super().__init__(message)
        self.name, self.message = name, message

    def get_dbus_name(self):
        return self.name

    def get_dbus_message(self):
        return self.message


class FakeCar:
    """BlueZ as run_connect sees it: one adapter and the paired car, scripted connect results."""

    def __init__(self, connect_results, profile_results, connects_by_itself_after_waits=None):
        self.connect_results = list(connect_results)
        self.profile_results = list(profile_results)
        self.connects_after = connects_by_itself_after_waits
        self.properties = {"Address": "48:7A:FF:46:3B:61", "Name": "Kia", "Alias": "Kia", "Paired": True,
                           "Connected": False, "UUIDs": [bt.AA_WIRELESS_UUID]}
        self.waits = []
        self.removed = False
        self.profile = None
        car = self

        class ServiceObject:
            def __init__(self, *args):
                car.profile = self

        self.dbus = types.SimpleNamespace(
            DBusException=FakeDBusError, Boolean=bool, String=str, UInt32=int, Interface=lambda target, interface: target,
            service=types.SimpleNamespace(Object=ServiceObject, method=lambda *args, **kwargs: (lambda function: function)),
        )
        self.bus = types.SimpleNamespace(get_object=lambda service, path: self)

    def adapter(self):
        return "/org/bluez/hci0", {"Address": "B8:27:EB:00:00:01"}

    def find_car(self, adapter_path, config):
        return "/org/bluez/hci0/dev_48_7A_FF_46_3B_61", dict(self.properties)

    def device_properties(self, path):
        return dict(self.properties)

    def set(self, path, interface, name, value):
        pass

    def call(self, method, *args, timeout):
        method(*args)

    def wait_for(self, check, seconds):
        self.waits.append(seconds)
        if self.connects_after is not None and len(self.waits) >= self.connects_after:
            self.properties["Connected"] = True
        return check() or None

    @staticmethod
    def _result(results):
        result = results.pop(0)
        if result != "ok":
            raise FakeDBusError(*result)

    def RegisterProfile(self, *args):
        pass

    def Pair(self):
        raise AssertionError("already paired")

    def Connect(self):
        self._result(self.connect_results)
        self.properties["Connected"] = True

    def ConnectProfile(self, uuid):
        self._result(self.profile_results)
        self.profile.NewConnection("/org/bluez/hci0/dev_48_7A_FF_46_3B_61", types.SimpleNamespace(take=lambda: 42), {})

    def RemoveDevice(self, path):
        self.removed = True


class ConnectLoopTest(unittest.TestCase):
    BUSY = ("org.bluez.Error.InProgress", "br-connection-busy")
    AWAY = ("org.bluez.Error.Failed", "br-connection-page-timeout")

    def run_connect(self, car):
        logs, relayed = [], []
        with mock.patch.object(bt, "Bluez", lambda: car), mock.patch.object(bt, "log", logs.append), \
                mock.patch.object(bt, "relay", relayed.append):
            status = bt.run_connect(bt.parse_config("CAR_BT_NAME=Kia"))
        return status, logs, relayed

    def test_waits_for_a_busy_then_unreachable_car_until_it_connects(self):
        car = FakeCar([self.BUSY, self.AWAY, self.AWAY, self.AWAY], ["ok"], connects_by_itself_after_waits=4)
        status, logs, relayed = self.run_connect(car)
        self.assertEqual(0, status)
        self.assertEqual([42], relayed)
        self.assertEqual([10, 5, 10, 20], car.waits)
        self.assertEqual(1, sum("Car not reachable" in line for line in logs))
        self.assertEqual(1, sum("Car reachable again" in line for line in logs))
        self.assertEqual("CONNECTED 48:7A:FF:46:3B:61 B8:27:EB:00:00:01", logs[-1])

    def test_retries_a_busy_android_auto_connection(self):
        car = FakeCar(["ok"], [self.BUSY, "ok"])
        status, logs, relayed = self.run_connect(car)
        self.assertEqual((0, [42]), (status, relayed))

    def test_removes_a_pairing_the_car_forgot(self):
        car = FakeCar([("org.bluez.Error.Failed", "br-connection-key-missing")], [])
        status, logs, relayed = self.run_connect(car)
        self.assertEqual(bt.EXIT_PAIRING, status)
        self.assertTrue(car.removed)
        self.assertEqual([], relayed)


class MatchTest(unittest.TestCase):
    def test_classifies_bluez_errors(self):
        cases = {
            ("org.bluez.Error.InProgress", "br-connection-busy"): "busy",
            ("org.bluez.Error.Failed", "br-connection-page-timeout"): "unreachable",
            ("org.bluez.Error.Failed", "Host is down"): "unreachable",
            ("org.freedesktop.DBus.Error.NoReply", "Did not receive a reply"): "unreachable",
            ("org.bluez.Error.Failed", "br-connection-key-missing"): "forgotten",
            ("org.bluez.Error.AlreadyConnected", "Already Connected"): "connected",
            ("org.bluez.Error.Failed", "br-connection-profile-unavailable"): "failed",
        }
        for (name, message), kind in cases.items():
            with self.subTest(message=message):
                self.assertEqual(kind, bt.classify_error(name, message))

    def test_backs_off_to_a_minute(self):
        self.assertEqual([5, 10, 20, 40, 60, 60], [bt.retry_delay(attempt) for attempt in range(6)])
    car = {"Address": "AA:BB:CC:DD:EE:FF", "Name": "Kia Rio", "Alias": "Kia Rio"}

    def test_matches_exact_name(self):
        self.assertTrue(bt.device_matches(self.car, bt.parse_config("CAR_BT_NAME=Kia Rio")))
        self.assertFalse(bt.device_matches(self.car, bt.parse_config("CAR_BT_NAME=Kia")))
        self.assertFalse(bt.device_matches({"Address": "11:22:33:44:55:66", "Alias": "11-22-33-44-55-66"},
                                           bt.parse_config("CAR_BT_NAME=Kia Rio")))

    def test_address_takes_precedence(self):
        self.assertTrue(bt.device_matches(self.car, bt.parse_config("CAR_BT_NAME=Other\nCAR_BT_ADDRESS=aa:bb:cc:dd:ee:ff")))
        self.assertFalse(bt.device_matches(self.car, bt.parse_config("CAR_BT_NAME=Kia Rio\nCAR_BT_ADDRESS=11:22:33:44:55:66")))


class RelayTest(unittest.TestCase):
    def test_relays_both_directions_until_input_ends(self):
        link, car = socket.socketpair()
        in_read, in_write = os.pipe()
        out_read, out_write = os.pipe()
        try:
            thread = threading.Thread(target=bt.relay, args=(link.fileno(), in_read, out_write), daemon=True)
            thread.start()
            car.sendall(b"\x00\x02\x00\x04hi")
            self.assertEqual(b"\x00\x02\x00\x04hi", os.read(out_read, 100))
            os.write(in_write, b"\x00\x00\x00\x05")
            self.assertEqual(b"\x00\x00\x00\x05", car.recv(100))
            os.close(in_write)
            in_write = None
            thread.join(5)
            self.assertFalse(thread.is_alive())
        finally:
            for fd in (in_read, in_write, out_read, out_write):
                if fd is not None:
                    os.close(fd)
            link.close()
            car.close()

    def test_waits_on_a_non_blocking_link_until_the_car_speaks(self):
        link, car = socket.socketpair()
        link.setblocking(False)
        in_read, in_write = os.pipe()
        out_read, out_write = os.pipe()
        try:
            thread = threading.Thread(target=bt.relay, args=(link.fileno(), in_read, out_write), daemon=True)
            thread.start()
            thread.join(0.3)
            self.assertTrue(thread.is_alive())
            car.sendall(b"late")
            self.assertEqual(b"late", os.read(out_read, 100))
        finally:
            car.close()
            thread.join(5)
            for fd in (in_read, in_write, out_read, out_write):
                os.close(fd)
            link.close()


if __name__ == "__main__":
    unittest.main()
