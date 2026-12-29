"""Tests of deploy/aascreen-bt that need no Bluetooth. Run from the repository root with unittest."""

from importlib.machinery import SourceFileLoader
from importlib.util import module_from_spec, spec_from_loader
import os
from pathlib import Path
import socket
import threading
import unittest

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
                     "CAR_BT_NAME=x\nBT_SCAN_SECONDS=1"):
            with self.subTest(text=text), self.assertRaises(ValueError):
                bt.parse_config(text)


class MatchTest(unittest.TestCase):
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
