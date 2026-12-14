"""Разметка зоны кроватки: кликайте углы полигона на кадре с камеры.

    python tools/roi_picker.py "rtsp://user:pass@192.168.1.50:554/stream2"

ЛКМ — добавить точку, ПКМ — удалить последнюю, Enter — готово (печатает YAML для config.yaml),
Esc — выход без сохранения.
"""
import os
import sys

import cv2

os.environ.setdefault("OPENCV_FFMPEG_CAPTURE_OPTIONS", "rtsp_transport;tcp")


def grab(src):
    cap = cv2.VideoCapture(int(src) if src.isdigit() else src)
    frame = None
    for _ in range(30):  # пропускаем первые кадры, пока поток не стабилизируется
        ok, f = cap.read()
        if ok:
            frame = f
    cap.release()
    if frame is None:
        sys.exit(f"Не удалось получить кадр из {src}")
    return frame


def main():
    if len(sys.argv) < 2:
        sys.exit(__doc__)
    frame = grab(sys.argv[1])
    h, w = frame.shape[:2]
    pts = []

    def on_mouse(event, x, y, *_):
        if event == cv2.EVENT_LBUTTONDOWN:
            pts.append((x, y))
        elif event == cv2.EVENT_RBUTTONDOWN and pts:
            pts.pop()

    cv2.namedWindow("roi")
    cv2.setMouseCallback("roi", on_mouse)
    while True:
        vis = frame.copy()
        for i, p in enumerate(pts):
            cv2.circle(vis, p, 4, (0, 255, 255), -1)
            if i:
                cv2.line(vis, pts[i - 1], p, (0, 255, 255), 2)
        if len(pts) > 2:
            cv2.line(vis, pts[-1], pts[0], (0, 255, 255), 1)
        cv2.putText(vis, "LMB add, RMB undo, Enter save, Esc quit", (8, 20), cv2.FONT_HERSHEY_SIMPLEX, 0.5,
                    (255, 255, 255), 1)
        cv2.imshow("roi", vis)
        k = cv2.waitKey(30) & 0xFF
        if k == 27:
            return
        if k in (13, 10) and len(pts) >= 3:
            break
    cv2.destroyAllWindows()
    print("roi:")
    for x, y in pts:
        print(f"  - [{x / w:.3f}, {y / h:.3f}]")


if __name__ == "__main__":
    main()
