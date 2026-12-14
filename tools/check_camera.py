"""Проверка камеры: подключается к stream1 и stream2, печатает параметры, сохраняет кадры в out/.
Пароль берётся из .env и в вывод не попадает.

    .venv/bin/python tools/check_camera.py
"""
import os
import sys
import time

sys.path.insert(0, os.path.join(os.path.dirname(__file__), ".."))
os.environ.setdefault("OPENCV_FFMPEG_CAPTURE_OPTIONS", "rtsp_transport;tcp")

import cv2  # noqa: E402

from babymon.config import load_config  # noqa: E402


def safe(url: str) -> str:
    if "@" in url and "://" in url:
        scheme, rest = url.split("://", 1)
        return f"{scheme}://***@{rest.rsplit('@', 1)[1]}"
    return url


def main():
    cfg = load_config("config.yaml")
    url = cfg["source"]["url"]
    if "${" in url or "://:@" in url or "://@" in url:
        sys.exit("CAM_USER / CAM_PASS не заданы — создайте файл .env (см. README)")
    os.makedirs(cfg["output_dir"], exist_ok=True)
    for name in ("stream1", "stream2"):
        u = url.rsplit("/", 1)[0] + "/" + name
        t0 = time.monotonic()
        cap = cv2.VideoCapture(u, cv2.CAP_FFMPEG)
        if not cap.isOpened():
            print(f"{name}: ❌ не открылся ({safe(u)}) — проверьте логин/пароль учётки камеры")
            continue
        frame, n, t1 = None, 0, None
        while n < 40:
            ok, f = cap.read()
            if not ok:
                break
            if t1 is None:
                t1 = time.monotonic()
            frame, n = f, n + 1
        fps = (n - 1) / (time.monotonic() - t1) if n > 1 else 0
        cap.release()
        if frame is None:
            print(f"{name}: ❌ подключился, но кадров нет")
            continue
        h, w = frame.shape[:2]
        path = os.path.join(cfg["output_dir"], f"camera-{name}.jpg")
        cv2.imwrite(path, frame)
        gray = cv2.cvtColor(frame, cv2.COLOR_BGR2GRAY)
        night = cv2.cvtColor(frame, cv2.COLOR_BGR2HSV)[:, :, 1].mean() < 8
        print(f"{name}: ✅ {w}x{h}, ~{fps:.0f} к/с, первый кадр через {t1 - t0:.1f} с, "
              f"яркость {gray.mean():.0f}, режим {'ночь (ИК)' if night else 'день'} → {path}")


if __name__ == "__main__":
    main()
