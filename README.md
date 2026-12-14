# babymon — локальная видеоняня с ИИ

Камера Tapo в домашней Wi-Fi → приложение на ТВ-приставке, телефоне или Mac → уведомление, когда малыш проснулся,
полез в опасную зону или плачет. Видео никуда не уходит из дома.

## Состав

| Папка | Что это |
|---|---|
| `tvapp/app` | Android: приставка Android TV (сборка `tv`) и телефон (сборка `mobile`) |
| `tvapp/desktop` | macOS (Apple Silicon): Kotlin + Swing, FFmpeg (JavaCV), ONNX Runtime |
| `tvapp/app/src/main/java/app/babymon/tv/core` | общий код всех версий: анализ движения, зоны, плач, узнавание комнаты, поворот камеры (ONVIF), синхронизация |
| `babymon/`, `tests/`, `tools/`, `deploy/` | первый прототип на Python (Raspberry Pi), описан ниже |

Готовые сборки — в Releases (APK для ТВ и телефона, DMG для Mac).

## Сборка

```
cd tvapp
./gradlew :app:assembleTvRelease :app:assembleMobileRelease   # Android TV и телефон
./gradlew :desktop:dmg                                         # macOS → dist/videonyanya-mac.dmg
./gradlew :app:testTvDebugUnitTest :desktop:test               # проверки
```

Нужны JDK 17 и Android SDK. Пароли камеры в код не попадают: их вводят в настройках приложения.

Подпись Android-версий для выпуска — постоянным ключом из `~/.babymon-signing` (в репозиторий не входит):

```
./sign-apk.sh app/build/outputs/apk/tv/release/app-tv-release.apk dist/videonyanya.apk
./sign-apk.sh app/build/outputs/apk/mobile/release/app-mobile-release.apk dist/videonyanya-phone.apk
```

Цепочка смены подписи (lineage) позволяет поставить такие APK поверх ранних версий с отладочной подписью без потери данных.

---

## Прототип на Python (Raspberry Pi)

Камера по Wi-Fi → Raspberry Pi 4B → уведомление в Telegram, когда ребёнок проснулся, + живое видео на телефоне.
Видео никуда не уходит из дома.

```
камера ──RTSP──▶ go2rtc ──WebRTC──▶ телефон (живое видео)
                   │
                   └─ поток 640x360 ─▶ babymon: движение в зоне кроватки (OpenCV MOG2)
                                         → «двигается ≥ 8 с из 30» (активность)
                                         → проверка YOLO: взрослый рядом? кошка? ребёнок?
                                         → Telegram: фото + ссылка, затем клип 15 с
```

Почему не «человек в кадре → уведомление»: ребёнок лежит в кроватке всю ночь, а под одеялом
и в ИК-режиме YOLO его часто не видит. Поэтому главный сигнал — **длительное движение в зоне**,
а YOLO только отсекает ложные случаи (подошёл взрослый, в кроватку залезла кошка).

## Быстрый старт на Mac / ПК

```bash
python3 -m venv .venv && .venv/bin/pip install -r requirements.txt
.venv/bin/pytest -q                                   # тесты логики

# проверка без камеры на синтетическом «ночном» видео
.venv/bin/python tools/make_test_video.py test.mp4    # печатает roi для конфига
cp config.example.yaml config.yaml                    # вставьте roi, source.url: test.mp4
.venv/bin/python -m babymon --show                    # окно отладки, q — выход
```

Без токена Telegram программа работает в «сухом» режиме: фото и клипы складываются в `./out`.
Флаги: `--source <url|файл|0>`, `--show`, `--fast` (файл без паузы), `--no-detector`, `-v`.

## Telegram

1. В Telegram откройте @BotFather → `/newbot` → получите токен.
2. `export TELEGRAM_BOT_TOKEN=...` (на Pi — в файл `.env`: `TELEGRAM_BOT_TOKEN=...`).
3. Запустите babymon, напишите боту `/start` — в логе появится ваш `chat_id`. Впишите его в `telegram.chat_ids`
   (бот отвечает только этим chat_id). Можно указать несколько — оба родителя.

Команды бота: `/snap` — снимок, `/live` — ссылка на видео, `/status`, `/pause 60`, `/resume`.

## Камера

**TP-Link Tapo C200/C210** — проще всего: RTSP, второй поток 640x360 H.264, ИК, микрофон.
В приложении Tapo: настройки камеры → «Расширенные» → «Учётная запись камеры» (логин/пароль для RTSP).
После настройки можно запретить камере выход в интернет на роутере.

**Xiaomi Mi 360 1080p (MJSXJ05CM)** — стандартного RTSP нет. Вариант: модуль `xiaomi` в go2rtc ≥ 1.9.13
(нужен вход в аккаунт Mi Home; поддержка именно этой модели не подтверждена — проверьте). Минусы: видео H.265
(не все браузеры его показывают по WebRTC, перекодирование нагружает Pi 4), зависимость от аккаунта Xiaomi.
Если не заработает за вечер — берите Tapo.

## Установка на Raspberry Pi 4B

Raspberry Pi OS **64-bit** (Bookworm), 4 ГБ RAM+, лучше USB-SSD вместо microSD, радиатор/кулер.

```bash
sudo apt update && sudo apt install -y python3-venv ffmpeg
git clone <repo> ~/aicamera && cd ~/aicamera        # или скопируйте папку через scp
python3 -m venv .venv && .venv/bin/pip install -r requirements.txt

# YOLO в формате NCNN — на CPU Pi работает в разы быстрее PyTorch
.venv/bin/yolo export model=yolo11n.pt format=ncnn imgsz=320    # → yolo11n_ncnn_model/
#   в config.yaml: detector.model: yolo11n_ncnn_model

# go2rtc (живое видео): скачайте бинарник go2rtc_linux_arm64 с github.com/AlexxIT/go2rtc/releases
#   и запустите с deploy/go2rtc.yaml (или Docker: alexxit/go2rtc)

cp config.example.yaml config.yaml                  # заполнить: roi, chat_ids, live_url
.venv/bin/python tools/roi_picker.py rtsp://127.0.0.1:8554/nursery_sub   # нужен монитор или запустите на Mac
sudo cp deploy/babymon.service /etc/systemd/system/ && sudo systemctl enable --now babymon
journalctl -u babymon -f                            # логи
```

**Доступ вне дома:** поставьте [Tailscale](https://tailscale.com) на Pi и телефон — ссылка
`http://raspberrypi:1984/stream.html?src=nursery` будет открываться откуда угодно, без проброса портов.

## Настройка чувствительности (первая неделя)

Смотрите лог (`journalctl -u babymon -f`), раз в минуту там статистика. Запустите на Mac с `--show`
на записи реальной ночи — видно маску движения и полоску «активности».

| Проблема | Что крутить |
|---|---|
| Будит, когда ребёнок просто ворочается во сне | `activity.active_sec` ↑ (10–15) |
| Пропускает пробуждение | `activity.active_sec` ↓, `motion.pixel_ratio` ↓ |
| Срабатывает от шума ИК-картинки | `motion.var_threshold` ↑ (30–40), `motion.pixel_ratio` ↑ |
| Слишком часто повторяет | `alerts.cooldown_sec` ↑ |

> ⚠️ Это не медицинское устройство: оно не следит за дыханием и не заменяет присмотр за младенцем.

## Структура

| Файл | Что делает |
|---|---|
| `babymon/source.py` | чтение RTSP/файла/веб-камеры, переподключение при обрывах Wi-Fi |
| `babymon/motion.py` | движение в зоне (MOG2), сброс фона при смене день/ночь |
| `babymon/activity.py` | правило «двигается N секунд из окна» |
| `babymon/detector.py`, `policy.py` | YOLO и решение: ребёнок / взрослый рядом / животное |
| `babymon/clip.py` | буфер кадров и клип «8 с до + 7 с после» (H.264) |
| `babymon/telegram.py` | уведомления и команды бота |
| `babymon/app.py` | основной цикл, CLI |
| `tools/` | разметка зоны, генератор тестового видео |
| `deploy/` | конфиг go2rtc, сервис systemd |
