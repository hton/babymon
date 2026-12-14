"""Синтетическое «ночное ИК» видео для проверки логики без камеры.

Сценарий (по умолчанию 120 с, 640x360, 15 к/с):
   0–20 с   малыш спит неподвижно
  20–22 с   вздрагивание во сне      → уведомления быть НЕ должно
  40 с      переключение ИК/свет     → уведомления быть НЕ должно (сброс фона)
  60–85 с   малыш ворочается/встаёт  → ОДНО уведомление примерно на 68 с
  85–120 с  снова тихо

    python tools/make_test_video.py test.mp4
"""
import math
import sys

import cv2
import numpy as np

W, H, FPS, DUR = 640, 360, 15, 120
CRIB = (180, 90, 470, 300)  # x1, y1, x2, y2


def frame_at(t: float, rng: np.random.Generator) -> np.ndarray:
    bright = 70 if t < 40 else 120  # «включили свет» на 40-й секунде
    img = np.full((H, W), bright, np.uint8)
    x1, y1, x2, y2 = CRIB
    cv2.rectangle(img, (x1, y1), (x2, y2), bright + 60, 4)          # бортики кроватки
    for x in range(x1 + 20, x2, 30):
        cv2.line(img, (x, y1), (x, y2), bright + 40, 2)               # прутья
    cx, cy, ang = 320, 200, 0.0
    if 20 <= t < 22:
        cx += int(6 * math.sin(t * 20))
    if 60 <= t < 85:
        cx += int(60 * math.sin(t * 1.3))
        cy += int(30 * math.sin(t * 2.1))
        ang = 40 * math.sin(t * 0.9)
    cv2.ellipse(img, (cx, cy), (55, 28), ang, 0, 360, bright + 80, -1)   # «малыш»
    cv2.circle(img, (cx + 60, cy), 18, bright + 90, -1)                  # голова
    noise = rng.normal(0, 6, img.shape)                                   # шум ИК-матрицы
    img = np.clip(img.astype(np.float32) + noise, 0, 255).astype(np.uint8)
    return cv2.cvtColor(img, cv2.COLOR_GRAY2BGR)


def main():
    out = sys.argv[1] if len(sys.argv) > 1 else "test.mp4"
    rng = np.random.default_rng(0)
    vw = cv2.VideoWriter(out, cv2.VideoWriter_fourcc(*"mp4v"), FPS, (W, H))
    for i in range(DUR * FPS):
        vw.write(frame_at(i / FPS, rng))
    vw.release()
    x1, y1, x2, y2 = CRIB
    print(f"Готово: {out}\nЗона для config.yaml:\nroi:")
    for x, y in [(x1, y1), (x2, y1), (x2, y2), (x1, y2)]:
        print(f"  - [{x / W:.3f}, {y / H:.3f}]")


if __name__ == "__main__":
    main()
