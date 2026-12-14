"""Загрузка конфигурации: YAML поверх значений по умолчанию."""
from __future__ import annotations

import copy
import os
from typing import Any, Dict

import yaml

DEFAULTS: Dict[str, Any] = {
    "source": {
        # RTSP-адрес, путь к видеофайлу или номер веб-камеры ("0").
        "url": "0",
        # Для файлов: True — воспроизводить в реальном темпе, False — максимально быстро.
        "realtime": True,
        "reconnect_sec": 5,
    },
    # Зоны, где может быть малыш (кроватка, коврик): полигон или список полигонов, 0..1.
    # Пусто — весь кадр.
    "roi": [],
    # Зоны, где движение не учитывается: метка времени камеры, телевизор, окно со шторами.
    "ignore": [],
    "motion": {
        "proc_width": 640,          # ширина кадра для детектора движения
        "history": 500,             # кадров в модели фона MOG2
        "var_threshold": 25,        # чувствительность MOG2 (меньше — чувствительнее)
        "pixel_ratio": 0.002,       # доля КАДРА с движением малыша, чтобы кадр считался «активным»
        "min_blob_px": 30,          # пятна движения меньше этого (в пикселях обработки) — шум
        "max_blob_ratio": 0.03,     # пятно больше этой доли кадра — не малыш (≈2× площади малыша в кадре)
        "edge_blob_ratio": 0.01,    # крупное пятно у края кадра — кто-то входит или проходит у камеры
        "disturb_ratio": 0.10,      # движется больше этой доли кадра — сцена «возмущена», малышу не засчитываем
        "disturb_hold_sec": 2.0,
        "global_reset_ratio": 0.5,  # если изменилось больше этой доли кадра — смена день/ночь или свет
        "warmup_sec": 3.0,          # сколько секунд игнорировать движение после сброса фона
    },
    "activity": {
        "window_sec": 30.0,         # скользящее окно
        "active_sec": 8.0,          # сколько секунд движения малыша в окне = уведомление
    },
    "alerts": {
        "cooldown_sec": 300,        # пауза после уведомления
        "suppress_if_adult_sec": 0,  # >0: не уведомлять, если взрослый был в кадре за последние N секунд
    },
    "detector": {
        "enabled": True,
        "model": "yolo11n.pt",      # на Pi: yolo11n_ncnn_model (см. README)
        "imgsz": 640,
        "conf": 0.3,
        "interval_sec": 0.5,        # как часто запускать YOLO, пока есть движение
        "hold_sec": 3.0,            # сколько помнить рамку взрослого/кошки после последнего обнаружения
        "margin": 0.15,             # на сколько расширять рамку (доля её размера)
        "adult_min_height": 0.22,   # человек выше этой доли кадра — взрослый; ниже и в зоне — возможно малыш
        "animal_classes": ["cat", "dog", "bird"],
    },
    "clip": {
        "enabled": True,
        "pre_sec": 8,
        "post_sec": 7,
        "fps": 10,
    },
    "telegram": {
        "token": "",                # или переменная окружения TELEGRAM_BOT_TOKEN
        "chat_ids": [],             # кому слать; узнать свой — написать боту /start
        "live_url": "",             # ссылка на живое видео (go2rtc), добавляется в уведомление
        "snapshot_url": "",         # необязательно: снимок в высоком разрешении из go2rtc
    },
    "output_dir": "./out",
}


def _merge(base: Dict[str, Any], override: Dict[str, Any]) -> Dict[str, Any]:
    out = copy.deepcopy(base)
    for k, v in (override or {}).items():
        if isinstance(v, dict) and isinstance(out.get(k), dict):
            out[k] = _merge(out[k], v)
        else:
            out[k] = v
    return out


def load_dotenv(path: str = ".env") -> None:
    """Подхватить KEY=VALUE из .env (секреты: пароль камеры, токен бота). Уже заданные переменные не трогаем."""
    if not os.path.exists(path):
        return
    with open(path, "r", encoding="utf-8") as f:
        for line in f:
            line = line.strip()
            if not line or line.startswith("#") or "=" not in line:
                continue
            key, val = line.split("=", 1)
            os.environ.setdefault(key.strip(), val.strip().strip('"').strip("'"))


def load_config(path: str | None) -> Dict[str, Any]:
    load_dotenv()
    data: Dict[str, Any] = {}
    if path:
        with open(path, "r", encoding="utf-8") as f:
            data = yaml.safe_load(f) or {}
    cfg = _merge(DEFAULTS, data)
    # ${CAM_USER}, ${CAM_PASS} и т.п. в адресах подставляются из окружения / .env
    cfg["source"]["url"] = os.path.expandvars(str(cfg["source"]["url"]))
    for k in ("live_url", "snapshot_url"):
        cfg["telegram"][k] = os.path.expandvars(str(cfg["telegram"][k]))
    env_token = os.environ.get("TELEGRAM_BOT_TOKEN")
    if env_token:
        cfg["telegram"]["token"] = env_token
    env_chat = os.environ.get("TELEGRAM_CHAT_ID")
    if env_chat:
        cfg["telegram"]["chat_ids"] = [int(x) for x in env_chat.split(",") if x.strip()]
    return cfg
