"""Кольцевой буфер кадров и сборка коротких клипов события (до и после)."""
from __future__ import annotations

import logging
import shutil
import subprocess
from collections import deque
from dataclasses import dataclass, field
from typing import Deque, List, Optional, Tuple

import cv2
import numpy as np

log = logging.getLogger(__name__)


@dataclass
class PendingClip:
    end_ts: float
    caption: str
    frames: List[Tuple[float, bytes]] = field(default_factory=list)


class ClipRecorder:
    """Хранит последние pre_sec секунд в JPEG (экономит память на Pi)."""

    def __init__(self, pre_sec: float = 8, post_sec: float = 7, fps: float = 10, quality: int = 80):
        self.pre_sec = pre_sec
        self.post_sec = post_sec
        self.min_dt = 1.0 / fps
        self.quality = quality
        self._buf: Deque[Tuple[float, bytes]] = deque()
        self._last_ts = -1e9
        self._pending: List[PendingClip] = []

    def add(self, ts: float, frame: np.ndarray) -> List[PendingClip]:
        """Добавить кадр; вернуть клипы, которые полностью записаны."""
        if ts - self._last_ts < self.min_dt:
            return []
        self._last_ts = ts
        ok, jpg = cv2.imencode(".jpg", frame, [cv2.IMWRITE_JPEG_QUALITY, self.quality])
        if not ok:
            return []
        item = (ts, jpg.tobytes())
        self._buf.append(item)
        while self._buf and self._buf[0][0] < ts - self.pre_sec:
            self._buf.popleft()
        done = []
        for p in self._pending:
            p.frames.append(item)
            if ts >= p.end_ts:
                done.append(p)
        self._pending = [p for p in self._pending if p not in done]
        return done

    def trigger(self, ts: float, caption: str) -> None:
        self._pending.append(PendingClip(end_ts=ts + self.post_sec, caption=caption, frames=list(self._buf)))


def write_mp4(frames: List[Tuple[float, bytes]], path: str) -> Optional[str]:
    """Собрать mp4 (H.264, чтобы Telegram показывал его как видео)."""
    if len(frames) < 2:
        return None
    duration = max(frames[-1][0] - frames[0][0], 0.1)
    fps = max(1.0, (len(frames) - 1) / duration)
    if shutil.which("ffmpeg"):
        cmd = ["ffmpeg", "-y", "-loglevel", "error", "-f", "image2pipe", "-framerate", f"{fps:.2f}",
               "-c:v", "mjpeg", "-i", "-", "-c:v", "libx264", "-preset", "veryfast",
               "-pix_fmt", "yuv420p", "-vf", "scale=trunc(iw/2)*2:trunc(ih/2)*2",
               "-movflags", "+faststart", path]
        try:
            proc = subprocess.run(cmd, input=b"".join(f for _, f in frames), timeout=120)
            if proc.returncode == 0:
                return path
            log.warning("ffmpeg завершился с кодом %s, пробую OpenCV", proc.returncode)
        except Exception as e:  # noqa: BLE001
            log.warning("ffmpeg не сработал (%s), пробую OpenCV", e)
    first = cv2.imdecode(np.frombuffer(frames[0][1], np.uint8), cv2.IMREAD_COLOR)
    h, w = first.shape[:2]
    vw = cv2.VideoWriter(path, cv2.VideoWriter_fourcc(*"mp4v"), fps, (w, h))
    for _, f in frames:
        vw.write(cv2.imdecode(np.frombuffer(f, np.uint8), cv2.IMREAD_COLOR))
    vw.release()
    return path
