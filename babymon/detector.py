"""Обёртка над YOLO (Ultralytics). На Pi 4 используйте модель в формате NCNN."""
from __future__ import annotations

import logging
from typing import List, Sequence

import numpy as np

from .policy import Detection

log = logging.getLogger(__name__)


class ObjectDetector:
    def __init__(self, model: str, imgsz: int = 320, conf: float = 0.35,
                 labels: Sequence[str] = ("person", "cat", "dog", "bird")):
        from ultralytics import YOLO  # тяжёлый импорт — только если детектор включён

        self.model = YOLO(model, task="detect")
        self.imgsz = imgsz
        self.conf = conf
        names = self.model.names  # {id: name}
        self.class_ids = [i for i, n in names.items() if n in set(labels)]
        self.names = names
        log.info("YOLO загружена: %s, классы %s", model, [names[i] for i in self.class_ids])

    def detect(self, frame: np.ndarray) -> List[Detection]:
        res = self.model.predict(frame, imgsz=self.imgsz, conf=self.conf,
                                 classes=self.class_ids, verbose=False)[0]
        out: List[Detection] = []
        if res.boxes is None:
            return out
        xyxy = res.boxes.xyxy.cpu().numpy()
        cls = res.boxes.cls.cpu().numpy().astype(int)
        confs = res.boxes.conf.cpu().numpy()
        for b, c, p in zip(xyxy, cls, confs):
            out.append(Detection(self.names[int(c)], float(p), tuple(float(v) for v in b)))
        return out
