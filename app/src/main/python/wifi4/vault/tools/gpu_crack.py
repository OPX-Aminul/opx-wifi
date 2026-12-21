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
from itertools import islice

from wifi4.crack import wpa_psk
from wifi4.vault.tools import cpu_crack
from wifi4.vault.tools.cpu_crack import CpuCrackTool, _WordlistRun
from wifi4.models import ToolCapability
from wifi4.models.jobs import ToolName

logger = logging.getLogger(__name__)

#: Candidates per GPU batch: one fragment each, one readback per batch.
BATCH = 1024
#: The two load modes: High runs big batches back to back for top speed. Medium starts
#: with a short probe batch, measures how long one GPU draw takes on this phone, then picks
#: the batch size and rest so each draw stays short and the screen keeps getting GPU time.
HIGH_BATCH = BATCH
MEDIUM_PROBE_BATCH = 16
MEDIUM_MIN_BATCH = 8
MEDIUM_MAX_BATCH = 256
MEDIUM_TARGET_S = 0.12     # longest one GPU draw may take before it feels like a freeze
MEDIUM_MIN_REST_S = 0.01
MEDIUM_MAX_REST_S = 0.30
MEDIUM_REST_RATIO = 0.6    # rest = 60% of the draw time, so the GPU is idle part of the time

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
         "description": "Smooth screen · Auto-tunes to this phone"},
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
        self._batch = MEDIUM_PROBE_BATCH
        self._rest = 0.0
        self._adaptive = True
        self._first_batch = True

    def auto_crack_config(self):
        # Auto-crack stays on the CPU cracker: the GPU tool is only run when chosen.
        return None

    def _start_wordlist(self, job, queue, paused: bool = False) -> None:
        mode = str((job.config or {}).get("gpu_mode") or "medium").strip().lower()
        if mode == "high":
            self._batch, self._rest, self._adaptive = HIGH_BATCH, 0.0, False
        else:
            # Medium: probe with a tiny batch; _tune_medium sets the real batch and rest
            # from the time that draw actually took on this phone.
            self._batch, self._rest, self._adaptive = MEDIUM_PROBE_BATCH, 0.0, True
        self._first_batch = True
        super()._start_wordlist(job, queue, paused=paused)

    def _tune_medium(self, elapsed: float, count: int) -> None:
        """Pick the next batch and rest from how long the last GPU draw took."""
        per_candidate = elapsed / max(count, 1)
        wanted = int(MEDIUM_TARGET_S / max(per_candidate, 1e-6))
        wanted = max(MEDIUM_MIN_BATCH, min(MEDIUM_MAX_BATCH, wanted))
        # Round down to a multiple of the smallest batch.
        batch = max(MEDIUM_MIN_BATCH,
                    (wanted // MEDIUM_MIN_BATCH) * MEDIUM_MIN_BATCH)
        self._batch = batch
        draw = per_candidate * batch
        self._rest = max(MEDIUM_MIN_REST_S,
                         min(MEDIUM_MAX_REST_S, draw * MEDIUM_REST_RATIO))

    def _crack(self, run: _WordlistRun) -> None:
        try:
            run.unpaused.wait()
            if run.stop_requested.is_set():
                return
            run.counting = True
            run.passwords_total = cpu_crack._count_passwords(run)
            run.counting = False
            provider = _provider
            if provider is None:
                raise RuntimeError(_reason)
            batch: list[str] = []
            for psk in islice(self._passwords(run), run.passwords_tried, None):
                run.unpaused.wait()
                if run.stop_requested.is_set():
                    return
                batch.append(psk)
                if len(batch) >= self._batch:
                    count = len(batch)
                    started = time.monotonic()
                    self._flush(provider, batch, run)
                    elapsed = time.monotonic() - started
                    batch.clear()
                    if not run.lines_by_essid:
                        return
                    if self._adaptive:
                        # The first draw builds the GPU context and shader, so its time says
                        # nothing about speed; start tuning from the second draw.
                        if self._first_batch:
                            self._first_batch = False
                        else:
                            self._tune_medium(elapsed, count)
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
