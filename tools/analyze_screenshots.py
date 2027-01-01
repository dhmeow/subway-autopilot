#!/usr/bin/env python3
"""Offline sanity-check port of VisionAnalyzer for public gameplay screenshots.

This is a development tool only; it is not part of the APK and not used at runtime.
Usage: PYTHONPATH=/tmp/pylibs python3 tools/analyze_screenshots.py <image> [<image> ...]
"""
import sys, math, os
import cv2
import numpy as np

WORK_WIDTH = 270
BAND_COUNT = 14
HORIZON_Y = 0.345
PLAYER_Y = 0.82
ROI_TOP = 0.44
ROI_BOTTOM = 0.75
LANE_OFFSET_NEAR = 0.30
LANE_HALF_WIDTH_NEAR = 0.126
LATERAL_FAN = 0.35
PLAYER_HINT = 1
PLAYER_MASK_TOP = 0.62
PLAYER_MASK_HALF = 0.10
PLAYER_MASK_CORE = 0.08
SENS = 1.0


def progress(y):
    return min(1.3, max(0.0, (y - HORIZON_Y) / (PLAYER_Y - HORIZON_Y)))


def lateral(y):
    return min(1.0, progress(y)) ** LATERAL_FAN


def lane_center(lane, y):
    return 0.5 + (lane - 1) * LANE_OFFSET_NEAR * lateral(y)


def lane_half(y):
    return max(0.004, LANE_HALF_WIDTH_NEAR * lateral(y))


def nearest_lane(x, y):
    t = lateral(y)
    if t < 0.06:
        return 1
    u = (x - 0.5) / (LANE_OFFSET_NEAR * t)
    return max(0, min(2, int(round(u)) + 1))


def rect_sum(integ, y0, y1, x0, x1):
    if y1 <= y0 or x1 <= x0:
        return 0
    return int(integ[y1, x1] - integ[y0, x1] - integ[y1, x0] + integ[y0, x0])


def analyze(path, outdir):
    bgr = cv2.imread(path)
    if bgr is None:
        print(path, 'could not read')
        return
    full_h, full_w = bgr.shape[:2]
    w = WORK_WIDTH
    h = max(120, int(round(full_h * w / full_w)))
    img = cv2.resize(bgr, (w, h), interpolation=cv2.INTER_AREA)
    gray = cv2.cvtColor(img, cv2.COLOR_BGR2GRAY)
    hsv = cv2.cvtColor(img, cv2.COLOR_BGR2HSV)
    blurred = cv2.GaussianBlur(gray, (5, 5), 0)
    edges = cv2.Canny(blurred, 55, 140)
    # Ignore the runner's own silhouette: only the core body is masked, not
    # the whole current lane. Above the runner's shoulders the lane stays
    # visible so a hazard can still be tracked toward the player.
    mask_top = int(round(h * PLAYER_MASK_TOP))
    mask_bottom = h
    for r in range(mask_top, mask_bottom):
        yn = (r + 0.5) / h
        cxp = lane_center(PLAYER_HINT, yn) * w
        local_half = lane_half(yn) * w
        full_half = PLAYER_MASK_HALF * w
        mask_half = full_half if yn < 0.62 else max(local_half, min(full_half, abs(cxp - round(cxp - full_half))))
        x0 = max(0, int(round(cxp - mask_half)))
        x1 = min(w, int(round(cxp + mask_half)))
        edges[r, x0:x1] = 0

    binary_edges = (edges > 0).astype(np.uint8) * 255
    sat_mask = ((hsv[:, :, 1] >= 110) & (hsv[:, :, 2] >= 35)).astype(np.uint8) * 255
    edge_integ = cv2.integral(binary_edges)
    sat_integ = cv2.integral(sat_mask)
    mean_gray = float(gray.mean())
    roi_top = int(round(h * ROI_TOP))
    roi_bottom = int(round(h * ROI_BOTTOM))

    lane_left = np.zeros((3, h), dtype=np.int32)
    lane_right = np.zeros((3, h), dtype=np.int32)
    for r in range(roi_top, roi_bottom):
        yn = (r + 0.5) / h
        half = max(1.5, lane_half(yn) * w)
        for lane in range(3):
            center = lane_center(lane, yn) * w
            xl = int(max(0, min(w - 1, math.floor(center - half))))
            xr = int(max(xl + 1, min(w, math.ceil(center + half))))
            lane_left[lane, r] = xl
            lane_right[lane, r] = xr

    row_edge = np.zeros((3, h))
    for r in range(roi_top, roi_bottom):
        for lane in range(3):
            xl, xr = lane_left[lane, r], lane_right[lane, r]
            row_edge[lane, r] = rect_sum(edge_integ, r, r + 1, xl, xr) / (255.0 * (xr - xl))
    row_base = np.full(h, -1.0)
    for r in range(roi_top, roi_bottom):
        row_base[r] = row_edge[:, r].min()

    bands = BAND_COUNT
    band_h = (roi_bottom - roi_top) / bands
    edge = np.zeros((3, bands))
    sat = np.zeros((3, bands))
    for b in range(bands):
        y0 = int(round(roi_top + b * band_h))
        y1 = roi_bottom if b == bands - 1 else int(round(roi_top + (b + 1) * band_h))
        for lane in range(3):
            es = ss = 0.0
            n = 0
            for r in range(y0, y1):
                xl, xr = lane_left[lane, r], lane_right[lane, r]
                es += row_edge[lane, r]
                ss += rect_sum(sat_integ, r, r + 1, xl, xr) / (255.0 * (xr - xl))
                n += 1
            if n:
                edge[lane, b] = es / n
                sat[lane, b] = ss / n

    abs_base = 0.085 / SENS
    margin = 0.030 / SENS
    occupied = np.zeros((3, bands), dtype=bool)
    for b in range(bands):
        row_min = edge[:, b].min()
        for lane in range(3):
            e = edge[lane, b]
            occupied[lane, b] = (e > abs_base) and ((e > row_min + margin) or (e > abs_base * 1.35))

    near_vals = [edge[l, b] for l in range(3) for b in range(bands)
                 if (roi_top + (b + 0.5) * band_h) / h > 0.54]
    near_avg = float(np.mean(near_vals)) if near_vals else 0.0
    valid = not (mean_gray < 12 or mean_gray > 246 or near_avg < 0.020 / (0.7 + 0.3 * SENS))
    print('\n===', os.path.basename(path), f'{full_w}x{full_h}', 'work', f'{w}x{h}', '===')
    print(f'meanGray={mean_gray:.1f} nearEdge={near_avg:.4f} valid={valid}')
    print('cell edge density by band (top=.44 -> bottom=.86):')
    for b in range(bands):
        print(' b%02d y=%.3f  L=%.3f%s  C=%.3f%s  R=%.3f%s' % (
            b, (roi_top + (b + 0.5) * band_h) / h,
            edge[0, b], '*' if occupied[0, b] else ' ',
            edge[1, b], '*' if occupied[1, b] else ' ',
            edge[2, b], '*' if occupied[2, b] else ' '))

    hazards = {}
    mask_top_row = int(round(h * PLAYER_MASK_TOP))
    mask_bottom_row = h
    for lane in range(3):
        b = 0
        while b < bands:
            if not occupied[lane, b]:
                b += 1
                continue
            last = b
            j = b + 1
            while j < bands:
                if occupied[lane, j]:
                    last = j
                    j += 1
                    continue
                if j + 1 < bands and occupied[lane, j + 1]:
                    j += 2
                    continue
                break
            span = last - b + 1
            if span < 2:
                b = last + 1
                continue
            bottom_row = max(roi_top, min(roi_bottom - 1, int(round(roi_top + (last + 1) * band_h)) - 1))
            y_bottom = (bottom_row + 1) / h
            fallback_top = max(roi_top, min(bottom_row, int(round(roi_top + b * band_h))))
            all_busy = sum(1 for k in range(b, last + 1) if occupied[:, k].all()) * 2 >= span
            max_gap = max(3, int(round(h * 0.008)))
            top_row = -1
            gap = 0
            r = bottom_row
            while r >= roi_top:
                base = row_base[r]
                e = row_edge[lane, r]
                if base < 0:
                    is_obj = False
                elif all_busy:
                    is_obj = e > max(0.18, base + 0.035)
                else:
                    is_obj = e > base + 0.085 / SENS
                if is_obj:
                    top_row = r
                    gap = 0
                else:
                    gap += 1
                    if gap > max_gap:
                        break
                r -= 1
            eff_top = top_row if top_row >= 0 else fallback_top
            hpx = max(1, bottom_row - eff_top + 1)
            lane_w_px = max(4.0, 2 * lane_half(y_bottom) * w)
            rel = hpx / lane_w_px
            third = max(1, hpx // 3)
            top_end = min(bottom_row + 1, eff_top + third)
            bot_start = max(eff_top, bottom_row - third + 1)
            top_vals = [max(0.0, row_edge[lane, rr] - row_base[rr]) for rr in range(eff_top, top_end) if row_base[rr] >= 0]
            bot_vals = [max(0.0, row_edge[lane, rr] - row_base[rr]) for rr in range(bot_start, bottom_row + 1) if row_base[rr] >= 0]
            top_avg = float(np.mean(top_vals)) if top_vals else 0.0
            bot_avg = float(np.mean(bot_vals)) if bot_vals else 0.0
            elevated = hpx >= 7 and (bot_avg < top_avg * 0.62 or (bot_avg < 0.045 and top_avg > 0.08))
            if rel >= 0.68:
                typ = 'TRAIN'
            elif elevated and rel >= 0.28:
                typ = 'HIGH_BARRIER'
            elif rel >= 0.50:
                typ = 'UNKNOWN'
            else:
                typ = 'LOW_BARRIER'
            bottom_clamped = eff_top >= mask_top_row and eff_top <= mask_bottom_row
            cand = dict(type=typ, y_bottom=y_bottom, y_top=eff_top / h, rel=rel, span=span,
                        top_row=eff_top, bottom_row=bottom_row, top_avg=top_avg, bot_avg=bot_avg,
                        all_busy=all_busy, elevated=elevated, bottom_clamped=bottom_clamped)
            if lane not in hazards or y_bottom > hazards[lane]['y_bottom']:
                hazards[lane] = cand
            print(f' lane {lane}: bands {b}-{last} span={span} bottomY={y_bottom:.3f} '
                  f'topY={eff_top/h:.3f} relH={rel:.2f} topEx={top_avg:.3f} botEx={bot_avg:.3f} '
                  f'elev={elevated} allBusy={all_busy} clamped={bottom_clamped} -> {typ}')
            b = last + 1

    # Gold coin blobs. Coin lines merge into elongated components, so accept
    # both round singles and vertical-ish gold runs; reject huge orange objects.
    gold = cv2.inRange(hsv, np.array([8, 90, 120]), np.array([38, 255, 255]))
    gold = cv2.morphologyEx(gold, cv2.MORPH_CLOSE, np.ones((3, 3), np.uint8))
    contours, _ = cv2.findContours(gold, cv2.RETR_EXTERNAL, cv2.CHAIN_APPROX_SIMPLE)
    coin_blobs = []
    for c in contours:
        area = cv2.contourArea(c)
        if area < 4.5 or area > 2500:
            continue
        x, y, bw, bh = cv2.boundingRect(c)
        if bw <= 1 or bh <= 1:
            continue
        aspect = bw / bh
        extent = area / (bw * bh)
        per = cv2.arcLength(c, True)
        circ = (4 * math.pi * area / (per * per)) if per > 0 else 0
        if extent < 0.30:
            continue
        round_ok = 0.40 <= aspect <= 2.5 and circ >= 0.25
        line_ok = bh >= 1.25 * bw and bw <= 0.45 * w
        if not (round_ok or line_ok):
            continue
        cx, cy = (x + bw / 2) / w, (y + bh / 2) / h
        if cy < ROI_TOP + 0.005 or cy > 0.86:
            continue
        t = progress(cy)
        if t < 0.08:
            continue
        lane = nearest_lane(cx, cy)
        expect = max(55.0, 110.0 * t)
        est_count = max(1, min(8, int(round(area / expect))))
        coin_blobs.append((lane, cx, cy, bh / h, area, est_count))
    by_lane = {0: [], 1: [], 2: []}
    for cb in coin_blobs:
        by_lane[cb[0]].append(cb)
    clusters = {}
    total_coins = 0
    for lane, blobs in by_lane.items():
        blobs.sort(key=lambda b: b[2])
        i = 0
        while i < len(blobs):
            members = [blobs[i]]
            ly, lx = blobs[i][2], blobs[i][1]
            i += 1
            while i < len(blobs):
                nb = blobs[i]
                if nb[2] - ly > 0.07 or abs(nb[1] - lx) > 0.18:
                    break
                members.append(nb); ly, lx = nb[2], nb[1]; i += 1
            if len(members) < 2 and max(m[4] for m in members) < 16:
                continue
            bottom = min(0.88, max(m[2] + m[3] / 2 for m in members))
            count = sum(m[5] for m in members)
            total_coins += count
            if lane not in clusters or bottom > clusters[lane][0]:
                clusters[lane] = (bottom, count)
    print('coin blobs', len(coin_blobs), 'total est', total_coins,
          'nearest per lane', {k: (round(v[0], 3), v[1]) for k, v in clusters.items()})

    # colour blobs for powerups
    col = cv2.inRange(hsv, np.array([0, 105, 120]), np.array([179, 255, 255]))
    col = cv2.morphologyEx(col, cv2.MORPH_OPEN, np.ones((3, 3), np.uint8))
    col = cv2.morphologyEx(col, cv2.MORPH_CLOSE, np.ones((3, 3), np.uint8))
    cc, _ = cv2.findContours(col, cv2.RETR_EXTERNAL, cv2.CHAIN_APPROX_SIMPLE)
    pups = []
    for c in cc:
        area = cv2.contourArea(c)
        if area < 130 or area > 1600:
            continue
        x, y, bw, bh = cv2.boundingRect(c)
        if bw <= 2 or bh <= 2:
            continue
        aspect = bw / bh
        if aspect < 0.62 or aspect > 1.62:
            continue
        if area / (bw * bh) < 0.48:
            continue
        per = cv2.arcLength(c, True)
        if per <= 0:
            continue
        circ = 4 * math.pi * area / (per * per)
        if circ < 0.58:
            continue
        cx, cy = (x + bw / 2) / w, (y + bh / 2) / h
        if cy < ROI_TOP + 0.015 or cy > 0.78:
            continue
        t = progress(cy)
        if t < 0.08:
            continue
        lane = nearest_lane(cx, cy)
        local_w = 2 * lane_half(cy) * w
        wr = bw / local_w
        if wr < 0.20 or wr > 0.80:
            continue
        if any(abs(cb[1] - cx) < 0.035 and abs(cb[2] - cy) < 0.035 for cb in coin_blobs):
            continue
        pups.append((lane, cx, cy, area, wr))
    print('powerups candidates', len(pups), [(p[0], round(p[1], 2), round(p[2], 2), round(p[3]), round(p[4], 2)) for p in pups[:10]])

    # Player hint
    y0p, y1p = int(round(h * 0.675)), int(round(h * 0.835))
    ref_y = 0.765
    t = progress(ref_y)
    halfp = max(3.0, lane_half(ref_y) * w * 0.62)
    scores = []
    for lane in range(3):
        center = lane_center(lane, ref_y) * w
        xl = int(max(0, min(w - 1, round(center - halfp))))
        xr = int(max(xl + 1, min(w, round(center + halfp))))
        area = (y1p - y0p) * (xr - xl)
        em = rect_sum(edge_integ, y0p, y1p, xl, xr) / (255.0 * area)
        sm = rect_sum(sat_integ, y0p, y1p, xl, xr) / (255.0 * area)
        scores.append(em + 0.30 * sm)
    order = sorted(range(3), key=lambda i: -scores[i])
    diff = scores[order[0]] - scores[order[1]]
    conf = min(1.0, max(0.0, (diff / scores[order[0]]) * 1.8)) if scores[order[0]] > 0 else 0
    visual = order[0] if scores[order[0]] >= 0.065 and diff >= 0.010 else None
    print('player scores', [round(s, 3) for s in scores], 'visual lane', visual, 'conf', round(conf, 2))

    # Annotated image for visual review
    out = cv2.resize(bgr, (540, int(round(540 * full_h / full_w))), interpolation=cv2.INTER_AREA)
    oh, ow = out.shape[:2]
    for lane in range(3):
        left_pts, right_pts = [], []
        for r in range(roi_top, roi_bottom, 4):
            yf = r / h * oh
            left_pts.append((lane_left[lane, r] / w * ow, yf))
            right_pts.append((lane_right[lane, r] / w * ow, yf))
        poly = left_pts + right_pts[::-1]
        cv2.polylines(out, [np.array(poly, dtype=np.int32)], True, (255, 255, 0), 1)
    colors = {'TRAIN': (0, 0, 255), 'LOW_BARRIER': (0, 255, 255), 'HIGH_BARRIER': (255, 0, 255), 'UNKNOWN': (0, 128, 255)}
    for lane, hz in hazards.items():
        x0 = int((lane_center(lane, hz['y_bottom']) - lane_half(hz['y_bottom'])) * ow)
        x1 = int((lane_center(lane, hz['y_bottom']) + lane_half(hz['y_bottom'])) * ow)
        y0 = int(hz['y_top'] * oh)
        y1 = int(hz['y_bottom'] * oh)
        cv2.rectangle(out, (x0, y0), (x1, y1), colors.get(hz['type'], (0, 0, 255)), 2)
        cv2.putText(out, hz['type'], (max(2, x0), max(14, y0 - 4)), cv2.FONT_HERSHEY_SIMPLEX, 0.45, colors.get(hz['type'], (0, 0, 255)), 1)
    for lane, (bottom, n) in clusters.items():
        cx = int(lane_center(lane, bottom) * ow)
        cy = int(bottom * oh)
        cv2.circle(out, (cx, cy), 6, (0, 255, 0), 2)
    for p in pups:
        cv2.circle(out, (int(p[1] * ow), int(p[2] * oh)), 9, (255, 0, 255), 2)
    # player window rects
    for lane in range(3):
        center = lane_center(lane, ref_y)
        xl = int((center - lane_half(ref_y) * 0.62) * ow)
        xr = int((center + lane_half(ref_y) * 0.62) * ow)
        cv2.rectangle(out, (xl, int(0.675 * oh)), (xr, int(0.835 * oh)), (255, 255, 255), 1)
    outpath = os.path.join(outdir, 'annot_' + os.path.splitext(os.path.basename(path))[0] + '.jpg')
    cv2.imwrite(outpath, out, [int(cv2.IMWRITE_JPEG_QUALITY), 88])
    print('annotated ->', outpath)


if __name__ == '__main__':
    os.makedirs('/tmp/shots/out', exist_ok=True)
    for p in sys.argv[1:]:
        analyze(p, '/tmp/shots/out')
