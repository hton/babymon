"""Правило «проснулся»: суммарное время движения в скользящем окне."""
from __future__ import annotations

from collections import deque
from typing import Deque, Tuple


class ActivityTracker:
    """Считает, сколько секунд за последние window_sec в зоне было движение.

    Короткие вздрагивания во сне дают 1–3 секунды и не срабатывают;
    проснувшийся ребёнок ворочается, садится, встаёт — время быстро набирается.
    """

    def __init__(self, window_sec: float = 30.0, active_sec: float = 8.0,
                 pixel_ratio: float = 0.01, max_gap: float = 1.0):
        self.window_sec = window_sec
        self.active_sec = active_sec
        self.pixel_ratio = pixel_ratio
        self.max_gap = max_gap  # не засчитываем длинные пропуски кадров как движение
        self._samples: Deque[Tuple[float, float]] = deque()  # (ts, активные секунды)
        self._sum = 0.0
        self._last_ts: float | None = None

    def update(self, ts: float, roi_ratio: float) -> bool:
        dt = 0.0 if self._last_ts is None else min(max(ts - self._last_ts, 0.0), self.max_gap)
        self._last_ts = ts
        active = dt if roi_ratio >= self.pixel_ratio else 0.0
        self._samples.append((ts, active))
        self._sum += active
        while self._samples and self._samples[0][0] < ts - self.window_sec:
            self._sum -= self._samples.popleft()[1]
        return self.awake

    def is_moving(self, roi_ratio: float) -> bool:
        return roi_ratio >= self.pixel_ratio

    @property
    def active_seconds(self) -> float:
        return max(0.0, self._sum)

    @property
    def awake(self) -> bool:
        return self.active_seconds >= self.active_sec

    def reset(self) -> None:
        self._samples.clear()
        self._sum = 0.0
