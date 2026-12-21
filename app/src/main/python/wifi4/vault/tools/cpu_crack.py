import logging
import threading
import time
from itertools import islice
from dataclasses import dataclass, field, replace
from pathlib import Path
from typing import Any, Dict, Iterator, Optional

from wifi4.crack import wpa_psk
from wifi4.crack.hc22000_format import Hc22000Line
from wifi4.crack.passwords import DEFAULT_PASSWORDS_PATH, expand_wordlists, read_passwords, ssid_passwords
from wifi4.dot11 import wpa
from wifi4.models import HASHLINE_CAPTURE_TYPES, PersistedCapture, ToolCapability, ToolResult, ToolStatus
from wifi4.models.jobs import JobAction, JobState, ToolName
from wifi4.persist.config import Config
from wifi4.persist.exhaustion import (SSID_VARIANTS_IDENTITY, capture_hashline_ids,
                                     wordlist_identity)
from wifi4.vault.tools.base import require_hashlines
from wifi4.vault.tools.cracker import (CrackerTool, SsidPasswordsQueue,
                                        capture_ssid_variants)


logger = logging.getLogger(__name__)


@dataclass
class CpuCrackQueue(SsidPasswordsQueue):
    keys: list[str] = field(default_factory=list)   # recovered by the job's earlier wordlists
    passwords_tried: int = 0                        # in the current entry
    passwords_total: int = 0                        # in the current entry; 0 until counted


@dataclass
class _WordlistRun:
    wordlist: Optional[Path]                    # None while trying the SSID passwords
    ssid_passwords: list[str]
    lines_by_essid: dict[bytes, list[Hc22000Line]]
    passwords_tried: int = 0
    passwords_total: int = 0
    keys: list[str] = field(default_factory=list)
    exhausted: bool = False
    error: Optional[str] = None
    started_at: float = field(default_factory=time.monotonic)
    counting: bool = True                 # still counting the candidates (no percent yet)
    stop_requested: threading.Event = field(default_factory=threading.Event)
    unpaused: threading.Event = field(default_factory=threading.Event)
    thread: threading.Thread = field(init=False)

    def request_stop(self) -> None:
        self.stop_requested.set()
        self.unpaused.set()


def _count_passwords(run: _WordlistRun) -> int:
    """An upper bound of the run's candidates: every wordlist line, or the SSID list size."""
    if run.wordlist is None:
        return len(run.ssid_passwords)
    try:
        with run.wordlist.open("rb") as wordlist:
            return sum(1 for _ in wordlist)
    except OSError:
        return 0


def _duration(seconds: float) -> str:
    """``45s``, ``3m 05s`` or ``1h 20m``, to keep the progress line short."""
    seconds = int(max(seconds, 0))
    if seconds < 60:
        return f"{seconds}s"
    if seconds < 3600:
        return f"{seconds // 60}m {seconds % 60:02d}s"
    return f"{seconds // 3600}h {(seconds % 3600) // 60:02d}m"


def _progress_message(state: str, run: _WordlistRun, percent: float) -> str:
    """One progress line: state, percent, tried/total, speed and ETA, e.g.
    ``Running · 12.34% · 1,234/10,000 · 350 p/s · ETA 25s``."""
    if run.counting:
        return "Counting passwords…"
    parts = [state, f"{percent:.2f}%"]
    if run.passwords_total > 0:
        parts.append(f"{run.passwords_tried:,}/{run.passwords_total:,}")
    elapsed = time.monotonic() - run.started_at
    if run.passwords_tried > 0 and elapsed > 0.2:
        rate = run.passwords_tried / elapsed
        parts.append(f"{rate:.0f} p/s")
        remaining = max(run.passwords_total - run.passwords_tried, 0)
        if remaining > 0:
            parts.append("ETA " + _duration(remaining / rate))
    return " · ".join(parts)


def _lines_by_essid(capture_path: str) -> dict[bytes, list[Hc22000Line]]:
    by_essid: dict[bytes, list[Hc22000Line]] = {}
    for _, line in require_hashlines(capture_path):
        by_essid.setdefault(bytes.fromhex(line.essid), []).append(line)
    return by_essid


def _ap_ssid_variants(job: JobState) -> list[str]:
    if not job.config.get("ap_ssid_passwords", True):
        return []
    return capture_ssid_variants(job.hashlines_path)


def _ssid_passwords(job: JobState, ap_ssid_variants: list[str]) -> list[str]:
    probed_ssid_passwords = ssid_passwords(job.config.get("extra_passwords", []))
    return list(dict.fromkeys(ap_ssid_variants + probed_ssid_passwords))


class CpuCrackTool(CrackerTool[CpuCrackQueue]):
    name = ToolName.CPU_CRACK
    label = "CPU Crack"
    description = "Built-in CPU cracker (WPA/WPA2/PMKID)"
    capabilities = ToolCapability.KILLABLE | ToolCapability.SINGLETON | ToolCapability.ADOPTABLE
    capture_types = HASHLINE_CAPTURE_TYPES
    queue_type = CpuCrackQueue

    def __init__(self) -> None:
        self._runs: Dict[str, _WordlistRun] = {}

    def auto_crack_config(self) -> Optional[dict[str, Any]]:
        settings = Config.cpu_crack
        if not (settings.wordlists or settings.default_passwords or settings.ap_ssid_passwords
                or settings.probed_ssid_passwords):
            return None
        return {"wordlists": list(settings.wordlists),
                "default_passwords": settings.default_passwords,
                "ap_ssid_passwords": settings.ap_ssid_passwords,
                "probed_ssid_passwords": settings.probed_ssid_passwords}

    def launch(self, job: JobState, capture: PersistedCapture) -> None:
        requested = job.config.get("wordlists") or []
        wordlists = expand_wordlists(requested)
        if requested and not wordlists:
            raise ValueError(f"Wordlist not found: {', '.join(requested)}")
        if job.config.get("default_passwords"):
            default_list = DEFAULT_PASSWORDS_PATH.resolve()
            if default_list.is_file():
                wordlists.insert(0, str(default_list))
        wordlists = list(dict.fromkeys(wordlists))
        require_hashlines(job.hashlines_path)
        queue = CpuCrackQueue(wordlists=wordlists, ssid=capture.ssid or "", bssid=capture.bssid,
                              capture_ids=capture_hashline_ids(job.hashlines_path),
                              identities=[wordlist_identity(path) for path in wordlists])
        ap_ssid_variants = _ap_ssid_variants(job)
        if _ssid_passwords(job, ap_ssid_variants):
            queue.ssid_passwords_index = 1 if job.config.get("default_passwords") else 0
            queue.identities.insert(queue.ssid_passwords_index,
                                    SSID_VARIANTS_IDENTITY if ap_ssid_variants else "")
        if not queue.entry_count:
            raise ValueError("No passwords to try: choose a wordlist or a password source")
        self._start_wordlist(job, queue)

    def _start_wordlist(self, job: JobState, queue: CpuCrackQueue, paused: bool = False) -> None:
        lines_by_essid = _lines_by_essid(job.hashlines_path)
        for key in queue.keys:
            self._remove_cracked_lines(key, lines_by_essid)
        run = _WordlistRun(
            wordlist=Path(queue.current) if queue.current else None,
            ssid_passwords=(_ssid_passwords(job, _ap_ssid_variants(job))
                            if queue.on_ssid_passwords else []),
            lines_by_essid=lines_by_essid,
            passwords_tried=queue.passwords_tried,
            passwords_total=queue.passwords_total)
        if not paused:
            run.unpaused.set()
        run.thread = threading.Thread(target=self._crack, args=(run,), daemon=True,
                                      name=f"cpu_crack {queue.label}")
        self._runs[job.job_id] = run
        queue.write_to(job)
        run.thread.start()
        logger.info(f"cpu_crack running for {queue.label}")

    def _crack(self, run: _WordlistRun) -> None:
        try:
            run.unpaused.wait()
            if run.stop_requested.is_set():
                return
            if not run.passwords_total:
                run.counting = True
                run.passwords_total = _count_passwords(run)
                run.counting = False
            for psk in islice(self._passwords(run), run.passwords_tried, None):
                run.unpaused.wait()
                if run.stop_requested.is_set():
                    return
                if self._remove_cracked_lines(psk, run.lines_by_essid):
                    run.keys.append(psk)
                    if not run.lines_by_essid:
                        return
                run.passwords_tried += 1
            run.exhausted = True
        except Exception as exc:
            logger.exception(f"cpu_crack failed on {run.wordlist or 'SSID passwords'}")
            run.error = str(exc)

    @staticmethod
    def _passwords(run: _WordlistRun) -> Iterator[str]:
        return read_passwords(run.wordlist) if run.wordlist is not None else iter(run.ssid_passwords)

    @staticmethod
    def _remove_cracked_lines(psk: str, lines_by_essid: dict[bytes, list[Hc22000Line]]) -> bool:
        """Drop the lines ``psk`` cracks (and any ESSID left with none); whether it cracked one."""
        cracked_any = False
        for essid, lines in list(lines_by_essid.items()):
            pmk = wpa.derive_pmk(psk, essid)
            uncracked = [line for line in lines if not wpa_psk.pmk_matches(pmk, line)]
            if len(uncracked) < len(lines):
                cracked_any = True
                if uncracked:
                    lines_by_essid[essid] = uncracked
                else:
                    del lines_by_essid[essid]
        return cracked_any

    def poll_status(self, job: JobState, assume_dead: bool = False) -> ToolResult:
        queue = CpuCrackQueue.from_job(job)
        run = self._runs.get(job.job_id)
        keys = tuple(dict.fromkeys([*queue.keys, *(run.keys if run is not None else [])]))
        if run is not None and not assume_dead and run.thread.is_alive():
            queue.passwords_tried = run.passwords_tried
            queue.passwords_total = run.passwords_total
            queue.keys = list(keys)
            queue.write_to(job)
            percent = run.passwords_tried / run.passwords_total * 100 if run.passwords_total else 0.0
            state = "Running" if run.unpaused.is_set() else "Paused"
            message = _progress_message(state, run, percent)
            return replace(self._running(message, percent, queue), keys=keys)

        if run is None and not assume_dead and not queue.stopped:
            wordlist = queue.current
            if wordlist is not None and (not Path(wordlist).is_file()
                                         or wordlist_identity(wordlist) != queue.identities[queue.index]):
                return ToolResult(status=ToolStatus.ERROR, value=f"Wordlist changed or missing: {wordlist}")
            percent = queue.passwords_tried / queue.passwords_total * 100 if queue.passwords_total else 0.0
            self._start_wordlist(job, queue, paused=True)
            return self._running(self._progress_msg("Paused", percent), percent, queue)

        self._runs.pop(job.job_id, None)
        queue.keys = list(keys)
        queue.write_to(job)
        if keys and run is not None and not run.lines_by_essid:
            return self._cracked(keys)
        ended = self._wordlist_ended(job, queue, exhausted=run is not None and run.exhausted)
        if keys and (ended is None or ended.status is ToolStatus.FAILURE):
            return self._cracked(keys)
        if ended is not None:
            return replace(ended, keys=keys)
        reason = run.error if run is not None else None
        return ToolResult(status=ToolStatus.ERROR, value=reason or "cpu_crack ended without recovering the key")

    def _start_next_wordlist(self, job: JobState, queue: CpuCrackQueue) -> None:
        queue.passwords_tried = 0
        queue.passwords_total = 0
        super()._start_next_wordlist(job, queue)

    def _live_run(self, job: JobState) -> Optional[_WordlistRun]:
        run = self._runs.get(job.job_id)
        return run if run is not None and run.thread.is_alive() else None

    def _request_stop(self, job: JobState, queue: CpuCrackQueue) -> bool:
        run = self._live_run(job)
        if run is None:
            return False
        run.request_stop()
        return True

    def _request_pause(self, job: JobState, queue: CpuCrackQueue) -> bool:
        run = self._live_run(job)
        if run is None:
            return False
        run.unpaused.clear()
        return True

    def _request_resume(self, job: JobState, queue: CpuCrackQueue) -> bool:
        run = self._live_run(job)
        if run is None:
            return False
        run.unpaused.set()
        return True

    def _kill(self, job: JobState) -> None:
        run = self._runs.get(job.job_id)
        if run is not None:
            run.request_stop()
            run.thread.join()

    def _running_actions(self, queue: CpuCrackQueue, progress_msg: str) -> JobAction:
        if queue.stopped or queue.skipping_wordlist:
            return JobAction.STOP
        return self._queue_actions(queue) | self._pause_action(progress_msg)
