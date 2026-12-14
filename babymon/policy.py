"""Типы находок YOLO и решение об уведомлении."""
from __future__ import annotations

from collections import deque
from dataclasses import dataclass
from typing import Deque, Tuple


@dataclass
class Detection:
    label: str
    conf: float
    box: Tuple[float, float, float, float]  # x1, y1, x2, y2 в пикселях кадра


class Evidence:
    """Что видела YOLO за последние window_sec секунд."""

    def __init__(self, window_sec: float):
        self.window_sec = window_sec
        self._baby: Deque[float] = deque()
        self._adult: Deque[float] = deque()

    def add(self, ts: float, baby: bool, adult: bool) -> None:
        if baby:
            self._baby.append(ts)
        if adult:
            self._adult.append(ts)
        for q in (self._baby, self._adult):
            while q and q[0] < ts - self.window_sec:
                q.popleft()

    def clear(self) -> None:
        self._baby.clear()
        self._adult.clear()

    def adult_seen_since(self, ts: float) -> bool:
        return any(t >= ts for t in self._adult)

    def decide(self, now: float, suppress_if_adult_sec: float = 0.0) -> Tuple[bool, str]:
        """(уведомлять?, причина). Движение уже очищено от взрослых и кошек."""
        if suppress_if_adult_sec > 0 and self.adult_seen_since(now - suppress_if_adult_sec):
            return False, "в комнате взрослый"
        if self._baby:
            return True, "малыш двигается (виден на камере)"
        return True, "движение малыша (взрослые и кошки исключены)"
