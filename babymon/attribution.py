"""Чьё это движение? Исключаем взрослых и кошек — остаток считаем движением малыша.

Малыша стандартная YOLO почти не видит (лежит, под дугой с игрушками, укрыт),
поэтому определяем его «от противного»: всё движение в зонах, которое не касается
рамок взрослых и животных.
"""
from __future__ import annotations

from dataclasses import dataclass, field
from typing import List, Optional, Sequence, Tuple

import cv2
import numpy as np

from .motion import zones_mask
from .policy import Detection

Box = Tuple[float, float, float, float]  # нормированные x1, y1, x2, y2


@dataclass
class Exclusion:
    label: str
    box: Box
    until: float


@dataclass
class Attribution:
    baby_ratio: float                    # доля кадра: движение, приписанное малышу
    excluded_ratio: float                # доля кадра: движение взрослых/кошек
    baby_mask: Optional[np.ndarray] = None
    excluded_mask: Optional[np.ndarray] = None
    blobs_baby: int = 0
    blobs_excluded: int = 0


@dataclass
class SceneObjects:
    adults: List[Detection] = field(default_factory=list)
    animals: List[Detection] = field(default_factory=list)
    babies: List[Detection] = field(default_factory=list)  # «человек», но маленький и в зоне — вероятно малыш


def split_detections(dets: Sequence[Detection], frame_hw, zones: np.ndarray,
                     animal_classes: Sequence[str], adult_min_height: float = 0.22,
                     baby_inside_min: float = 0.6) -> SceneObjects:
    """Раскладывает находки YOLO: взрослые, животные, возможный малыш.

    Человек считается взрослым, если его рамка выше adult_min_height кадра
    или он в основном вне зон малыша. Иначе — это, вероятно, сам малыш
    (его движение НЕ исключаем).
    """
    h, w = frame_hw[:2]
    zh, zw = zones.shape[:2]
    # Без заданных зон малыша отличить его от сидящего взрослого по размеру нельзя —
    # тогда любой найденный человек считается взрослым.
    zones_defined = bool(zones.size) and not zones.all()
    out = SceneObjects()
    for d in dets:
        if d.label in animal_classes:
            out.animals.append(d)
        elif d.label == "person":
            x1, y1, x2, y2 = d.box
            height = (y2 - y1) / h
            zx1, zx2 = int(max(0, x1 / w * zw)), int(min(zw, x2 / w * zw))
            zy1, zy2 = int(max(0, y1 / h * zh)), int(min(zh, y2 / h * zh))
            area = max(1, (zx2 - zx1) * (zy2 - zy1))
            inside = float(np.count_nonzero(zones[zy1:zy2, zx1:zx2])) / area if zx2 > zx1 and zy2 > zy1 else 0.0
            if zones_defined and height < adult_min_height and inside >= baby_inside_min:
                out.babies.append(d)
            else:
                out.adults.append(d)
    return out


class MotionAttributor:
    def __init__(self, zones=None, ignore=None, min_blob_px: int = 30,
                 margin: float = 0.15, hold_sec: float = 3.0,
                 max_blob_ratio: float = 0.03, edge_blob_ratio: float = 0.01,
                 disturb_ratio: float = 0.10, disturb_hold_sec: float = 2.0):
        self.zones_poly = zones or []
        self.ignore_poly = ignore or []
        self.min_blob_px = min_blob_px
        self.margin = margin
        self.hold_sec = hold_sec
        self.max_blob_ratio = max_blob_ratio      # пятно больше — не малыш (взрослый у камеры)
        self.edge_blob_ratio = edge_blob_ratio    # крупное пятно у края кадра — кто-то входит/проходит
        self.disturb_ratio = disturb_ratio        # движется большая часть кадра — сцена «возмущена»
        self.disturb_hold_sec = disturb_hold_sec
        self.disturbed_until = -1e9
        self.exclusions: List[Exclusion] = []
        self._shape = None
        self._zones = None   # маска зон в разрешении обработки
        self._ignore = None

    def masks_for(self, shape_hw):
        if self._shape != shape_hw[:2]:
            self._shape = shape_hw[:2]
            self._zones = zones_mask(shape_hw, self.zones_poly, empty_is_full=True)
            self._ignore = zones_mask(shape_hw, self.ignore_poly, empty_is_full=False)
        return self._zones, self._ignore

    def update(self, ts: float, objects: SceneObjects, frame_hw) -> None:
        """Запомнить рамки взрослых и животных на hold_sec секунд."""
        h, w = frame_hw[:2]
        for d in objects.adults + objects.animals:
            x1, y1, x2, y2 = d.box
            self.exclusions.append(Exclusion(d.label, (x1 / w, y1 / h, x2 / w, y2 / h), ts + self.hold_sec))
        self.exclusions = [e for e in self.exclusions if e.until >= ts]

    def active(self, ts: float) -> List[Exclusion]:
        return [e for e in self.exclusions if e.until >= ts]

    def _exclusion_mask(self, ts: float, shape_hw) -> np.ndarray:
        h, w = shape_hw[:2]
        mask = np.zeros((h, w), np.uint8)
        for e in self.active(ts):
            x1, y1, x2, y2 = e.box
            mx, my = (x2 - x1) * self.margin, (y2 - y1) * self.margin
            p1 = (int(max(0, (x1 - mx) * w)), int(max(0, (y1 - my) * h)))
            p2 = (int(min(w - 1, (x2 + mx) * w)), int(min(h - 1, (y2 + my) * h)))
            cv2.rectangle(mask, p1, p2, 255, -1)
        return mask

    def attribute(self, ts: float, fg: np.ndarray, keep_masks: bool = False) -> Attribution:
        zones, ignore = self.masks_for(fg.shape)
        motion = fg.copy()
        motion[ignore > 0] = 0
        h, w = motion.shape[:2]
        total = float(motion.size)
        if np.count_nonzero(motion) / total > self.disturb_ratio:
            self.disturbed_until = ts + self.disturb_hold_sec
        disturbed = ts < self.disturbed_until

        # Пятна оцениваем целиком (по всему кадру), а малышу засчитываем только их часть внутри зон.
        n, labels, stats, _ = cv2.connectedComponentsWithStats(motion, connectivity=8)
        excl = self._exclusion_mask(ts, fg.shape)
        other_full = np.zeros_like(motion)   # «чужие» пятна целиком — для проверки соседства
        candidates = []
        verdicts = []
        for i in range(1, n):
            area = stats[i, cv2.CC_STAT_AREA]
            if area < self.min_blob_px:
                continue  # шум
            x, y, bw, bh = stats[i, 0], stats[i, 1], stats[i, 2], stats[i, 3]
            comp = labels[y:y + bh, x:x + bw] == i
            touches_edge = x == 0 or y == 0 or x + bw >= w or y + bh >= h
            is_other = (
                disturbed
                or area > self.max_blob_ratio * total                       # слишком крупно для малыша
                or (touches_edge and area > self.edge_blob_ratio * total)   # входит в кадр / у камеры
                or bool(np.any(excl[y:y + bh, x:x + bw][comp]))            # касается рамки взрослого/кошки
            )
            if is_other:
                other_full[y:y + bh, x:x + bw][comp] = 255
            in_zone = comp & (zones[y:y + bh, x:x + bw] > 0)
            if in_zone.any():
                candidates.append((x, y, bw, bh, comp, in_zone))
                verdicts.append(is_other)

        # Мелкие обрывки рядом с «чужим» пятном — его же края (ноги у камеры, плед под рукой взрослого).
        if other_full.any():
            k = max(3, w // 40) | 1
            near_other = cv2.dilate(other_full, cv2.getStructuringElement(cv2.MORPH_ELLIPSE, (k, k)))
        else:
            near_other = None

        baby = np.zeros_like(motion)
        excluded = np.zeros_like(motion)
        nb = ne = 0
        for (x, y, bw, bh, comp, in_zone), is_other in zip(candidates, verdicts):
            if not is_other and near_other is not None and np.any(near_other[y:y + bh, x:x + bw][comp]):
                is_other = True
            target = excluded if is_other else baby
            target[y:y + bh, x:x + bw][in_zone] = 255
            if is_other:
                ne += 1
            else:
                nb += 1
        return Attribution(
            baby_ratio=float(np.count_nonzero(baby)) / total,
            excluded_ratio=float(np.count_nonzero(excluded)) / total,
            baby_mask=baby if keep_masks else None,
            excluded_mask=excluded if keep_masks else None,
            blobs_baby=nb, blobs_excluded=ne,
        )
