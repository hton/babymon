"""Уведомления и команды через Telegram Bot API.

Отправка идёт в фоновом потоке, чтобы медленная сеть не тормозила анализ видео.
Без токена работает «сухой» режим: фото и клипы сохраняются в output_dir.
"""
from __future__ import annotations

import logging
import os
import queue
import shutil
import threading
import time
from typing import Callable, Iterable, Optional

import requests

log = logging.getLogger(__name__)

API = "https://api.telegram.org/bot{token}/{method}"


class TelegramNotifier:
    def __init__(self, token: str, chat_ids: Iterable[int], output_dir: str = "./out"):
        self.token = token or ""
        self.chat_ids = [int(c) for c in chat_ids or []]
        self.output_dir = output_dir
        self.dry_run = not (self.token and self.chat_ids)
        os.makedirs(output_dir, exist_ok=True)
        self._q: "queue.Queue[tuple]" = queue.Queue(maxsize=50)
        self._stop = threading.Event()
        threading.Thread(target=self._worker, name="tg-sender", daemon=True).start()
        if self.dry_run:
            log.warning("Telegram не настроен (нет token или chat_ids) — уведомления сохраняются в %s", output_dir)

    # ---------- отправка ----------
    def send_message(self, text: str, chat_id: Optional[int] = None) -> None:
        self._enqueue(("message", text, None, chat_id))

    def send_photo(self, jpeg: bytes, caption: str, chat_id: Optional[int] = None) -> None:
        self._enqueue(("photo", caption, jpeg, chat_id))

    def send_video(self, path: str, caption: str, chat_id: Optional[int] = None) -> None:
        self._enqueue(("video", caption, path, chat_id))

    def _enqueue(self, item: tuple) -> None:
        try:
            self._q.put_nowait(item)
        except queue.Full:
            log.warning("Очередь Telegram переполнена, сообщение отброшено")

    def flush(self, timeout: float = 30.0) -> None:
        end = time.monotonic() + timeout
        while not self._q.empty() and time.monotonic() < end:
            time.sleep(0.1)
        time.sleep(0.2)

    def _worker(self) -> None:
        while not self._stop.is_set():
            kind, text, payload, chat_id = self._q.get()
            targets = [chat_id] if chat_id else self.chat_ids
            try:
                if self.dry_run:
                    self._save_local(kind, text, payload)
                else:
                    for cid in targets:
                        self._send(kind, text, payload, cid)
            except Exception as e:  # noqa: BLE001
                log.error("Ошибка отправки в Telegram: %s", e)
            finally:
                self._q.task_done()

    def _send(self, kind: str, text: str, payload, chat_id: int) -> None:
        for attempt in range(3):
            try:
                if kind == "message":
                    r = requests.post(self._url("sendMessage"), data={"chat_id": chat_id, "text": text}, timeout=20)
                elif kind == "photo":
                    r = requests.post(self._url("sendPhoto"), data={"chat_id": chat_id, "caption": text},
                                      files={"photo": ("snap.jpg", payload, "image/jpeg")}, timeout=30)
                else:
                    with open(payload, "rb") as f:
                        r = requests.post(self._url("sendVideo"),
                                          data={"chat_id": chat_id, "caption": text, "supports_streaming": "true"},
                                          files={"video": (os.path.basename(payload), f, "video/mp4")}, timeout=120)
                if r.ok:
                    return
                log.warning("Telegram ответил %s: %s", r.status_code, r.text[:200])
                if r.status_code < 500 and r.status_code != 429:
                    return
            except requests.RequestException as e:
                log.warning("Сеть недоступна (%s), попытка %d", e, attempt + 1)
            time.sleep(2 * (attempt + 1))

    def _save_local(self, kind: str, text: str, payload) -> None:
        stamp = time.strftime("%Y%m%d-%H%M%S")
        if kind == "photo":
            path = os.path.join(self.output_dir, f"{stamp}-alert.jpg")
            with open(path, "wb") as f:
                f.write(payload)
            log.info("[dry-run] фото: %s | %s", path, text)
        elif kind == "video":
            dst = os.path.join(self.output_dir, os.path.basename(payload))
            if os.path.abspath(dst) != os.path.abspath(payload):
                shutil.copy(payload, dst)
            log.info("[dry-run] видео: %s | %s", dst, text)
        else:
            log.info("[dry-run] сообщение: %s", text)

    def _url(self, method: str) -> str:
        return API.format(token=self.token, method=method)

    # ---------- команды ----------
    def start_polling(self, handler: Callable[[int, str], None]) -> None:
        """Long polling getUpdates; handler(chat_id, text) вызывается для каждой команды."""
        if not self.token:
            return
        threading.Thread(target=self._poll, args=(handler,), name="tg-poll", daemon=True).start()

    def _poll(self, handler: Callable[[int, str], None]) -> None:
        offset = 0
        while not self._stop.is_set():
            try:
                r = requests.get(self._url("getUpdates"),
                                 params={"timeout": 30, "offset": offset, "allowed_updates": '["message"]'},
                                 timeout=40)
                for upd in r.json().get("result", []):
                    offset = upd["update_id"] + 1
                    msg = upd.get("message") or {}
                    text = (msg.get("text") or "").strip()
                    chat_id = (msg.get("chat") or {}).get("id")
                    if not text or chat_id is None:
                        continue
                    if chat_id not in self.chat_ids:
                        log.warning("Сообщение от неизвестного chat_id=%s (%r). Чтобы разрешить, добавьте его в "
                                    "telegram.chat_ids", chat_id, text)
                        continue
                    handler(chat_id, text)
            except Exception as e:  # noqa: BLE001
                log.warning("getUpdates: %s", e)
                self._stop.wait(5)

    def stop(self) -> None:
        self._stop.set()
