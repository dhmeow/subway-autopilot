#!/usr/bin/env python3
"""Offline sanity-check port of VisionAnalyzer for gameplay frames.

Development tool only; it is not part of the APK and not used at runtime.
Mirrors the Kotlin constants and logic in Playfield.kt / VisionAnalyzer.kt.

Usage: python3 tools/analyze_screenshots.py [--hint N] <image> [<image> ...]
  --hint N   lane the runner is in (0 left, 1 centre, 2 right); default 1
"""
import sys, math, os
import cv2
import numpy as np

# --- Playfield.kt -----------------------------------------------------------
HORIZON_X = 0.446
HORIZON_Y = 0.236
PLAYER_Y = 0.80
ROI_TOP = 0.31
ROI_BOTTOM = 0.82
COLLISION_Y = 0.70
CENTRE_SLOPE = 0.099
LANE_SPREAD_SLOPE = 1.268
PLAYER_MASK_TOP = 0.56
PLAYER_MASK_HALF = 0.13
PLAYER_BODY_TOP = 0.63
PLAYER_BODY_HALF = 0.30
TRACK_HALF_SLOPE = 0.29

# --- VisionAnalyzer.kt ------------------------------------------------------
WORK_WIDTH = 270
HUD_TOP = 0.16
HUD_LEFT_COL = 0.24
HUD_LEFT_TOP = 0.60
HUD_RIGHT_COL = 0.84
HUD_RIGHT_BOTTOM = 0.50
CELL_PAD = 1.35
MIN_BLOB_WIDTH = 0.03
MIN_BLOB_AREA = 0.001
MIN_BLOB_HEIGHT = 5
SENS = 1.0
RATE = 3.2


def depth(y):
    return 1.0 / max(0.02, y - HORIZON_Y)


def tti(y):
    return max(0.0, (depth(y) - depth(COLLISION_Y)) / RATE)


def lane_half(y):
    return max(0.015, 0.5 * LANE_SPREAD_SLOPE * (y - HORIZON_Y))


def lane_center(lane, y, hint):
    k = lane - hint
    return HORIZON_X + (CENTRE_SLOPE + LANE_SPREAD_SLOPE * k) * (y - HORIZON_Y)


def track_half(y):
    return TRACK_HALF_SLOPE * max(0.0, y - HORIZON_Y)


def nearest_lane_to(x, y, hint):
    return min(range(3), key=lambda lane: abs(x - lane_center(lane, y, hint)))


def analyze(path, outdir, hint=1):
    bgr = cv2.imread(path)
    if bgr is None:
        print(path, 'could not read')
        return None
    full_h, full_w = bgr.shape[:2]
    w = WORK_WIDTH
    h = max(120, int(round(full_h * w / full_w)))
    img = cv2.resize(bgr, (w, h), interpolation=cv2.INTER_AREA)
    gray = cv2.cvtColor(img, cv2.COLOR_BGR2GRAY)
    hsv = cv2.cvtColor(img, cv2.COLOR_BGR2HSV).astype(np.int32)
    Hh, S, V = hsv[:, :, 0], hsv[:, :, 1], hsv[:, :, 2]
    blurred = cv2.GaussianBlur(gray, (5, 5), 0)
    edges = (cv2.Canny(blurred, 55, 140) > 0).astype(np.uint8) * 255

    # Ground classes: pixels that are NOT an obstacle.
    ground = ((Hh >= 104) & (Hh <= 152) & (S >= 25) & (S <= 190) & (V >= 140)) \
        | ((V >= 205) & (S <= 70)) \
        | ((Hh >= 150) & (Hh <= 172) & (S >= 40) & (S <= 140) & (V >= 140)) \
        | (((Hh >= 173) | (Hh <= 6)) & (S >= 40) & (S <= 150) & (V >= 140)) \
        | ((Hh >= 100) & (Hh <= 122) & (S >= 50) & (S <= 205) & (V >= 105) & (V <= 200)) \
        | ((Hh >= 112) & (Hh <= 145) & (S >= 55) & (S <= 160) & (V >= 90) & (V < 140))
    warm = cv2.inRange(hsv.astype(np.uint8), np.array([8, 60, 90]), np.array([48, 255, 255]))
    warm_d = cv2.dilate(warm, np.ones((5, 5), np.uint8))
    cyan = cv2.inRange(hsv.astype(np.uint8), np.array([90, 150, 175]), np.array([118, 255, 255]))
    cyan_d = cv2.dilate(cyan, np.ones((3, 3), np.uint8))
    ground = ground | (warm_d > 0) | (cyan_d > 0)
    obstacle = (~ground).astype(np.uint8) * 255

    roi_top = int(round(h * ROI_TOP))
    roi_bottom = int(round(h * ROI_BOTTOM))
    roi_h = roi_bottom - roi_top
    valid = np.full((roi_h, w), 255, np.uint8)

    def zero_rect(mat, x0, y0, x1, y1):
        x0 = min(max(x0, 0), mat.shape[1]); x1 = min(max(x1, 0), mat.shape[1])
        y0 = min(max(y0, 0), mat.shape[0]); y1 = min(max(y1, 0), mat.shape[0])
        if x1 > x0 and y1 > y0:
            mat[y0:y1, x0:x1] = 0

    # Top HUD bar, left mission column, right score cards.
    zero_rect(valid, 0, 0, w, int(round(h * HUD_TOP)) - roi_top)
    zero_rect(valid, 0, int(round(h * HUD_LEFT_TOP)) - roi_top, int(round(w * HUD_LEFT_COL)), roi_h)
    zero_rect(valid, int(round(w * HUD_RIGHT_COL)), 0, w, int(round(h * HUD_RIGHT_BOTTOM)) - roi_top)
    # Runner's own body: hide the strip below the head in the runner's lane.
    px = lane_center(hint, PLAYER_Y, hint) * w
    strip = PLAYER_MASK_HALF * w
    mask_top_row = int(round(h * PLAYER_MASK_TOP))
    zero_rect(valid, int(math.floor(px - strip)), mask_top_row - roi_top, int(math.ceil(px + strip)), roi_h)
    # Wide coat / Santa outfit / pet below the head line.
    body_strip = PLAYER_BODY_HALF * w
    zero_rect(valid, int(math.floor(px - body_strip)), int(round(h * PLAYER_BODY_TOP)) - roi_top,
              int(math.ceil(px + body_strip)), roi_h)
    valid_pixels = int((valid > 0).sum())

    obst_roi = obstacle[roi_top:roi_bottom].copy()
    obst_roi[valid == 0] = 0
    edges_roi = edges[roi_top:roi_bottom].copy()
    warm_roi = warm[roi_top:roi_bottom]
    edges_roi[(valid == 0) | (warm_roi > 0)] = 0

    mean_gray = float(gray.mean())
    obst_count = int((obst_roi > 0).sum())
    roi_frac = obst_count / valid_pixels if valid_pixels > 0 else 0.0
    valid_scene = not (mean_gray < 20 or mean_gray > 246 or valid_pixels < 0.20 * roi_h * w
                       or roi_frac < 0.002 or roi_frac > 0.75)
    print('\n===', os.path.basename(path), f'{full_w}x{full_h}', 'work', f'{w}x{h}', 'hint', hint, '===')
    print(f'meanGray={mean_gray:.1f} roiObstacleFrac={roi_frac:.3f} valid={valid_scene}')

    num, lab, stats, cent = cv2.connectedComponentsWithStats((obst_roi > 0).astype(np.uint8), 8)
    min_width = max(4, int(round(w * MIN_BLOB_WIDTH)))
    min_area = max(12, int(round(w * roi_h * MIN_BLOB_AREA)))
    blobs = []
    for i in range(1, num):
        left, top, bw, bh, area = [int(v) for v in stats[i]]
        if bw < min_width or bh < MIN_BLOB_HEIGHT or area < min_area:
            continue
        blobs.append([left, top, bw, bh, area])
    # Merge pieces of the same object (lanterns, coins in front of a train).
    gap_limit = max(2, int(round(0.05 * roi_h)))
    changed = True
    while changed:
        changed = False
        for a in range(len(blobs)):
            for b in range(a + 1, len(blobs)):
                A, B = blobs[a], blobs[b]
                ov = min(A[0] + A[2], B[0] + B[2]) - max(A[0], B[0])
                if ov <= 0:
                    continue
                narrower = min(A[2], B[2])
                gap = max(A[1], B[1]) - min(A[1] + A[3], B[1] + B[3])
                if ov >= 0.5 * narrower and gap <= gap_limit:
                    nl = min(A[0], B[0]); nr = max(A[0] + A[2], B[0] + B[2])
                    nt = min(A[1], B[1]); nb = max(A[1] + A[3], B[1] + B[3])
                    blobs[a] = [nl, nt, nr - nl, nb - nt, A[4] + B[4]]
                    del blobs[b]
                    changed = True
                    break
            if changed:
                break
    hazards = {}
    for left, top, bw, bh, area in blobs:
        bottom = top + bh - 1
        y_bottom = (roi_top + bottom + 1) / h
        y_top = (roi_top + top) / h
        # Base band: lowest quarter of the blob (min 4 rows). Lane membership
        # uses the pixel count per lane cell, not the bounding box, because a
        # tall object can bleed sidewards at its base.
        band_h = max(4, bh // 4)
        base = obst_roi[max(0, bottom - band_h + 1):bottom + 1, left:left + bw] > 0
        cols = np.arange(left, left + bw)
        col_counts = base.sum(axis=0).astype(float)
        total = float(col_counts.sum())
        if total <= 0:
            continue
        xc = float((cols * col_counts).sum() / total) / w
        half = lane_half(y_bottom)
        fracs = {}
        for c in range(3):
            cxn = lane_center(c, y_bottom, hint)
            inside = (cols >= (cxn - half) * w) & (cols <= (cxn + half) * w)
            fracs[c] = float(col_counts[inside].sum()) / total
        # Scenery filter: the base must sit on one of the three tracks, not on
        # the buildings or snow banks beside them.
        tol = track_half(y_bottom) * CELL_PAD + 0.01
        if not any(abs(xc - lane_center(c, y_bottom, hint)) <= tol for c in range(3)):
            continue
        lanes = [c for c in range(3) if fracs[c] >= 0.6]
        if not lanes:
            best = max(range(3), key=lambda c: fracs[c])
            lanes = [best]
            for c in range(3):
                if c != best and fracs[c] >= 0.3:
                    lanes.append(c)
        lane_w = max(4.0, 2 * lane_half(y_bottom) * w)
        rel = bh / lane_w
        reaches_top = top <= 1
        third = max(1, bh // 3)
        def ed(r0, r1):
            if r1 <= r0:
                return 0.0
            return float((edges_roi[r0:r1, left:left + bw] > 0).mean())
        top_avg = ed(top, min(bottom + 1, top + third))
        bot_avg = ed(max(top, bottom - third + 1), bottom + 1)
        elevated = bh >= 7 and (bot_avg < top_avg * 0.62 or (bot_avg < 0.045 and top_avg > 0.08))
        scaled = rel * SENS
        if reaches_top or scaled >= 0.68:
            typ = 'TRAIN'
        elif elevated and scaled >= 0.28:
            typ = 'HIGH_BARRIER'
        elif scaled >= 0.50:
            typ = 'UNKNOWN'
        else:
            typ = 'LOW_BARRIER'
        clamped = (roi_top + bottom) >= mask_top_row - 2
        cand = dict(type=typ, y_bottom=y_bottom, y_top=y_top, rel=rel, bw=bw, bh=bh, area=area,
                    x0=left / w, x1=(left + bw) / w, clamped=clamped,
                    elevated=elevated, reaches_top=reaches_top,
                    tti=tti(PLAYER_MASK_TOP if clamped else y_bottom))
        print(f' blob x=[{cand["x0"]:.2f},{cand["x1"]:.2f}] baseXc={xc:.2f} y=[{y_top:.3f},{y_bottom:.3f}] area={area} '
              f'relH={rel:.2f} topEx={top_avg:.3f} botEx={bot_avg:.3f} elev={elevated} clamped={clamped} '
              f'tti={cand["tti"]:.2f} -> lanes {lanes} {typ}')
        for lane in lanes:
            if lane not in hazards or y_bottom > hazards[lane]['y_bottom']:
                hazards[lane] = cand
    print('hazards:', {k: (v['type'], round(v['y_bottom'], 3), round(v['tti'], 2)) for k, v in hazards.items()})

    out = cv2.resize(bgr, (540, int(round(540 * full_h / full_w))), interpolation=cv2.INTER_AREA)
    oh, ow = out.shape[:2]
    colors = {'TRAIN': (0, 0, 255), 'LOW_BARRIER': (0, 255, 255), 'HIGH_BARRIER': (255, 0, 255), 'UNKNOWN': (0, 128, 255)}
    for lane, hz in hazards.items():
        x0 = int(hz['x0'] * ow)
        x1 = int(hz['x1'] * ow)
        y0 = int(hz['y_top'] * oh)
        y1 = int(hz['y_bottom'] * oh)
        cv2.rectangle(out, (x0, y0), (x1, y1), colors.get(hz['type'], (0, 0, 255)), 2)
        cv2.putText(out, hz['type'], (max(2, x0), max(14, y0 - 4)), cv2.FONT_HERSHEY_SIMPLEX, 0.45, colors.get(hz['type'], (0, 0, 255)), 1)
    # lane cells for visual review
    for lane in range(3):
        for side in (-1, 1):
            pts = [(int((lane_center(lane, y, hint) + side * lane_half(y)) * ow), int(y * oh))
                   for y in np.linspace(ROI_TOP, ROI_BOTTOM, 8)]
            cv2.polylines(out, [np.array(pts, dtype=np.int32)], False, (255, 255, 0), 1)
    outpath = os.path.join(outdir, 'annot_' + os.path.splitext(os.path.basename(path))[0] + '.jpg')
    cv2.imwrite(outpath, out, [int(cv2.IMWRITE_JPEG_QUALITY), 88])
    print('annotated ->', outpath)
    return valid_scene, hazards


if __name__ == '__main__':
    args = list(sys.argv[1:])
    hint = 1
    if '--hint' in args:
        i = args.index('--hint')
        hint = int(args[i + 1])
        del args[i:i + 2]
    os.makedirs('/tmp/shots/out', exist_ok=True)
    for p in args:
        analyze(p, '/tmp/shots/out', hint=hint)
