"""Детектор движения (вычитание фона MOG2) и работа с зонами."""
from __future__ import annotations

from dataclasses import dataclass
from typing import List, Optional, Sequence

import cv2
import numpy as np

Polygon = Sequence[Sequence[float]]


def normalize_polygons(value) -> List[Polygon]:
    """Принимает один полигон [[x,y],...] или список полигонов — возвращает список полигонов."""
    if not value:
        return []
    first = value[0]
    if isinstance(first, (list, tuple)) and len(first) == 2 and all(isinstance(v, (int, float)) for v in first):
        return [value]
    return list(value)


def zones_mask(shape_hw, polygons, empty_is_full: bool = True) -> np.ndarray:
    """Маска (uint8 0/255) для кадра (h, w) из нормированных полигонов (0..1)."""
    h, w = shape_hw[:2]
    polys = normalize_polygons(polygons)
    if not polys:
        return np.full((h, w), 255 if empty_is_full else 0, np.uint8)
    mask = np.zeros((h, w), np.uint8)
    for poly in polys:
        pts = np.array([[x * w, y * h] for x, y in poly], np.int32)
        cv2.fillPoly(mask, [pts], 255)
    return mask


def roi_mask(shape_hw, polygon_norm) -> np.ndarray:  # совместимость со старым кодом
    return zones_mask(shape_hw, polygon_norm)


@dataclass
class MotionResult:
    fg: np.ndarray          # маска движения в разрешении обработки (uint8 0/255)
    global_ratio: float     # доля всего кадра с движением
    reset: bool             # фон был сброшен на этом кадре (смена освещения)
    warming_up: bool        # фон ещё обучается — движение не учитываем


class MotionDetector:
    def __init__(
        self,
        proc_width: int = 640,
        history: int = 500,
        var_threshold: float = 25,
        global_reset_ratio: float = 0.5,
        warmup_sec: float = 3.0,
    ):
        self.proc_width = proc_width
        self.history = history
        self.var_threshold = var_threshold
        self.global_reset_ratio = global_reset_ratio
        self.warmup_sec = warmup_sec
        self._kernel = cv2.getStructuringElement(cv2.MORPH_ELLIPSE, (3, 3))
        self._bg = None
        self._warm_until = 0.0
        self.resets = 0

    def _new_bg(self, ts: float) -> None:
        self._bg = cv2.createBackgroundSubtractorMOG2(
            history=self.history, varThreshold=self.var_threshold, detectShadows=False
        )
        self._warm_until = ts + self.warmup_sec

    def prep(self, frame: np.ndarray) -> np.ndarray:
        h, w = frame.shape[:2]
        if w != self.proc_width:
            frame = cv2.resize(frame, (self.proc_width, int(h * self.proc_width / w)), interpolation=cv2.INTER_AREA)
        gray = frame if frame.ndim == 2 else cv2.cvtColor(frame, cv2.COLOR_BGR2GRAY)
        # размытие гасит шум матрицы, особенно заметный в ИК-режиме
        return cv2.GaussianBlur(gray, (5, 5), 0)

    def process(self, ts: float, frame: np.ndarray) -> MotionResult:
        gray = self.prep(frame)
        if self._bg is None:
            self._new_bg(ts)
        fg = self._bg.apply(gray)
        fg = cv2.morphologyEx(fg, cv2.MORPH_OPEN, self._kernel)
        global_ratio = float(np.count_nonzero(fg)) / fg.size

        warming = ts < self._warm_until
        if not warming and global_ratio > self.global_reset_ratio:
            # Почти весь кадр изменился: ИК-переключение, включили свет, камера
            # перестроила экспозицию. Это не движение — переобучаем фон.
            self._new_bg(ts)
            self._bg.apply(gray)
            self.resets += 1
            return MotionResult(np.zeros_like(fg), global_ratio, True, True)
        if warming:
            return MotionResult(np.zeros_like(fg), global_ratio, False, True)
        return MotionResult(fg, global_ratio, False, False)
