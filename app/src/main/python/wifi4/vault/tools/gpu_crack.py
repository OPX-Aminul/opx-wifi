"""The phone's GPU cracker: PBKDF2-HMAC-SHA1 on a GLES 3.0 fragment shader.

The Java side (``GpuBridge``/``GpuCracker``) renders one fragment per candidate
passphrase and returns its 32-byte PMK for each candidate. This module feeds it
batches of candidates and checks the PMKs against the capture's hashlines, so the
wordlist queue, pause/resume/stop, progress lines, exhausted-wordlist records and
vault saving all stay wifi4's own — only the PBKDF2 step moves to the GPU.

The bridge is registered from Java (``opx_wifi4.set_gpu_bridge``) once the device
has a GLES 3 context with floating-point render targets; without one the tool reports
itself unavailable with the reason, and the CPU cracker stays the default.
"""
import json
import logging
import time

from wifi4.crack import wpa_psk
from wifi4.vault.tools import cpu_crack
from wifi4.vault.tools.cpu_crack import CpuCrackTool, _WordlistRun
from wifi4.models import ToolCapability
from wifi4.models.jobs import ToolName

logger = logging.getLogger(__name__)

#: Candidates per GPU batch: one fragment each, one readback per batch.
BATCH = 1024
#: The two load modes: Medium keeps batches small with a short rest between them so the
#: phone's screen keeps drawing; High runs big batches back to back for top speed.
MEDIUM_BATCH = 64
HIGH_BATCH = BATCH
MEDIUM_REST_S = 0.05

_provider = None
_available = False
_reason = "GPU cracker is not available on this device"


def set_provider(provider, available, reason=""):
    """Register the Java GPU bridge (or clear it) and why it is unavailable."""
    global _provider, _available, _reason
    _available = bool(available) and provider is not None
    _provider = provider if _available else None
    _reason = "" if _available else (str(reason) if reason else "GPU cracker is not available on this device")


def availability():
    """``(available, reason)`` for the app's ``crack_tools`` event."""
    return _available, _reason


def device_info() -> dict:
    """The Java bridge's hardware guess: ``ram_mb``, ``cores``, ``gpu``, ``tier``."""
    provider = _provider
    if provider is None:
        return {}
    try:
        text = provider.deviceInfo()
        info = json.loads(str(text)) if text else {}
        return info if isinstance(info, dict) else {}
    except Exception:
        return {}


def profiles() -> list[dict]:
    """The two GPU modes offered to the user, with Medium always recommended."""
    tier = str(device_info().get("tier") or "").lower()
    if tier == "low":
        high_desc = "Maximum speed · May lag heavily on this phone"
    else:
        high_desc = "Maximum speed · Phone may lag or get hot"
    return [
        {"id": "medium", "label": "Medium", "recommended": True,
         "description": "Smooth screen · Runs cooler"},
        {"id": "high", "label": "High", "recommended": False,
         "description": high_desc},
    ]


def _bridge_reason(provider) -> str:
    try:
        reason = str(provider.reason() or "")
        if reason:
            return reason
    except Exception:
        pass
    return _reason or "GPU cracker failed"


def pmks_for(provider, ssid: bytes, passwords: list[bytes]) -> list[bytes]:
    """Each passphrase's PMK for one SSID, computed in one GPU batch.

    The bridge takes the passphrases as one newline-separated byte blob and returns a
    latin-1 text string holding 32 bytes per passphrase; anything else is an error.
    """
    blob = b"\n".join(passwords)
    text = provider.pmkBatch(ssid, blob)
    if text is None:
        raise RuntimeError(_bridge_reason(provider))
    raw = text.encode("latin-1") if isinstance(text, str) else bytes(text)
    if len(raw) != 32 * len(passwords):
        raise RuntimeError(
            f"GPU returned {len(raw)} bytes for {len(passwords)} passphrases")
    return [raw[i * 32:(i + 1) * 32] for i in range(len(passwords))]


class GpuCrackTool(CpuCrackTool):
    name = ToolName.GPU_CRACK
    label = "GPU Crack"
    description = "GPU cracker (GLES 3.0 shader, WPA/WPA2/PMKID)"
    capabilities = ToolCapability.KILLABLE | ToolCapability.SINGLETON

    def __init__(self) -> None:
        super().__init__()
        self._batch = MEDIUM_BATCH
        self._rest = MEDIUM_REST_S

    def auto_crack_config(self):
        # Auto-crack stays on the CPU cracker: the GPU tool is only run when chosen.
        return None

    def _start_wordlist(self, job, queue) -> None:
        mode = str((job.config or {}).get("gpu_mode") or "medium").strip().lower()
        if mode == "high":
            self._batch, self._rest = HIGH_BATCH, 0.0
        else:
            self._batch, self._rest = MEDIUM_BATCH, MEDIUM_REST_S
        super()._start_wordlist(job, queue)

    def _crack(self, run: _WordlistRun) -> None:
        try:
            run.counting = True
            run.passwords_total = cpu_crack._count_passwords(run)
            run.counting = False
            provider = _provider
            if provider is None:
                raise RuntimeError(_reason)
            batch: list[str] = []
            for psk in self._passwords(run):
                run.unpaused.wait()
                if run.stop_requested.is_set():
                    return
                batch.append(psk)
                if len(batch) >= self._batch:
                    self._flush(provider, batch, run)
                    batch.clear()
                    if not run.lines_by_essid:
                        return
                    if self._rest > 0:
                        time.sleep(self._rest)
            if batch:
                self._flush(provider, batch, run)
            run.exhausted = True
        except Exception as exc:
            logger.exception("gpu_crack failed")
            run.error = str(exc)

    @staticmethod
    def _flush(provider, batch: list[str], run: _WordlistRun) -> None:
        """Try one batch against every ESSID's lines, dropping the lines it cracks."""
        encoded = [psk.encode("utf-8") for psk in batch]
        found: list[str] = []
        for essid, lines in list(run.lines_by_essid.items()):
            pmks = pmks_for(provider, essid, encoded)
            remaining = []
            for line in lines:
                uncracked = True
                for psk, pmk in zip(batch, pmks):
                    if wpa_psk.pmk_matches(pmk, line):
                        found.append(psk)
                        uncracked = False
                        break
                if uncracked:
                    remaining.append(line)
            if remaining:
                run.lines_by_essid[essid] = remaining
            else:
                del run.lines_by_essid[essid]
        for psk in dict.fromkeys(found):
            if psk not in run.keys:
                run.keys.append(psk)
        run.passwords_tried += len(batch)
