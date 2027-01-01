package com.subwayautopilot.vision

import android.graphics.Bitmap
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfPoint
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Point
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Offline, heuristic computer vision for Subway Surfers.
 *
 * Everything runs on the phone with OpenCV. There is no model download and no
 * network call.
 *
 * Pipeline for one frame:
 *  1. Downscale to 270 px wide, blur, then find edges (Canny).
 *  2. Erase the runner's own silhouette from the edge map near the bottom,
 *     so arms/feet cannot read as a hazard.
 *  3. Sample edge density inside perspective lane trapezoids (0.44-0.75)
 *     in 14 depth bands. Lanes fan out quickly, as in real gameplay frames.
 *  4. A cell is occupied when its edge density is clearly above both an
 *     absolute floor and the clearest lane at the same depth. Rail lines are
 *     present in every lane, so comparing lanes removes most of the track
 *     texture while trains, barriers and ramps stand out.
 *  5. Vertical groups of at least two occupied bands become hazard
 *     candidates. The pixel height of the candidate relative to the local
 *     lane width, plus whether it is grounded, decides: low barrier (jump),
 *     overhead barrier (slide) or train (change lane).
 *  6. Gold blobs (single coins or merged coin lines) become coin targets.
 *     Larger round saturated blobs become power-up targets. The player's
 *     lane hint comes from the densest lower-lane window.
 *
 * The thresholds are tuned for a typical portrait Subway Surfers layout.
 * They are heuristics, not a trained detector. The sensitivity setting scales
 * the edge thresholds; see README for known limits.
 */
class VisionAnalyzer {

    /** 1.0 is the default. Higher values flag obstacles more easily. */
    @Volatile
    var sensitivity: Float = 1.0f

    private data class CoinBlob(
        val lane: Int,
        val x: Float,
        val y: Float,
        val heightNorm: Float,
        val area: Float,
        val count: Int
    )

    private data class TargetResult(
        val coins: Map<Int, LaneTarget>,
        val powerUps: Map<Int, LaneTarget>,
        val coinCount: Int,
        val powerUpCount: Int
    )

    private var workW = 0
    private var workH = 0
    private var roiTop = 0
    private var roiBottom = 0
    private var laneLeft = Array(Playfield.LANE_COUNT) { IntArray(0) }
    private var laneRight = Array(Playfield.LANE_COUNT) { IntArray(0) }

    private val rgba = Mat()
    private val rgbFull = Mat()
    private val work = Mat()
    private val hsv = Mat()
    private val gray = Mat()
    private val blurred = Mat()
    private val edges = Mat()
    private val satMask = Mat()
    private val edgeIntegral = Mat()
    private val satIntegral = Mat()
    private val goldMask = Mat()
    private val colorMask = Mat()
    private val hierarchy = Mat()
    private val morphKernel: Mat =
        Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(3.0, 3.0))

    /**
     * @param bitmap captured screen frame
     * @param excludeNorm optional overlay bounds {left, top, right, bottom}
     *                    normalised to the screen, excluded from analysis
     * @param playerLaneHint lane the engine currently believes the runner is
     *                       in; used to mask the runner's own body
     */
    fun analyze(
        bitmap: Bitmap,
        excludeNorm: FloatArray? = null,
        playerLaneHint: Int = Playfield.CENTRE_LANE
    ): SceneAnalysis {
        if (bitmap.width <= 0 || bitmap.height <= 0) return SceneAnalysis()

        val w = WORK_WIDTH
        val h = (bitmap.height.toFloat() * w / bitmap.width).roundToInt().coerceAtLeast(120)
        ensureBuffers(w, h)

        Utils.bitmapToMat(bitmap, rgba)
        Imgproc.cvtColor(rgba, rgbFull, Imgproc.COLOR_RGBA2RGB)
        Imgproc.resize(rgbFull, work, Size(w.toDouble(), h.toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)
        Imgproc.cvtColor(work, gray, Imgproc.COLOR_RGB2GRAY)
        Imgproc.cvtColor(work, hsv, Imgproc.COLOR_RGB2HSV)
        Imgproc.GaussianBlur(gray, blurred, Size(5.0, 5.0), 0.0)
        Imgproc.Canny(blurred, edges, 55.0, 140.0)

        // Erase the runner's own silhouette and arms from the edge map. This
        // area is close to the camera in the current lane, and arms can spill
        // into a side lane's window. Nothing this low is reacted to anyway.
        val laneHint = playerLaneHint.coerceIn(0, Playfield.LANE_COUNT - 1)
        val maskTopY = PLAYER_MASK_TOP
        val maskTop = (h * maskTopY).roundToInt().coerceIn(roiTop, h)
        val maskBottom = h
        val laneHint = playerLaneHint.coerceIn(0, Playfield.LANE_COUNT - 1)
        // Mask only the runner's silhouette, not the whole current lane.
        // The body is about +-0.08 of the width around the hint lane at its
        // height; the shoulders/legs live roughly from 0.62 down. Above 0.62
        // we only mask a narrow vertical slice, to keep the rest of the lane
        // visible.
        for (r in maskTop until maskBottom) {
            val yn = (r + 0.5f) / h
            val centerX = Playfield.laneCenterX(laneHint, yn) * w
            val localHalf = Playfield.laneHalfWidth(yn) * w
            val fullHalf = PLAYER_MASK_HALF * w
            val maskHalf = if (yn >= 0.62f) {
                max(localHalf, min(fullHalf, centerX - Math.floor(centerX - fullHalf).toDouble()))
            } else {
                min(fullHalf, centerX - Math.floor(centerX - fullHalf).toDouble())
            }
            val x0 = floor(centerX - maskHalf).toInt().coerceIn(0, w - 1)
            val x1 = ceil(centerX + maskHalf).toInt().coerceIn(x0 + 1, w)
            Imgproc.rectangle(
                edges,
                Point(x0.toDouble(), r.toDouble()),
                Point((x1 - 1).toDouble(), r.toDouble()),
                Scalar(0.0),
                -1
            )
        }

        val meanGray = Core.mean(gray).`val`[0]
        Core.inRange(hsv, Scalar(0.0, 110.0, 35.0), Scalar(179.0, 255.0, 255.0), satMask)
        Imgproc.integral(edges, edgeIntegral, CvType.CV_32S)
        Imgproc.integral(satMask, satIntegral, CvType.CV_32S)

        val sens = sensitivity.coerceIn(0.5f, 1.6f)
        val exclude = makeExcludeRect(excludeNorm, w, h)

        // Per-row edge density and occlusion inside each lane.
        val rowEdge = Array(Playfield.LANE_COUNT) { FloatArray(h) }
        val rowOccluded = Array(Playfield.LANE_COUNT) { BooleanArray(h) }
        for (r in roiTop until roiBottom) {
            for (lane in 0 until Playfield.LANE_COUNT) {
                val xl = laneLeft[lane][r]
                val xr = laneRight[lane][r]
                val rowWidth = xr - xl
                val blocked = exclude != null && r >= exclude[1] && r < exclude[3] &&
                    xr > exclude[0] && xl < exclude[2]
                rowOccluded[lane][r] = blocked
                rowEdge[lane][r] = if (blocked || rowWidth <= 0) {
                    0f
                } else {
                    rectSum(edgeIntegral, r, r + 1, xl, xr) / (255f * rowWidth)
                }
            }
        }

        // Baseline at each row: the clearest unoccluded lane.
        val rowBase = FloatArray(h) { -1f }
        for (r in roiTop until roiBottom) {
            var base = Float.MAX_VALUE
            var count = 0
            for (lane in 0 until Playfield.LANE_COUNT) {
                if (!rowOccluded[lane][r]) {
                    val value = rowEdge[lane][r]
                    if (value < base) base = value
                    count++
                }
            }
            rowBase[r] = if (count > 0) base else -1f
        }

        // Sample 14 depth bands for each lane.
        val bands = BAND_COUNT
        val bandHeight = (roiBottom - roiTop).toFloat() / bands
        val edge = Array(Playfield.LANE_COUNT) { FloatArray(bands) }
        val sat = Array(Playfield.LANE_COUNT) { FloatArray(bands) }
        val cellOccluded = Array(Playfield.LANE_COUNT) { BooleanArray(bands) }

        for (b in 0 until bands) {
            val y0 = (roiTop + b * bandHeight).roundToInt()
            val y1 = if (b == bands - 1) roiBottom else (roiTop + (b + 1) * bandHeight).roundToInt()
            for (lane in 0 until Playfield.LANE_COUNT) {
                var blocked = false
                var edgeSum = 0f
                var satSum = 0f
                var rows = 0
                for (r in y0 until y1) {
                    if (rowOccluded[lane][r]) {
                        blocked = true
                        continue
                    }
                    val xl = laneLeft[lane][r]
                    val xr = laneRight[lane][r]
                    val rowWidth = xr - xl
                    if (rowWidth <= 0) continue
                    edgeSum += rowEdge[lane][r]
                    satSum += rectSum(satIntegral, r, r + 1, xl, xr) / (255f * rowWidth)
                    rows++
                }
                cellOccluded[lane][b] = blocked
                if (!blocked && rows > 0) {
                    edge[lane][b] = edgeSum / rows
                    sat[lane][b] = satSum / rows
                }
            }
        }


n
        val maskTopRow = (h * PLAYER_MASK_TOP).roundToInt().coerceIn(roiTop, h)
        val maskBottomRow = h

        val absBase = 0.085f / sens
        val margin = 0.030f / sens
        val occupied = Array(Playfield.LANE_COUNT) { BooleanArray(bands) }
        for (b in 0 until bands) {
            val available = (0 until Playfield.LANE_COUNT).filter { !cellOccluded[it][b] }
            if (available.isEmpty()) continue
            val rowMin = available.minOf { edge[it][b] }
            for (lane in available) {
                val e = edge[lane][b]
                occupied[lane][b] = e > absBase &&
                    (e > rowMin + margin || e > absBase * 1.35f)
            }
        }


        var nearSum = 0f
        var nearCount = 0
        var totalCells = 0
        var occludedCells = 0
        for (lane in 0 until Playfield.LANE_COUNT) {
            for (b in 0 until bands) {
                if (cellOccluded[lane][b]) {
                    occludedCells++
                    continue
                }
                totalCells++
                val bandMidY = (roiTop + (b + 0.5f) * bandHeight) / h
                if (bandMidY > 0.54f) {
                    nearSum += edge[lane][b]
                    nearCount++
                }
            }
        }
        val nearEdgeAverage = if (nearCount > 0) nearSum / nearCount else 0f
        val occludedFraction = occludedCells.toFloat() / (Playfield.LANE_COUNT * bands)
        val overlayOverTrack = exclude != null && occludedFraction > 0.004f
        val minNearEdge = 0.020f / (0.70f + 0.30f * sens)

        // Not gameplay: black frame, flash, menu with too little track texture,
        // or the panel hides too much of the playfield.
        if (meanGray < 12.0 || meanGray > 246.0 || nearEdgeAverage < minNearEdge ||
            occludedFraction > 0.50f
        ) {
            return SceneAnalysis(
                validGame = false,
                overlayOverTrack = overlayOverTrack,
                occludedFraction = occludedFraction,
                nearEdgeDensity = nearEdgeAverage
            )
        }

        val (playerLane, playerConfidence) =
            detectPlayerLane(w, h, rowOccluded)

        val hazards = detectHazards(w, h, sens, occupied, bandHeight, rowEdge, rowBase, rowOccluded)
        val targets = detectTargets(w, h, exclude)

        return SceneAnalysis(
            validGame = true,
            playerLane = playerLane,
            playerConfidence = playerConfidence,
            hazards = hazards,
            coins = targets.coins,
            powerUps = targets.powerUps,
            coinCount = targets.coinCount,
            powerUpCount = targets.powerUpCount,
            overlayOverTrack = overlayOverTrack,
            occludedFraction = occludedFraction,
            nearEdgeDensity = nearEdgeAverage
        )
    }

    private fun detectHazards(
        w: Int,
        h: Int,
        sens: Float,
        occupied: Array<BooleanArray>,
        bandHeight: Float,
        rowEdge: Array<FloatArray>,
        rowBase: FloatArray,
        rowOccluded: Array<BooleanArray>
    ): Map<Int, LaneHazard> {
        val hazards = HashMap<Int, LaneHazard>()
        val bands = BAND_COUNT
        val relThreshold = 0.085f / sens

        for (lane in 0 until Playfield.LANE_COUNT) {
            var b = 0
            while (b < bands) {
                if (!occupied[lane][b]) {
                    b++
                    continue
                }

                // Group consecutive occupied bands. One empty band is allowed
                // inside an object (for example a dark stripe).
                var last = b
                var j = b + 1
                while (j < bands) {
                    if (occupied[lane][j]) {
                        last = j
                        j++
                        continue
                    }
                    if (j + 1 < bands && occupied[lane][j + 1]) {
                        j += 2
                        continue
                    }
                    break
                }

                val span = last - b + 1
                // A single occupied band is usually track noise, a coin line
                // or part of the runner. Real obstacles span at least two.
                if (span < 2) {
                    b = last + 1
                    continue
                }
                val bottomRow = ((roiTop + (last + 1) * bandHeight).roundToInt() - 1)
                    .coerceIn(roiTop, roiBottom - 1)
                val yBottom = (bottomRow + 1).toFloat() / h
                val fallbackTop = (roiTop + b * bandHeight).roundToInt()
                    .coerceIn(roiTop, bottomRow)
                val allBusy = (b..last).count {
                    occupied[0][it] && occupied[1][it] && occupied[2][it]
                } * 2 >= span

                // Refine the top edge with the per-row profile, scanning up
                // from the bottom. A small gap tolerance bridges thin stripes.
                val maxGap = max(3, (h * 0.008f).roundToInt())
                var topRow = -1
                var gap = 0
                var r = bottomRow
                while (r >= roiTop) {
                    if (rowOccluded[lane][r]) {
                        gap++
                        if (gap > maxGap) break
                        r--
                        continue
                    }
                    val base = rowBase[r]
                    val e = rowEdge[lane][r]
                    val isObjectRow = if (base < 0f) {
                        false
                    } else if (allBusy) {
                        e > max(0.18f, base + 0.035f)
                    } else {
                        e > base + relThreshold
                    }
                    if (isObjectRow) {
                        topRow = r
                        gap = 0
                    } else {
                        gap++
                        if (gap > maxGap) break
                    }
                    r--
                }

                val effectiveTop = if (topRow >= 0) topRow else fallbackTop
                val heightPx = (bottomRow - effectiveTop + 1).coerceAtLeast(1)
                val laneWidthPx = max(
                    4f,
                    2f * Playfield.laneHalfWidth(yBottom) * w
                )
                val relativeHeight = heightPx / laneWidthPx

                // Overhead barriers have most edges in their upper part and a
                // weak lower part (the gap the player slides through).
                val third = max(1, heightPx / 3)
                val topEnd = min(bottomRow + 1, effectiveTop + third)
                val bottomStart = max(effectiveTop, bottomRow - third + 1)
                var topExcess = 0f
                var topRows = 0
                for (rr in effectiveTop until topEnd) {
                    if (!rowOccluded[lane][rr] && rowBase[rr] >= 0f) {
                        topExcess += max(0f, rowEdge[lane][rr] - rowBase[rr])
                        topRows++
                    }
                }
                var bottomExcess = 0f
                var bottomRows = 0
                for (rr in bottomStart..bottomRow) {
                    if (!rowOccluded[lane][rr] && rowBase[rr] >= 0f) {
                        bottomExcess += max(0f, rowEdge[lane][rr] - rowBase[rr])
                        bottomRows++
                    }
                }
                val topAvg = if (topRows > 0) topExcess / topRows else 0f
                val bottomAvg = if (bottomRows > 0) bottomExcess / bottomRows else 0f
                val elevated = heightPx >= 7 &&
                    (bottomAvg < topAvg * 0.62f || (bottomAvg < 0.045f && topAvg > 0.08f))

                // Classification is driven by the pixel height found by the
                // row scan, not by how many cells were grouped.
                val type = when {
                    relativeHeight >= 0.68f -> HazardType.TRAIN
                    elevated && relativeHeight >= 0.28f -> HazardType.HIGH_BARRIER
                    relativeHeight >= 0.50f -> HazardType.UNKNOWN
                    else -> HazardType.LOW_BARRIER
                }

                val bottomClampedByMask = effectiveTop >= maskTopRow && effectiveTop <= maskBottomRow
                val candidate = LaneHazard(
                    type = type,
                    yBottom = yBottom,
                    yTop = effectiveTop.toFloat() / h,
                    bottomClampedByMask = bottomClampedByMask
                )
                val existing = hazards[lane]
                if (existing == null || candidate.yBottom > existing.yBottom) {
                    hazards[lane] = candidate
                }

                b = last + 1
            }
        }
        return hazards
    }

    private fun detectTargets(
        w: Int,
        h: Int,
        exclude: IntArray?
    ): TargetResult {
        // ---------- Coins: gold singles and merged coin lines ----------
        Core.inRange(hsv, Scalar(8.0, 90.0, 120.0), Scalar(38.0, 255.0, 255.0), goldMask)
        Imgproc.morphologyEx(goldMask, goldMask, Imgproc.MORPH_CLOSE, morphKernel)
        val goldContours = ArrayList<MatOfPoint>()
        Imgproc.findContours(
            goldMask, goldContours, hierarchy,
            Imgproc.RETR_EXTERNAL, Imgproc.CHAIN_APPROX_SIMPLE
        )

        val coinBlobs = ArrayList<CoinBlob>()
        for (contour in goldContours) {
            val area = Imgproc.contourArea(contour).toFloat()
            if (area < 4.5f || area > 2500f) continue
            val rect = Imgproc.boundingRect(contour)
            if (rect.width <= 1 || rect.height <= 1) continue
            val aspect = rect.width.toFloat() / rect.height.toFloat()
            val extent = area / (rect.width * rect.height).toFloat()
            if (extent < 0.30f) continue
            val contourCurve = MatOfPoint2f(*contour.toArray())
            val perimeter = try {
                Imgproc.arcLength(contourCurve, true).toFloat()
            } finally {
                contourCurve.release()
            }
            val circularity = if (perimeter > 0f) {
                (4.0 * PI * area / (perimeter * perimeter)).toFloat()
            } else {
                0f
            }
            // Coin lines merge into tall blobs; accept those as well as round
            // singles. Huge saturated orange areas (train fronts) are rejected
            // by the area cap and the shape tests.
            val roundOk = aspect in 0.40f..2.5f && circularity >= 0.25f
            val lineOk = rect.height >= 1.25f * rect.width && rect.width <= 0.45f * w
            if (!roundOk && !lineOk) continue

            val cxPx = rect.x + rect.width / 2f
            val cyPx = rect.y + rect.height / 2f
            val cx = cxPx / w
            val cy = cyPx / h
            if (cy < Playfield.ROI_TOP + 0.005f || cy > 0.86f) continue
            val depth = Playfield.progress(cy)
            if (depth < 0.08f) continue
            val lane = Playfield.nearestLane(cx, cy)
            if (isExcluded(exclude, cxPx, cyPx)) continue
            val expectedArea = max(55f, 110f * depth)
            val estimatedCount = (area / expectedArea).roundToInt().coerceIn(1, 8)

            coinBlobs.add(
                CoinBlob(
                    lane = lane,
                    x = cx,
                    y = cy,
                    heightNorm = rect.height.toFloat() / h,
                    area = area,
                    count = estimatedCount
                )
            )
        }
        // Native contour buffers are not managed by the JVM GC promptly.
        for (contour in goldContours) contour.release()

        // Group blobs into clusters along each lane. A single tiny blob is
        // ignored unless it is large enough to be a near coin.
        val coins = HashMap<Int, LaneTarget>()
        var coinCount = 0
        for (lane in 0 until Playfield.LANE_COUNT) {
            val blobs = coinBlobs.filter { it.lane == lane }.sortedBy { it.y }
            if (blobs.isEmpty()) continue

            var index = 0
            while (index < blobs.size) {
                val members = ArrayList<CoinBlob>()
                val first = blobs[index]
                members.add(first)
                var lastY = first.y
                var lastX = first.x
                index++
                while (index < blobs.size) {
                    val next = blobs[index]
                    if (next.y - lastY > 0.075f || abs(next.x - lastX) > 0.14f) break
                    members.add(next)
                    lastY = next.y
                    lastX = next.x
                    index++
                }
                val maxArea = members.maxOf { it.area }
                if (members.size < 2 && maxArea < 16f) continue

                val bottom = (members.maxOf { it.y + it.heightNorm / 2f }).coerceAtMost(0.88f)
                val count = members.sumOf { it.count }
                coinCount += count
                val existing = coins[lane]
                if (existing == null || bottom > existing.yBottom) {
                    coins[lane] = LaneTarget(yBottom = bottom, count = count)
                }
            }
        }

        // ---------- Power-ups: larger, round, saturated floating blobs ----------
        Core.inRange(hsv, Scalar(0.0, 105.0, 120.0), Scalar(179.0, 255.0, 255.0), colorMask)
        Imgproc.morphologyEx(colorMask, colorMask, Imgproc.MORPH_OPEN, morphKernel)
        Imgproc.morphologyEx(colorMask, colorMask, Imgproc.MORPH_CLOSE, morphKernel)
        val colorContours = ArrayList<MatOfPoint>()
        Imgproc.findContours(
            colorMask, colorContours, hierarchy,
            Imgproc.RETR_EXTERNAL, Imgproc.CHAIN_APPROX_SIMPLE
        )

        val powerUps = HashMap<Int, LaneTarget>()
        var powerUpCount = 0
        for (contour in colorContours) {
            val area = Imgproc.contourArea(contour).toFloat()
            if (area < 130f || area > 1600f) continue
            val rect = Imgproc.boundingRect(contour)
            if (rect.width <= 2 || rect.height <= 2) continue
            val aspect = rect.width.toFloat() / rect.height.toFloat()
            if (aspect < 0.62f || aspect > 1.62f) continue
            val extent = area / (rect.width * rect.height).toFloat()
            if (extent < 0.48f) continue
            val contourCurve = MatOfPoint2f(*contour.toArray())
            val perimeter = try {
                Imgproc.arcLength(contourCurve, true).toFloat()
            } finally {
                contourCurve.release()
            }
            if (perimeter <= 0f) continue
            val circularity = (4.0 * PI * area / (perimeter * perimeter)).toFloat()
            if (circularity < 0.58f) continue

            val cxPx = rect.x + rect.width / 2f
            val cyPx = rect.y + rect.height / 2f
            val cx = cxPx / w
            val cy = cyPx / h
            if (cy < Playfield.ROI_TOP + 0.015f || cy > 0.78f) continue
            val lane = Playfield.nearestLane(cx, cy)
            if (isExcluded(exclude, cxPx, cyPx)) continue

            val localLaneWidth = 2f * Playfield.laneHalfWidth(cy) * w
            val widthRatio = rect.width / localLaneWidth
            if (widthRatio < 0.20f || widthRatio > 0.80f) continue

            // Gold coins are also saturated rounds. Skip a blob if a gold coin
            // was found at almost the same position.
            val looksLikeCoin = coinBlobs.any {
                abs(it.x - cx) < 0.035f && abs(it.y - cy) < 0.035f
            }
            if (looksLikeCoin) continue

            powerUpCount++
            val existing = powerUps[lane]
            if (existing == null || cy > existing.yBottom) {
                powerUps[lane] = LaneTarget(yBottom = cy, count = 1)
            }
        }
        for (contour in colorContours) contour.release()

        return TargetResult(coins, powerUps, coinCount, powerUpCount)
    }

    /**
     * The runner is the densest edge + colour area around the expected lane
     * centre near the bottom of the playfield. The result is only a hint used
     * to confirm or resynchronise the engine's lane; it is never trusted alone.
     */
    private fun detectPlayerLane(
        w: Int,
        h: Int,
        rowOccluded: Array<BooleanArray>
    ): Pair<Int?, Float> {
        val y0 = (h * 0.675f).roundToInt().coerceIn(0, h - 1)
        val y1 = (h * 0.835f).roundToInt().coerceIn(y0 + 1, h)
        val refY = 0.765f
        val half = max(3f, Playfield.laneHalfWidth(refY) * w * 0.62f)

        val scores = FloatArray(Playfield.LANE_COUNT) { -1f }
        for (lane in 0 until Playfield.LANE_COUNT) {
            var blocked = false
            for (r in y0 until y1) {
                if (rowOccluded[lane][r]) {
                    blocked = true
                    break
                }
            }
            if (blocked) continue
            val center = Playfield.laneCenterX(lane, refY) * w
            val xl = (center - half).roundToInt().coerceIn(0, w - 1)
            val xr = (center + half).roundToInt().coerceIn(xl + 1, w)
            val area = (y1 - y0) * (xr - xl)
            if (area <= 0) continue
            val edgeMean = rectSum(edgeIntegral, y0, y1, xl, xr) / (255f * area)
            val satMean = rectSum(satIntegral, y0, y1, xl, xr) / (255f * area)
            scores[lane] = edgeMean + 0.30f * satMean
        }

        var best = -1
        var bestScore = -1f
        var second = -1f
        for (lane in 0 until Playfield.LANE_COUNT) {
            val score = scores[lane]
            if (score > bestScore) {
                second = bestScore
                bestScore = score
                best = lane
            } else if (score > second) {
                second = score
            }
        }
        if (best < 0 || bestScore < 0.065f) return Pair(null, 0f)
        if (second < 0f) second = 0f
        val difference = bestScore - second
        if (difference < 0.010f) return Pair(null, 0f)
        val confidence = ((difference / bestScore) * 1.8f).coerceIn(0f, 1f)
        return Pair(best, confidence)
    }

    private fun isExcluded(exclude: IntArray?, xPx: Float, yPx: Float): Boolean {
        if (exclude == null) return false
        return xPx >= exclude[0] && xPx < exclude[2] && yPx >= exclude[1] && yPx < exclude[3]
    }

    private fun makeExcludeRect(excludeNorm: FloatArray?, w: Int, h: Int): IntArray? {
        if (excludeNorm == null || excludeNorm.size != 4) return null
        val left = floor(excludeNorm[0] * w).toInt() - EXCLUDE_PAD
        val top = floor(excludeNorm[1] * h).toInt() - EXCLUDE_PAD
        val right = ceil(excludeNorm[2] * w).toInt() + EXCLUDE_PAD
        val bottom = ceil(excludeNorm[3] * h).toInt() + EXCLUDE_PAD
        if (right <= 0 || bottom <= 0 || left >= w || top >= h) return null
        return intArrayOf(
            left.coerceIn(0, w),
            top.coerceIn(0, h),
            right.coerceIn(0, w),
            bottom.coerceIn(0, h)
        )
    }

    private fun rectSum(integral: Mat, y0: Int, y1: Int, x0: Int, x1: Int): Int {
        if (y1 <= y0 || x1 <= x0) return 0
        val a = integral.get(y1, x1)[0].toInt()
        val b = integral.get(y0, x1)[0].toInt()
        val c = integral.get(y1, x0)[0].toInt()
        val d = integral.get(y0, x0)[0].toInt()
        return a - b - c + d
    }

    private fun ensureBuffers(w: Int, h: Int) {
        if (w == workW && h == workH) return
        workW = w
        workH = h
        roiTop = (h * Playfield.ROI_TOP).roundToInt().coerceIn(1, h - 2)
        roiBottom = (h * Playfield.ROI_BOTTOM).roundToInt().coerceIn(roiTop + 1, h - 1)
        laneLeft = Array(Playfield.LANE_COUNT) { IntArray(h) }
        laneRight = Array(Playfield.LANE_COUNT) { IntArray(h) }

        for (r in roiTop until roiBottom) {
            val yNorm = (r + 0.5f) / h
            val half = max(1.5f, Playfield.laneHalfWidth(yNorm) * w)
            for (lane in 0 until Playfield.LANE_COUNT) {
                val center = Playfield.laneCenterX(lane, yNorm) * w
                val xl = floor(center - half).toInt().coerceIn(0, w - 1)
                val xr = ceil(center + half).toInt().coerceIn(xl + 1, w)
                laneLeft[lane][r] = xl
                laneRight[lane][r] = xr
            }
        }
    }

    companion object {
        private const val WORK_WIDTH = 270
        private const val BAND_COUNT = 14
        private const val EXCLUDE_PAD = 2
        private const val PLAYER_MASK_TOP = 0.62f
        private const val PLAYER_MASK_HALF = 0.10f
        private const val PLAYER_MASK_CORE = 0.08f
    }
}
