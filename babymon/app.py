"""Основной цикл: движение → исключаем взрослых и кошек (YOLO) → остаток = малыш → Telegram."""
from __future__ import annotations

import argparse
import logging
import os
import threading
import time
from typing import List, Optional

import cv2
import numpy as np
import requests

from .activity import ActivityTracker
from .attribution import Attribution, MotionAttributor, SceneObjects, split_detections
from .clip import ClipRecorder, PendingClip, write_mp4
from .config import load_config
from .motion import MotionDetector, normalize_polygons, zones_mask
from .policy import Detection, Evidence
from .source import FrameSource
from .telegram import TelegramNotifier

log = logging.getLogger("babymon")

HELP = ("Команды:\n/snap — снимок сейчас\n/live — ссылка на видео\n/status — состояние\n"
        "/pause [мин] — не присылать уведомления (по умолчанию 60 мин)\n/resume — снова присылать")

GREEN, RED, YELLOW, GREY = (0, 200, 0), (0, 0, 255), (0, 220, 255), (160, 160, 160)


class App:
    def __init__(self, cfg: dict, show: bool = False, use_detector: bool = True,
                 duration: float = 0.0, debug_every: float = 0.0):
        self.cfg = cfg
        self.show = show
        self.duration = duration
        self.debug_every = debug_every
        m, a, d = cfg["motion"], cfg["activity"], cfg["detector"]
        self.source = FrameSource(cfg["source"]["url"], cfg["source"]["realtime"], cfg["source"]["reconnect_sec"])
        self.motion = MotionDetector(m["proc_width"], m["history"], m["var_threshold"],
                                     m["global_reset_ratio"], m["warmup_sec"])
        self.attributor = MotionAttributor(cfg["roi"], cfg["ignore"], m["min_blob_px"], d["margin"], d["hold_sec"],
                                           m["max_blob_ratio"], m["edge_blob_ratio"],
                                           m["disturb_ratio"], m["disturb_hold_sec"])
        self.tracker = ActivityTracker(a["window_sec"], a["active_sec"], m["pixel_ratio"])
        self.evidence = Evidence(a["window_sec"])
        self.detector = None
        if use_detector and d["enabled"]:
            from .detector import ObjectDetector
            self.detector = ObjectDetector(d["model"], d["imgsz"], d["conf"], ["person", *d["animal_classes"]])
        c = cfg["clip"]
        self.clips = ClipRecorder(c["pre_sec"], c["post_sec"], c["fps"]) if c["enabled"] else None
        os.makedirs(cfg["output_dir"], exist_ok=True)
        tg = cfg["telegram"]
        self.notifier = TelegramNotifier(tg["token"], tg["chat_ids"], cfg["output_dir"])

        self.quiet_until = -1e9           # время потока, до которого не уведомляем
        self.paused_until = 0.0           # time.monotonic(), ставится командой /pause
        self.last_det_ts = -1e9
        self.objects = SceneObjects()
        self.frame_zones: Optional[np.ndarray] = None
        self.attr: Optional[Attribution] = None
        self.alerts = 0
        self.suppressed = 0
        self.started = time.monotonic()
        self._frames = 0
        self._next_debug = 0.0
        # накопители для статистики
        self._stat = {"frames": 0, "baby_frames": 0, "excl_frames": 0, "dets": 0, "adult": 0, "animal": 0, "baby_det": 0}

    # ---------------- цикл ----------------
    def run(self) -> None:
        self.source.start()
        self.notifier.start_polling(self.on_command)
        log.info("Старт. Зоны малыша: %s, игнор: %d, детектор: %s",
                 len(normalize_polygons(self.cfg["roi"])) or "весь кадр",
                 len(normalize_polygons(self.cfg["ignore"])), "YOLO" if self.detector else "выключен")
        t_start = stats_t = time.monotonic()
        try:
            while True:
                try:
                    item = self.source.read()
                except TimeoutError:
                    log.warning("Нет кадров от камеры, жду…")
                    continue
                if item is None:
                    break
                ts, frame = item
                self.step(ts, frame)
                if self.show and self._show(frame):
                    break
                if self.debug_every and time.monotonic() >= self._next_debug:
                    self._next_debug = time.monotonic() + self.debug_every
                    path = os.path.join(self.cfg["output_dir"], time.strftime("debug-%H%M%S.jpg"))
                    cv2.imwrite(path, self.annotate(frame))
                if time.monotonic() - stats_t > (10 if self.duration else 60):
                    self._log_stats(time.monotonic() - stats_t)
                    stats_t = time.monotonic()
                if self.duration and time.monotonic() - t_start >= self.duration:
                    break
        except KeyboardInterrupt:
            pass
        finally:
            self._log_stats(max(1e-3, time.monotonic() - stats_t))
            self.source.stop()
            self.notifier.flush()
            if self.show:
                cv2.destroyAllWindows()
            log.info("Стоп. Уведомлений: %d, подавлено: %d", self.alerts, self.suppressed)

    def _log_stats(self, elapsed: float) -> None:
        s = self._stat
        if not s["frames"]:
            return
        log.info("%.1f к/с | кадров с движением малыша %d%%, взрослых/кошек %d%% | YOLO %d раз: взрослый %d, "
                 "животное %d, малыш %d | активность %.1f/%.0f с | сбросов фона %d",
                 s["frames"] / elapsed, 100 * s["baby_frames"] // s["frames"], 100 * s["excl_frames"] // s["frames"],
                 s["dets"], s["adult"], s["animal"], s["baby_det"],
                 self.tracker.active_seconds, self.tracker.active_sec, self.motion.resets)
        for k in s:
            s[k] = 0

    def step(self, ts: float, frame: np.ndarray) -> None:
        self._frames += 1
        self._stat["frames"] += 1
        if self.frame_zones is None or self.frame_zones.shape[:2] != frame.shape[:2]:
            self.frame_zones = zones_mask(frame.shape, self.cfg["roi"])

        m = self.motion.process(ts, frame)
        if m.reset:
            log.info("Резкая смена кадра (%.0f%%): свет, ИК или кто-то у камеры — фон переобучается",
                     m.global_ratio * 100)
            # после такого события несколько секунд не засчитываем движение малышу
            self.attributor.disturbed_until = ts + self.cfg["motion"]["warmup_sec"] + \
                self.cfg["motion"]["disturb_hold_sec"]

        # YOLO — только когда что-то движется (экономит CPU на Pi)
        if self.detector and np.count_nonzero(m.fg) >= self.cfg["motion"]["min_blob_px"] and \
                ts - self.last_det_ts >= self.cfg["detector"]["interval_sec"]:
            self._detect(ts, frame)

        self.attr = self.attributor.attribute(ts, m.fg, keep_masks=self.show or bool(self.debug_every))
        if self.attr.baby_ratio >= self.tracker.pixel_ratio:
            self._stat["baby_frames"] += 1
        if self.attr.excluded_ratio > 0:
            self._stat["excl_frames"] += 1
        self.tracker.update(ts, self.attr.baby_ratio)

        if self.clips:
            for clip in self.clips.add(ts, frame):
                threading.Thread(target=self._send_clip, args=(clip,), daemon=True).start()

        if self.tracker.awake and ts >= self.quiet_until:
            self._decide(ts, frame)

    def _detect(self, ts: float, frame: np.ndarray) -> None:
        d = self.cfg["detector"]
        self.last_det_ts = ts
        dets = self.detector.detect(frame)
        self.objects = split_detections(dets, frame.shape, self.frame_zones, d["animal_classes"], d["adult_min_height"])
        self.attributor.update(ts, self.objects, frame.shape)
        self.evidence.add(ts, baby=bool(self.objects.babies), adult=bool(self.objects.adults))
        s = self._stat
        s["dets"] += 1
        s["adult"] += bool(self.objects.adults)
        s["animal"] += bool(self.objects.animals)
        s["baby_det"] += bool(self.objects.babies)

    def _decide(self, ts: float, frame: np.ndarray) -> None:
        alert, reason = self.evidence.decide(ts, self.cfg["alerts"]["suppress_if_adult_sec"])
        active = self.tracker.active_seconds
        self.tracker.reset()
        self.evidence.clear()
        if alert and time.monotonic() < self.paused_until:
            reason, alert = "уведомления на паузе", False
        if not alert:
            self.suppressed += 1
            self.quiet_until = ts + 60
            log.info("Движение малыша %.0f с, уведомление подавлено: %s", active, reason)
            return
        self.alerts += 1
        self.quiet_until = ts + self.cfg["alerts"]["cooldown_sec"]
        log.info("УВЕДОМЛЕНИЕ: %s (движение %.0f с за %.0f с)", reason, active, self.cfg["activity"]["window_sec"])
        if not self.source.stream:
            log.info("  позиция в видеофайле: %.1f с", ts)
        caption = f"👶 Малыш проснулся?\n{reason}, {time.strftime('%H:%M:%S')}"
        live = self.cfg["telegram"]["live_url"]
        if live:
            caption += f"\n▶️ Смотреть: {live}"
        self.notifier.send_photo(self._snapshot(frame, annotate=True), caption)
        if self.clips:
            self.clips.trigger(ts, "🎞 Клип события")

    # ---------------- вспомогательное ----------------
    def annotate(self, frame: np.ndarray) -> np.ndarray:
        """Кадр с разметкой: красное — движение малыша, серое — движение взрослых/кошек, рамки YOLO."""
        vis = frame.copy()
        h, w = vis.shape[:2]
        a = self.attr
        if a is not None and a.baby_mask is not None:
            for mask, color in ((a.excluded_mask, GREY), (a.baby_mask, RED)):
                mk = cv2.resize(mask, (w, h), interpolation=cv2.INTER_NEAREST) > 0
                vis[mk] = (0.5 * vis[mk] + 0.5 * np.array(color)).astype(np.uint8)
        for poly, color in ((self.cfg["roi"], YELLOW), (self.cfg["ignore"], GREY)):
            for p in normalize_polygons(poly):
                cv2.polylines(vis, [np.array([[x * w, y * h] for x, y in p], np.int32)], True, color, 2)
        for group, color, name in ((self.objects.adults, GREEN, "adult"), (self.objects.animals, GREEN, None),
                                   (self.objects.babies, RED, "baby?")):
            for d in group:
                x1, y1, x2, y2 = map(int, d.box)
                cv2.rectangle(vis, (x1, y1), (x2, y2), color, 2)
                cv2.putText(vis, f"{name or d.label} {d.conf:.2f}", (x1, max(14, y1 - 4)),
                            cv2.FONT_HERSHEY_SIMPLEX, 0.5, color, 1)
        bar = int(w * min(1.0, self.tracker.active_seconds / self.tracker.active_sec))
        cv2.rectangle(vis, (0, h - 6), (bar, h), RED, -1)
        txt = f"baby {a.baby_ratio * 100:.2f}%  excl {a.excluded_ratio * 100:.2f}%  " if a else ""
        txt += f"active {self.tracker.active_seconds:.1f}/{self.tracker.active_sec:.0f}s"
        cv2.putText(vis, txt, (8, h - 14), cv2.FONT_HERSHEY_SIMPLEX, 0.5, (255, 255, 255), 2)
        return vis

    def _snapshot(self, frame: Optional[np.ndarray], annotate: bool = False) -> bytes:
        url = self.cfg["telegram"]["snapshot_url"]
        if url and not annotate:
            try:
                r = requests.get(url, timeout=3)
                if r.ok and r.content:
                    return r.content
            except requests.RequestException as e:
                log.debug("snapshot_url недоступен: %s", e)
        if frame is None:
            frame = np.zeros((360, 640, 3), np.uint8)
        img = self.annotate(frame) if annotate and self.attr is not None and self.attr.baby_mask is not None else frame
        return cv2.imencode(".jpg", img, [cv2.IMWRITE_JPEG_QUALITY, 90])[1].tobytes()

    def _send_clip(self, clip: PendingClip) -> None:
        path = os.path.join(self.cfg["output_dir"], time.strftime("%Y%m%d-%H%M%S") + "-clip.mp4")
        if write_mp4(clip.frames, path):
            self.notifier.send_video(path, clip.caption)

    def on_command(self, chat_id: int, text: str) -> None:
        cmd, *args = text.split()
        cmd = cmd.split("@")[0].lower()
        if cmd in ("/start", "/help"):
            self.notifier.send_message(f"Видеоняня на связи. Ваш chat_id: {chat_id}\n\n{HELP}", chat_id)
        elif cmd == "/snap":
            self.notifier.send_photo(self._snapshot(self.source.latest()), time.strftime("📷 %H:%M:%S"), chat_id)
        elif cmd == "/live":
            self.notifier.send_message(self.cfg["telegram"]["live_url"] or "live_url не задан в конфиге", chat_id)
        elif cmd == "/status":
            paused = max(0, int((self.paused_until - time.monotonic()) / 60))
            up = int((time.monotonic() - self.started) / 60)
            self.notifier.send_message(
                f"Работаю {up} мин. Уведомлений: {self.alerts}, подавлено: {self.suppressed}.\n"
                f"Активность малыша: {self.tracker.active_seconds:.0f} из {self.tracker.active_sec:.0f} с.\n"
                + (f"Пауза ещё {paused} мин." if paused else "Уведомления включены."), chat_id)
        elif cmd == "/pause":
            mins = int(args[0]) if args and args[0].isdigit() else 60
            self.paused_until = time.monotonic() + mins * 60
            self.notifier.send_message(f"⏸ Уведомления выключены на {mins} мин.", chat_id)
        elif cmd == "/resume":
            self.paused_until = 0.0
            self.notifier.send_message("▶️ Уведомления снова включены.", chat_id)
        else:
            self.notifier.send_message(HELP, chat_id)

    def _show(self, frame: np.ndarray) -> bool:
        cv2.imshow("babymon", self.annotate(frame))
        return (cv2.waitKey(1) & 0xFF) in (ord("q"), 27)


def main(argv=None) -> None:
    p = argparse.ArgumentParser(description="Локальная видеоняня")
    p.add_argument("-c", "--config", default="config.yaml")
    p.add_argument("--source", help="переопределить source.url (RTSP, файл, номер веб-камеры)")
    p.add_argument("--show", action="store_true", help="окно отладки (q — выход)")
    p.add_argument("--fast", action="store_true", help="файл обрабатывать максимально быстро")
    p.add_argument("--no-detector", action="store_true", help="без YOLO, только движение")
    p.add_argument("--duration", type=float, default=0, help="остановиться через N секунд")
    p.add_argument("--debug-every", type=float, default=0, help="сохранять размеченный кадр в output_dir каждые N с")
    p.add_argument("-v", "--verbose", action="store_true")
    a = p.parse_args(argv)
    logging.basicConfig(level=logging.DEBUG if a.verbose else logging.INFO,
                        format="%(asctime)s %(levelname)s %(name)s: %(message)s", datefmt="%H:%M:%S")
    cfg = load_config(a.config if os.path.exists(a.config) else None)
    if a.source is not None:
        cfg["source"]["url"] = a.source
    if a.fast:
        cfg["source"]["realtime"] = False
    App(cfg, show=a.show, use_detector=not a.no_detector, duration=a.duration, debug_every=a.debug_every).run()
