"""Rooted-phone internal WiFi radio (``RootMonitorDriver``).

The phone's built-in WiFi chip is driven through the ``opxmon`` helper, which runs as root
and puts the interface in monitor mode (Java ``RootMonitor`` manages the process). This
module exposes that radio as an ordinary ``wifi4`` driver, registered as a virtual card in
``opx_driver_host``, so scans, captures, deauth, PMKID, WPS/PixieDust, SAE and every other
campaign work the same way they do on a USB adapter.

The bridge object is the Java ``RootMonitor``: ``setChannel(int)`` and ``transmit(byte[])``
reach the helper over its stdio pipes. Frames arrive through :func:`on_frame`, which the
Java reader thread calls for every 802.11 frame the helper captured (radiotap stripped).
"""

from __future__ import annotations

import traceback
from types import SimpleNamespace
from typing import Optional

import opx_driver_host
from wifi4.chips.driver import Driver, FakeMacSupport
from wifi4.dot11.parser import WlanFrameParser

#: Session key the virtual card is registered under in ``opx_driver_host``.
SESSION_KEY = "root"

#: What ``opx_wifi4.attach`` reads off a session's entry (description/chipset/products).
ENTRY = SimpleNamespace(
    description="Internal WiFi (root monitor)",
    chipset="rootmon",
    products=(),
)

_driver: Optional["RootMonitorDriver"] = None


class RootMonitorDriver(Driver):
    """A ``wifi4`` driver backed by the rooted internal-WiFi monitor helper."""

    # The chip's real bands are reported by the helper's channel switch; the plan carries
    # 2.4 GHz and the non-DFS 5 GHz channels, matching the other drivers.
    SUPPORTED_CHANNELS = list(Driver.CHANNELS_2G) + list(Driver.CHANNELS_5G)
    # Monitor mode gives us no way to make the chip ACK a forged MAC.
    FAKE_MAC = FakeMacSupport.NONE

    def __init__(self, bridge, iface: str, mac: str):
        super().__init__()
        self._bridge = bridge
        self.iface = iface
        self.mac_address = mac or None
        self.is_warm = True
        self.current_channel: Optional[int] = None
        self._rx_callback = None
        self._on_lost = None

    @classmethod
    def from_usb_device(cls, dev, id_entry):
        raise NotImplementedError("RootMonitorDriver has no USB device")

    # ---- driver contract ----------------------------------------------------

    def register_rx_callback(self, cb) -> None:
        self._rx_callback = cb

    def register_disconnect_callback(self, cb) -> None:
        self._on_lost = cb

    async def connect(self, progress_cb=None) -> bool:
        return True

    async def set_channel(self, channel: int, scan: bool = False) -> bool:
        try:
            self._bridge.setChannel(int(channel))
        except Exception as error:
            raise RuntimeError(str(error)) from error
        self.current_channel = int(channel)
        return True

    async def close(self) -> None:
        self._rx_callback = None
        self._on_lost = None

    async def _inject_frame(self, frame_bytes: bytes) -> None:
        self._bridge.transmit(bytes(frame_bytes))

    def _stamp_tx_seq(self, frame_bytes: bytes) -> bytes:
        if len(frame_bytes) < 24:
            return frame_bytes
        ctrl = int.from_bytes(frame_bytes[22:24], "little")
        seq = ((ctrl >> 4) + 1) & 0x0FFF
        stamped = bytearray(frame_bytes)
        stamped[22:24] = ((ctrl & 0x000F) | (seq << 4)).to_bytes(2, "little")
        return bytes(stamped)

    async def _enable_rx_acks(self) -> None:
        """No register to write: the monitor tap already delivers ACK control frames."""

    async def _disable_rx_acks(self) -> None:
        """Inverse of ``_enable_rx_acks`` (nothing to undo)."""

    # ---- RX -----------------------------------------------------------------

    def handle_frame(self, frame, rssi: int) -> None:
        """One raw MPDU from the helper: tally ACKs and hand parsed packets to wifi4."""
        try:
            raw = frame if isinstance(frame, (bytes, bytearray)) else bytes(frame)
        except Exception:
            return
        raw = bytes(raw)
        if len(raw) < 10:
            return
        # ACK control frames (FC=0xD4) never parse into Packets; they feed the ACK tally.
        if raw[0] == 0xD4:
            self.record_ack(raw)
            return
        try:
            packet = WlanFrameParser.parse_80211_frame(raw, int(rssi))
        except Exception:
            traceback.print_exc()
            return
        if packet is None:
            return
        callback = self._rx_callback
        if callback is not None:
            try:
                callback(packet)
            except Exception:
                traceback.print_exc()


# ---- Java-facing module functions ------------------------------------------


def attach(bridge, iface, mac, callback=None):
    """Register the rooted internal radio as a virtual card; returns its session key."""
    global _driver
    driver = RootMonitorDriver(bridge, str(iface), str(mac or ""))
    driver.register_rx_callback(lambda packet: opx_driver_host._on_frame(SESSION_KEY, packet))
    _driver = driver
    opx_driver_host.add_virtual_session(SESSION_KEY, driver, callback, ENTRY)
    try:
        opx_driver_host._run(driver.enable_rx_acks(), timeout=5.0)
    except Exception:
        traceback.print_exc()
    return SESSION_KEY


def on_frame(frame, rssi):
    """Called by the Java helper reader for every captured frame."""
    driver = _driver
    if driver is not None:
        driver.handle_frame(frame, int(rssi))


def on_disconnect():
    """Called by the Java helper reader when the helper exits or fails."""
    driver = _driver
    if driver is None:
        return
    lost = driver._on_lost
    if lost is not None:
        try:
            lost(RuntimeError("the internal WiFi monitor stopped"))
        except Exception:
            traceback.print_exc()
    opx_driver_host._on_disconnect(SESSION_KEY)


def detach():
    """Drop the virtual card (the Java side stops the helper)."""
    global _driver
    opx_driver_host.remove_virtual_session(SESSION_KEY)
    _driver = None
