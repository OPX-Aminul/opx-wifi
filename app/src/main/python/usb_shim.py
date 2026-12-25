"""Minimal ``usb.core`` / ``usb.util`` replacement for Android.

The wifi4 drivers import PyUSB and call ``usb.core.find(...)``, ``dev.read/write``,
``dev.ctrl_transfer`` and ``usb.util.claim_interface``. On Android an app cannot enumerate
``/dev/bus/usb`` itself, but it *can* get a usbfs handle from ``UsbManager``. That fd arrives here
over the ``opx.usb`` socket (SCM_RIGHTS), and libusb can take it over with
``libusb_wrap_sys_device()`` — after which PyUSB's semantics apply unchanged.

This module is installed as ``usb.core``/``usb.util`` before any driver is imported:

    import usb_shim; usb_shim.install(fd, vendor, product)

Requires ``libusb-1.0.so`` for the ABI, bundled in ``jniLibs`` (LGPL-2.1, dynamically linked).
"""

from __future__ import annotations

import ctypes
import ctypes.util
import errno
import os

_libusb = None
_CONTEXT = [None]


# libusb error codes (negative) mapped to the POSIX errno PyUSB reports.
_ERRNO_FROM_LIBUSB = {
    -1: errno.EIO,
    -2: errno.EINVAL,
    -3: errno.EACCES,
    -4: errno.ENODEV,
    -5: errno.ENOENT,
    -6: errno.EBUSY,
    -7: errno.ETIMEDOUT,
    -8: errno.EOVERFLOW,
    -9: errno.EPIPE,
    -10: errno.EINTR,
    -11: errno.ENOMEM,
    -12: errno.ENOSYS,
}


class USBError(IOError):
    """PyUSB's USBError shape: ``(strerror, error_code=None, errno=None)``.

    The drivers raise ``usb.core.USBError("...", errno=errno.ENODEV)`` and read
    ``errno`` / ``backend_error_code`` back, so the shim accepts the same keyword
    and fills the matching POSIX errno from the libusb code.
    """

    def __init__(self, message="", error_code=None, errno=None):
        super().__init__(message)
        self.backend_error_code = error_code
        if errno is None and isinstance(error_code, int):
            errno = _ERRNO_FROM_LIBUSB.get(error_code)
        self.errno = errno


class USBTimeoutError(USBError):
    pass


class NoBackendError(USBError):
    """PyUSB raises this when no backend can enumerate a bus; see ``usb.backend`` below."""


def _open_library():
    """Load ``libusb-1.0.so`` from wherever this platform keeps it.

    Android ignores ``LD_LIBRARY_PATH`` for app libraries, so the soname alone can fail; asking
    Android's linker through ``System.loadLibrary`` and, failing that, using the absolute path from
    ``nativeLibraryDir`` always finds the copy packaged in ``jniLibs``.
    """
    errors = []
    name = ctypes.util.find_library("usb-1.0")
    for candidate in ([name] if name else []) + ["libusb-1.0.so"]:
        try:
            return ctypes.CDLL(candidate)
        except OSError as error:
            errors.append(str(error))
    try:
        from java import jclass  # Chaquopy: only present inside the APK

        jclass("java.lang.System").loadLibrary("usb-1.0")
        return ctypes.CDLL("libusb-1.0.so")
    except Exception as error:  # noqa: BLE001 - the absolute path below is the last resort
        errors.append(str(error))
    try:
        from java import jclass

        application = jclass("com.chaquo.python.Python").getPlatform().getApplication()
        directory = application.getApplicationInfo().nativeLibraryDir
        return ctypes.CDLL(f"{directory}/libusb-1.0.so")
    except Exception as error:  # noqa: BLE001 - reported below
        errors.append(str(error))
    raise USBError("libusb-1.0.so could not be loaded: " + "; ".join(errors),
                    errno=errno.ENOENT)


def _lib():
    global _libusb
    if _libusb is not None:
        return _libusb
    lib = _open_library()
    if hasattr(lib, "libusb_init_context"):
        # Android has no /dev/bus/usb enumeration for apps: the only supported mode is
        # NO_DEVICE_DISCOVERY, after which the fd we were handed is the whole world.
        class _Option(ctypes.Structure):
            _fields_ = [("option", ctypes.c_int), ("value", ctypes.c_int)]

        lib.libusb_init_context.argtypes = [ctypes.POINTER(ctypes.c_void_p),
                                            ctypes.POINTER(_Option), ctypes.c_size_t]
        lib.libusb_init_context.restype = ctypes.c_int
        option = _Option(2, 0)  # LIBUSB_OPTION_NO_DEVICE_DISCOVERY
        context = ctypes.c_void_p()
        rc = lib.libusb_init_context(ctypes.byref(context), ctypes.byref(option), 1)
    else:
        lib.libusb_init.argtypes = [ctypes.POINTER(ctypes.c_void_p)]
        lib.libusb_init.restype = ctypes.c_int
        context = ctypes.c_void_p()
        rc = lib.libusb_init(ctypes.byref(context))
        if rc == 0 and hasattr(lib, "libusb_set_option"):
            lib.libusb_set_option(context, 2)  # LIBUSB_OPTION_NO_DEVICE_DISCOVERY
    if rc < 0:
        raise USBError(f"libusb initialisation failed: {rc}", rc)
    _CONTEXT[0] = context
    lib.libusb_wrap_sys_device.argtypes = [ctypes.c_void_p, ctypes.c_int,
                                           ctypes.POINTER(ctypes.c_void_p)]
    lib.libusb_wrap_sys_device.restype = ctypes.c_int
    lib.libusb_get_device.argtypes = [ctypes.c_void_p]
    lib.libusb_get_device.restype = ctypes.c_void_p
    lib.libusb_claim_interface.argtypes = [ctypes.c_void_p, ctypes.c_int]
    lib.libusb_claim_interface.restype = ctypes.c_int
    lib.libusb_release_interface.argtypes = [ctypes.c_void_p, ctypes.c_int]
    lib.libusb_release_interface.restype = ctypes.c_int
    lib.libusb_bulk_transfer.argtypes = [ctypes.c_void_p, ctypes.c_ubyte,
                                         ctypes.POINTER(ctypes.c_ubyte),
                                         ctypes.c_int, ctypes.POINTER(ctypes.c_int),
                                         ctypes.c_uint]
    lib.libusb_bulk_transfer.restype = ctypes.c_int
    lib.libusb_control_transfer.argtypes = [ctypes.c_void_p, ctypes.c_ubyte, ctypes.c_ubyte,
                                            ctypes.c_ushort, ctypes.c_ushort,
                                            ctypes.POINTER(ctypes.c_ubyte), ctypes.c_ushort,
                                            ctypes.c_uint]
    lib.libusb_control_transfer.restype = ctypes.c_int
    lib.libusb_close.argtypes = [ctypes.c_void_p]
    lib.libusb_exit.argtypes = [ctypes.c_void_p]
    _libusb = lib
    return lib


def _raise(code, what):
    if code < 0:
        error_type = USBTimeoutError if code == -7 else USBError
        raise error_type(f"{what} failed: libusb error {code}", code,
                         _ERRNO_FROM_LIBUSB.get(code))


class _Endpoint:
    def __init__(self, address, packet_size=64, attributes=0, interval=0):
        self.bEndpointAddress = address
        self.wMaxPacketSize = packet_size
        self.bmAttributes = attributes
        self.bInterval = interval
        self.bDescriptorType = 5


class Device:
    """The subset of PyUSB's ``Device`` the drivers touch."""

    def __init__(self, handle, vendor, product):
        self._handle = handle
        self.idVendor = vendor
        self.idProduct = product
        self._claimed = set()
        self._lib = _lib()
        self._configurations = None
        self._active_configuration = None

    # USB descriptor tree --------------------------------------------------
    # The drivers walk the device as PyUSB presents it (for cfg in dev: for intf in cfg: ...),
    # so the tree is read from the device's own descriptors rather than made up.
    def _descriptor(self, kind, index=0, length=255):
        try:
            data = self.ctrl_transfer(0x80, 0x06, (kind << 8) | index, 0, length, 1000)
        except USBError:
            return b""
        return bytes(data) if isinstance(data, (bytes, bytearray)) else b""

    def configurations(self):
        return self._load_configurations()

    def _load_configurations(self):
        if self._configurations is not None:
            return self._configurations
        configs = []
        device = self._descriptor(0x01, 0, 18)
        count = device[17] if len(device) >= 18 else 1
        for index in range(max(1, count)):
            head = self._descriptor(0x02, index, 9)
            if len(head) < 9:
                continue
            total = int.from_bytes(head[2:4], "little")
            blob = self._descriptor(0x02, index, total) if total > 9 else head
            parsed = _parse_configuration(blob, index)
            if parsed is not None:
                configs.append(parsed)
        if not configs:
            configs = [_Configuration()]
        self._configurations = configs
        return configs

    def __iter__(self):
        return iter(self._load_configurations())

    def __len__(self):
        return len(self._load_configurations())

    def __getitem__(self, index):
        return self._load_configurations()[index]

    # PyUSB surface -------------------------------------------------------
    def read(self, endpoint, size_or_buffer, timeout=None):
        lib = self._lib
        buf = (ctypes.c_ubyte * size_or_buffer)()
        transferred = ctypes.c_int(0)
        rc = lib.libusb_bulk_transfer(self._handle, endpoint, buf, size_or_buffer,
                                      ctypes.byref(transferred),
                                      0 if timeout is None else int(timeout))
        if rc == -7:  # LIBUSB_ERROR_TIMEOUT
            raise USBTimeoutError("bulk read timed out", -7, errno.ETIMEDOUT)
        _raise(rc, "bulk read")
        return bytes(bytearray(buf[:transferred.value]))

    def write(self, endpoint, data, timeout=None):
        lib = self._lib
        payload = bytes(data)
        buf = (ctypes.c_ubyte * len(payload)).from_buffer_copy(payload)
        transferred = ctypes.c_int(0)
        rc = lib.libusb_bulk_transfer(self._handle, endpoint, buf, len(payload),
                                      ctypes.byref(transferred),
                                      0 if timeout is None else int(timeout))
        if rc == -7:
            raise USBTimeoutError("bulk write timed out", -7, errno.ETIMEDOUT)
        _raise(rc, "bulk write")
        return transferred.value

    def ctrl_transfer(self, bmRequestType, bRequest, wValue=0, wIndex=0,
                      data_or_wLength=None, timeout=None):
        lib = self._lib
        if isinstance(data_or_wLength, int) or data_or_wLength is None:
            length = int(data_or_wLength or 0)
            buf = (ctypes.c_ubyte * max(length, 1))()
            rc = lib.libusb_control_transfer(
                self._handle, bmRequestType, bRequest, wValue, wIndex, buf, length,
                0 if timeout is None else int(timeout))
            _raise(rc, "control read")
            if length == 0:
                return 0
            return bytes(bytearray(buf[:rc])) if rc > 0 else b""
        payload = bytes(data_or_wLength)
        buf = (ctypes.c_ubyte * max(len(payload), 1)).from_buffer_copy(payload or b"\x00")
        rc = lib.libusb_control_transfer(
            self._handle, bmRequestType, bRequest, wValue, wIndex, buf, len(payload),
            0 if timeout is None else int(timeout))
        _raise(rc, "control write")
        return rc

    def set_configuration(self, configuration=None):
        value = None if configuration is None else int(
            getattr(configuration, "bConfigurationValue", configuration))
        active = self._current_configuration_value()
        if value is not None and value == active:
            self._active_configuration = self._find_configuration(value)
            return None
        target = value if value is not None else (
            self._load_configurations()[0].bConfigurationValue)
        rc = self._lib.libusb_control_transfer(
            self._handle, 0x00, 0x09, target, 0, None, 0, 1000)
        _raise(rc, "set configuration")
        self._active_configuration = self._find_configuration(target)
        return None

    def _find_configuration(self, value):
        for config in self._load_configurations():
            if config.bConfigurationValue == value:
                return config
        return self._load_configurations()[0]

    def _current_configuration_value(self):
        try:
            data = self.ctrl_transfer(0x80, 0x08, 0, 0, 1, 1000)
        except USBError:
            return None
        return data[0] if isinstance(data, (bytes, bytearray)) and data else None

    def get_active_configuration(self):
        if self._active_configuration is None:
            value = self._current_configuration_value()
            self._active_configuration = (self._find_configuration(value)
                                          if value is not None else self._load_configurations()[0])
        return self._active_configuration

    def is_kernel_driver_active(self, _interface):
        return False

    def detach_kernel_driver(self, _interface):
        return None

    def reset(self):
        return None

    def close(self):
        if self._handle:
            self._lib.libusb_close(self._handle)
            self._handle = None


class _Configuration:
    def __init__(self, value=1, index=0, interfaces=None, total_length=9,
                 attributes=0x80, max_power=50):
        self.bConfigurationValue = value
        self.bConfigurationIndex = index
        self.wTotalLength = total_length
        self.bmAttributes = attributes
        self.bMaxPower = max_power
        self._interfaces = list(interfaces or ())
        self.bNumInterfaces = len(self._interfaces)
        self.bDescriptorType = 2

    def __iter__(self):
        return iter(self._interfaces)

    def __len__(self):
        return len(self._interfaces)

    def __getitem__(self, index):
        # PyUSB also looks an interface up by (bInterfaceNumber, bAlternateSetting).
        if isinstance(index, tuple) and len(index) == 2:
            for interface in self._interfaces:
                if (interface.bInterfaceNumber == index[0]
                        and interface.bAlternateSetting == index[1]):
                    return interface
            raise IndexError(index)
        return self._interfaces[index]

    def set(self):
        device = self.device
        if device is not None:
            device.set_configuration(self)
        return None


class _Interface:
    def __init__(self, number, alt=0, endpoints=None, interface_class=0,
                 subclass=0, protocol=0):
        self.bInterfaceNumber = number
        self.bAlternateSetting = alt
        self.bInterfaceClass = interface_class
        self.bInterfaceSubClass = subclass
        self.bInterfaceProtocol = protocol
        self._endpoints = list(endpoints or ())
        self.bNumEndpoints = len(self._endpoints)
        self.bDescriptorType = 4
        self.device = None

    def __iter__(self):
        return iter(self._endpoints)

    def __len__(self):
        return len(self._endpoints)

    def __getitem__(self, index):
        return self._endpoints[index]

    def index(self):
        return self.bInterfaceNumber


def _parse_configuration(blob, index=0):
    """Turn a raw configuration descriptor into ``_Configuration``/``_Interface`` objects."""
    if len(blob) < 9 or blob[1] != 2:
        return None
    total = int.from_bytes(blob[2:4], "little") or len(blob)
    config = _Configuration(value=blob[5], index=index, total_length=total,
                            attributes=blob[7], max_power=blob[8])
    current = None
    offset = 9
    end = min(len(blob), total)
    while offset + 2 <= end:
        length = blob[offset]
        if length < 2:
            break
        body = blob[offset:offset + length]
        kind = body[1]
        if kind == 4 and length >= 9:  # interface
            current = _Interface(body[2], body[3], interface_class=body[5],
                                 subclass=body[6], protocol=body[7])
            config._interfaces.append(current)
        elif kind == 5 and length >= 7 and current is not None:  # endpoint
            current._endpoints.append(_Endpoint(
                body[2], int.from_bytes(body[4:6], "little"), body[3], body[6]))
        offset += length
    config.bNumInterfaces = len(config._interfaces)
    for interface in config._interfaces:
        interface.bNumEndpoints = len(interface._endpoints)
        interface.device = None
    return config


_MODULE = None


class _CoreModule:
    """Stands in for ``usb.core``: exposes the wrapped device via ``find``."""

    USBError = USBError
    USBTimeoutError = USBTimeoutError
    NoBackendError = NoBackendError
    Device = Device

    def __init__(self):
        self.device = None

    def find(self, find_all=False, custom_match=None, **_kwargs):
        if self.device is None:
            raise USBError("no Android USB device was wrapped", errno.ENODEV)
        if custom_match is not None and not custom_match(self.device):
            return [] if find_all else None
        return [self.device] if find_all else self.device


class _UtilModule:
    # PyUSB's endpoint constants: the drivers describe endpoints with these, so they must exist
    # before any bulk endpoint can be found.
    ENDPOINT_DIR_MASK = 0x80
    ENDPOINT_IN = 0x80
    ENDPOINT_OUT = 0x00
    ENDPOINT_TYPE_MASK = 0x03
    ENDPOINT_TYPE_CTRL = 0
    ENDPOINT_TYPE_ISO = 1
    ENDPOINT_TYPE_BULK = 2
    ENDPOINT_TYPE_INTR = 3
    SPEED_LOW = 1
    SPEED_FULL = 2
    SPEED_HIGH = 3
    SPEED_SUPER = 4

    @staticmethod
    def endpoint_direction(address):
        return address & _UtilModule.ENDPOINT_DIR_MASK

    @staticmethod
    def endpoint_type(address):
        return address & _UtilModule.ENDPOINT_TYPE_MASK

    def claim_interface(self, device, interface):
        number = getattr(interface, "bInterfaceNumber", interface)
        if number in device._claimed:
            return
        _raise(device._lib.libusb_claim_interface(device._handle, number), "claim interface")
        device._claimed.add(number)

    def release_interface(self, device, interface):
        number = getattr(interface, "bInterfaceNumber", interface)
        if number not in device._claimed:
            return
        device._lib.libusb_release_interface(device._handle, number)
        device._claimed.discard(number)

    def dispose_resources(self, device):
        for number in list(device._claimed):
            device._lib.libusb_release_interface(device._handle, number)
            device._claimed.discard(number)

    def find_descriptor(self, device, bInterfaceNumber=0, **_kwargs):
        return _Interface(bInterfaceNumber)

    def endpoint_address(self, endpoint):
        return getattr(endpoint, "bEndpointAddress", endpoint)


class IBackend:
    """PyUSB's backend base: wifi4's device layer subclasses it, so the name must exist."""

    def __init__(self, *args, **kwargs):
        pass


class _Libusb1Module:
    """``usb.backend.libusb1``: there is no bus to enumerate on Android.

    The only device the app can open arrives as a usbfs fd, so ``get_backend`` reports none and
    callers that insist on a backend (a desktop re-scan) get PyUSB's normal "no backend" path
    instead of an ImportError at import time.
    """

    @staticmethod
    def get_backend(find_library=None):  # noqa: ARG004 - PyUSB's signature
        return None


class _BackendModule:
    IBackend = IBackend
    libusb1 = _Libusb1Module()


def _register(core):
    """Publish ``usb`` / ``usb.core`` / ``usb.util`` / ``usb.backend`` over ``core``."""
    import sys

    util = _UtilModule()
    core_module = type(sys)("usb.core")
    core_module.USBError = USBError
    core_module.USBTimeoutError = USBTimeoutError
    core_module.Device = Device
    core_module.Interface = _Interface
    core_module.find = core.find
    util_module = type(sys)("usb.util")
    for name in dir(util):
        if not name.startswith("_"):
            setattr(util_module, name, getattr(util, name))

    backend_module = type(sys)("usb.backend")
    backend_module.IBackend = IBackend
    backend_module.libusb1 = _Libusb1Module()
    libusb1_module = type(sys)("usb.backend.libusb1")
    libusb1_module.get_backend = _Libusb1Module.get_backend

    usb_pkg = type(sys)("usb")
    usb_pkg.__path__ = []
    usb_pkg.core = core_module
    usb_pkg.util = util_module
    usb_pkg.backend = backend_module

    sys.modules["usb"] = usb_pkg
    sys.modules["usb.core"] = core_module
    sys.modules["usb.util"] = util_module
    sys.modules["usb.backend"] = backend_module
    sys.modules["usb.backend.libusb1"] = libusb1_module
    global _MODULE
    _MODULE = core
    return getattr(core, "device", None)


def bootstrap():
    """Register the ``usb`` modules with no device wrapped yet.

    A package that imports ``usb`` at module level (wifi4's backend layer does) can then be
    imported before a card exists; ``install()`` swaps in the device-backed core afterwards.
    """
    import sys

    if "usb" in sys.modules and getattr(sys.modules["usb"], "core", None) is not None:
        return
    _register(_CoreModule())


def install(fd: int, vendor: int, product: int):
    """Wrap ``fd`` and register the shim as ``usb.core`` / ``usb.util``."""
    lib = _lib()
    handle = ctypes.c_void_p()
    rc = lib.libusb_wrap_sys_device(_CONTEXT[0], int(fd), ctypes.byref(handle))
    # -5 (LIBUSB_ERROR_NOT_FOUND) can still leave a handle on some kernels; treat 0 as success.
    if rc != 0:
        raise USBError(f"libusb_wrap_sys_device failed: {rc}", rc)
    core = _CoreModule()
    core.device = Device(handle, vendor, product)
    _register(core)
    return core.device
