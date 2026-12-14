import numpy as np

from babymon.activity import ActivityTracker
from babymon.attribution import MotionAttributor, SceneObjects, split_detections
from babymon.motion import MotionDetector, normalize_polygons, zones_mask
from babymon.policy import Detection, Evidence

FPS = 10


def feed(tracker, start, seconds, ratio):
    awake = False
    for i in range(int(seconds * FPS)):
        awake = tracker.update(start + i / FPS, ratio) or awake
    return awake


# ---------- активность ----------
def test_short_twitch_does_not_wake():
    t = ActivityTracker(window_sec=30, active_sec=8, pixel_ratio=0.01)
    feed(t, 0, 20, 0.0)
    assert not feed(t, 20, 2, 0.05)
    assert not feed(t, 22, 10, 0.0)


def test_sustained_motion_wakes():
    t = ActivityTracker(window_sec=30, active_sec=8, pixel_ratio=0.01)
    feed(t, 0, 5, 0.0)
    assert feed(t, 5, 9, 0.05)


def test_scattered_twitches_expire_from_window():
    t = ActivityTracker(window_sec=30, active_sec=8, pixel_ratio=0.01)
    ts = 0.0
    for _ in range(10):  # 2 с движения каждые 40 с — окно никогда не набирает 8 с
        assert not feed(t, ts, 2, 0.05)
        assert not feed(t, ts + 2, 38, 0.0)
        ts += 40


def test_frame_gaps_are_capped():
    t = ActivityTracker(window_sec=30, active_sec=8, pixel_ratio=0.01, max_gap=1.0)
    t.update(0, 0.05)
    assert not t.update(20, 0.05)  # пропуск 20 с засчитывается максимум как 1 с


# ---------- зоны ----------
def test_normalize_polygons():
    one = [[0, 0], [1, 0], [1, 1]]
    assert normalize_polygons(one) == [one]
    assert normalize_polygons([one, one]) == [one, one]
    assert normalize_polygons([]) == []


def test_zones_mask_empty_is_full_or_empty():
    assert zones_mask((10, 10), []).min() == 255
    assert zones_mask((10, 10), [], empty_is_full=False).max() == 0


# ---------- кто есть кто ----------
H, W = 360, 640
MAT = [[0.3, 0.5], [0.9, 0.5], [0.9, 0.95], [0.3, 0.95]]  # зона малыша — нижняя правая часть


def test_split_detections():
    zones = zones_mask((H, W), MAT)
    dets = [
        Detection("person", 0.8, (50, 20, 150, 300)),    # высокий — взрослый
        Detection("person", 0.5, (300, 250, 400, 300)),  # маленький и в зоне — малыш
        Detection("person", 0.5, (20, 20, 60, 60)),      # маленький, но вне зоны — взрослый вдалеке
        Detection("cat", 0.7, (400, 100, 450, 150)),
    ]
    o = split_detections(dets, (H, W), zones, ["cat"], adult_min_height=0.22)
    assert len(o.adults) == 2 and len(o.babies) == 1 and len(o.animals) == 1


def test_split_detections_without_zones_all_people_are_adults():
    zones = zones_mask((H, W), [])  # весь кадр
    seated = Detection("person", 0.6, (150, 40, 230, 110))  # сидящий взрослый — рамка невысокая
    o = split_detections([seated], (H, W), zones, ["cat"], adult_min_height=0.22)
    assert len(o.adults) == 1 and not o.babies


def _fg_with_blobs(*rects):
    fg = np.zeros((H, W), np.uint8)
    for x1, y1, x2, y2 in rects:
        fg[y1:y2, x1:x2] = 255
    return fg


def test_attribution_excludes_adult_blob_keeps_baby_blob():
    at = MotionAttributor(zones=[], min_blob_px=10, margin=0.0, hold_sec=3)
    adult = Detection("person", 0.9, (100, 50, 200, 300))
    at.update(0.0, SceneObjects(adults=[adult]), (H, W))
    # пятно взрослого выходит за его рамку (тень) — всё равно исключается целиком
    fg = _fg_with_blobs((150, 100, 260, 200), (400, 260, 440, 290))
    a = at.attribute(0.5, fg)
    assert a.blobs_excluded == 1 and a.blobs_baby == 1
    assert abs(a.baby_ratio - 40 * 30 / (H * W)) < 1e-9


def test_attribution_exclusion_expires():
    at = MotionAttributor(zones=[], min_blob_px=10, margin=0.0, hold_sec=2)
    at.update(0.0, SceneObjects(animals=[Detection("cat", 0.8, (0, 0, 100, 100))]), (H, W))
    fg = _fg_with_blobs((10, 10, 50, 50))
    assert at.attribute(1.0, fg).baby_ratio == 0          # кошка ещё «помнится»
    assert at.attribute(5.0, fg).baby_ratio > 0           # через hold_sec рамка забыта


def test_attribution_respects_zones_and_ignore():
    at = MotionAttributor(zones=[MAT], ignore=[[[0.0, 0.0], [0.4, 0.0], [0.4, 0.06], [0.0, 0.06]]], min_blob_px=10)
    fg = _fg_with_blobs((10, 2, 200, 15),        # метка времени — в игнор-зоне
                        (20, 100, 80, 160),      # вне зоны малыша
                        (300, 250, 340, 280))    # в зоне малыша
    a = at.attribute(0.0, fg)
    assert a.blobs_baby == 1 and a.blobs_excluded == 0


def test_attribution_drops_noise():
    at = MotionAttributor(zones=[], min_blob_px=30)
    assert at.attribute(0.0, _fg_with_blobs((10, 10, 14, 14))).baby_ratio == 0  # 16 px < 30


# ---------- решение ----------
def test_evidence_default_alerts():
    ev = Evidence(30)
    ev.add(1, baby=False, adult=True)
    assert ev.decide(2)[0] is True  # взрослый в комнате не мешает (его движение уже исключено)


def test_evidence_optional_adult_suppression():
    ev = Evidence(30)
    ev.add(10, baby=False, adult=True)
    assert ev.decide(20, suppress_if_adult_sec=60) == (False, "в комнате взрослый")
    assert ev.decide(100, suppress_if_adult_sec=60)[0] is True


def test_evidence_baby_confirmed():
    ev = Evidence(30)
    ev.add(1, baby=True, adult=False)
    assert "виден" in ev.decide(2)[1]


# ---------- детектор движения ----------
def test_motion_global_change_resets_background():
    md = MotionDetector(proc_width=160, warmup_sec=0.5)
    rng = np.random.default_rng(0)
    dark = lambda: np.clip(60 + rng.normal(0, 3, (90, 160)), 0, 255).astype(np.uint8)
    for i in range(30):
        md.process(i / FPS, dark())
    r = md.process(3.0, np.full((90, 160), 200, np.uint8))  # «включили свет»
    assert r.reset and not r.fg.any()
    assert md.resets == 1


def test_attribution_big_blob_is_not_baby():
    at = MotionAttributor(zones=[], min_blob_px=10, max_blob_ratio=0.03)
    a = at.attribute(0.0, _fg_with_blobs((200, 100, 300, 200)))  # 10000 px ≈ 4.3% кадра
    assert a.baby_ratio == 0 and a.blobs_excluded == 1


def test_attribution_large_blob_at_edge_is_not_baby():
    at = MotionAttributor(zones=[], min_blob_px=10, edge_blob_ratio=0.01, max_blob_ratio=0.5)
    assert at.attribute(0.0, _fg_with_blobs((0, 100, 40, 200))).baby_ratio == 0      # 4000 px у края
    assert at.attribute(0.0, _fg_with_blobs((0, 100, 10, 120))).baby_ratio > 0       # 200 px у края — мелочь


def test_attribution_disturbance_blocks_baby_for_a_while():
    at = MotionAttributor(zones=[], min_blob_px=10, disturb_ratio=0.10, disturb_hold_sec=2.0, max_blob_ratio=1.0)
    small = _fg_with_blobs((300, 250, 340, 280))
    big = _fg_with_blobs((0, 0, 640, 100), (300, 250, 340, 280))  # >10% кадра движется
    assert at.attribute(0.0, big).baby_ratio == 0
    assert at.attribute(1.0, small).baby_ratio == 0   # ещё «возмущено»
    assert at.attribute(3.0, small).baby_ratio > 0    # успокоилось


def test_attribution_whole_blob_judged_even_if_partly_outside_zone():
    # взрослый у края коврика: его рамка вне зоны, но пятно заходит в зону — исключаем целиком
    at = MotionAttributor(zones=[MAT], min_blob_px=10, margin=0.0, max_blob_ratio=1.0, edge_blob_ratio=1.0)
    at.update(0.0, SceneObjects(adults=[Detection("person", 0.9, (150, 60, 200, 150))]), (H, W))
    a = at.attribute(0.5, _fg_with_blobs((160, 100, 230, 200)))
    assert a.baby_ratio == 0 and a.excluded_ratio > 0


def test_attribution_fragments_next_to_foreign_blob_are_excluded():
    at = MotionAttributor(zones=[], min_blob_px=10, edge_blob_ratio=0.01, max_blob_ratio=1.0, disturb_ratio=1.0)
    legs = (0, 100, 60, 360)            # ноги у камеры — крупное пятно у края
    fragment = (65, 200, 80, 215)       # обрывок в 5 px от ног
    far = (400, 260, 430, 280)          # настоящее движение малыша далеко
    a = at.attribute(0.0, _fg_with_blobs(legs, fragment, far))
    assert a.blobs_baby == 1 and abs(a.baby_ratio - 30 * 20 / (H * W)) < 1e-9
