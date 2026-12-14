"""Источник кадров: RTSP-поток, веб-камера или видеофайл.

Для потоков чтение идёт в отдельном потоке и хранится только последний кадр,
чтобы обработка не отставала от реального времени. Обрыв связи (частый на Wi-Fi)
обрабатывается переподключением.
"""
from __future__ import annotations

import logging
import os
import threading
import time
from typing import Optional, Tuple

import cv2
import numpy as np

log = logging.getLogger(__name__)

# RTSP поверх TCP заметно устойчивее по Wi-Fi, чем UDP (меньше «рассыпаний» картинки).
os.environ.setdefault("OPENCV_FFMPEG_CAPTURE_OPTIONS", "rtsp_transport;tcp")

Frame = Tuple[float, np.ndarray]


def _parse(url: str):
    s = str(url).strip()
    return int(s) if s.isdigit() else s


def _is_stream(src) -> bool:
    return isinstance(src, int) or (isinstance(src, str) and "://" in src)


class FrameSource:
    def __init__(self, url: str, realtime: bool = True, reconnect_sec: float = 5.0):
        self.src = _parse(url)
        self.stream = _is_stream(self.src)
        self.realtime = realtime
        self.reconnect_sec = reconnect_sec
        self._cap: Optional[cv2.VideoCapture] = None
        self._lock = threading.Condition()
        self._latest: Optional[np.ndarray] = None
        self._latest_ts = 0.0
        self._seq = 0
        self._read_seq = 0
        self._stop = threading.Event()
        self._thread: Optional[threading.Thread] = None
        # для файлов
        self._file_fps = 0.0
        self._file_idx = 0
        self._t0 = 0.0

    # ---------- общий интерфейс ----------
    def start(self) -> "FrameSource":
        if self.stream:
            self._thread = threading.Thread(target=self._reader, name="frame-reader", daemon=True)
            self._thread.start()
        else:
            self._cap = cv2.VideoCapture(self.src)
            if not self._cap.isOpened():
                raise RuntimeError(f"Не удалось открыть видео: {self.src}")
            self._file_fps = self._cap.get(cv2.CAP_PROP_FPS) or 25.0
            self._t0 = time.monotonic()
        return self

    def read(self, timeout: float = 10.0) -> Optional[Frame]:
        """Следующий кадр (ts, frame). None — конец файла или остановка."""
        return self._read_stream(timeout) if self.stream else self._read_file()

    def latest(self) -> Optional[np.ndarray]:
        with self._lock:
            return None if self._latest is None else self._latest.copy()

    def stop(self) -> None:
        self._stop.set()
        if self._thread:
            self._thread.join(timeout=3)
        if self._cap is not None:
            self._cap.release()

    # ---------- файл ----------
    def _read_file(self) -> Optional[Frame]:
        assert self._cap is not None
        ok, frame = self._cap.read()
        if not ok:
            return None
        ts = self._file_idx / self._file_fps
        self._file_idx += 1
        if self.realtime:
            delay = self._t0 + ts - time.monotonic()
            if delay > 0:
                time.sleep(delay)
        with self._lock:
            self._latest = frame
        return ts, frame

    # ---------- поток ----------
    def _read_stream(self, timeout: float) -> Optional[Frame]:
        deadline = time.monotonic() + timeout
        with self._lock:
            while self._seq == self._read_seq and not self._stop.is_set():
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    raise TimeoutError("Нет кадров от камеры")
                self._lock.wait(remaining)
            if self._stop.is_set():
                return None
            self._read_seq = self._seq
            return self._latest_ts, self._latest  # type: ignore[return-value]

    def _reader(self) -> None:
        while not self._stop.is_set():
            cap = cv2.VideoCapture(self.src)
            if not cap.isOpened():
                log.warning("Камера недоступна (%s), повтор через %ss", self._safe_url(), self.reconnect_sec)
                cap.release()
                self._stop.wait(self.reconnect_sec)
                continue
            log.info("Подключено к %s", self._safe_url())
            self._cap = cap
            fails = 0
            while not self._stop.is_set():
                ok, frame = cap.read()
                if not ok:
                    fails += 1
                    if fails > 25:
                        log.warning("Поток оборвался, переподключение")
                        break
                    time.sleep(0.04)
                    continue
                fails = 0
                with self._lock:
                    self._latest = frame
                    self._latest_ts = time.monotonic()
                    self._seq += 1
                    self._lock.notify_all()
            cap.release()
            self._stop.wait(1.0)

    def _safe_url(self) -> str:
        s = str(self.src)
        if "@" in s and "://" in s:  # не печатаем пароль в лог
            scheme, rest = s.split("://", 1)
            return f"{scheme}://***@{rest.rsplit('@', 1)[1]}"
        return s
