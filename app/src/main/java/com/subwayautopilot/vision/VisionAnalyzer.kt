package com.subwayautopilot.vision

import android.graphics.Bitmap
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Rect
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Heuristic vision pass tuned for the 3-lane runner view:
 *
 * - Track pixels (lavender / snow / rails / ties / light glows), warm pickups
 *   (coins, lamps) and bright cyan power-ups are "not an obstacle". Everything
 *   else inside the playfield is an obstacle pixel. Trains have flat coloured
 *   fronts with almost no edges, so edge density alone cannot see them;
 *   colour classes can.
 * - Obstacles are connected blobs. Each blob is assigned to the lanes that
 *   hold its BASE (its lowest visible row), because the face of a tall train
 *   is drawn at the width of its base and would otherwise bleed into the
 *   neighbouring lanes.
 * - The runner's own body and the fixed HUD columns are ignored.
 */
class VisionAnalyzer {

    @Volatile var sensitivity: Float = 1.0f

    private val rgba = Mat()
    private val rgbFull = Mat()
    private val work = Mat()
    private val hsv = Mat()
    private val gray = Mat()
    private val blurred = Mat()
    private val edges = Mat()
    private val warm = Mat()
    private val warmD = Mat()
    private val maskA = Mat()
    private val maskB = Mat()
    private val ground = Mat()
    private val obstacle = Mat()
    private val validRoi = Mat()
    private val obstacleRoi = Mat()
    private val labels = Mat()
    private val stats = Mat()
    private val centroids = Mat()
    private val edgeIntegral = Mat()
    private val kernel3: Mat =
        Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(3.0, 3.0))
    private val kernel5: Mat =
        Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(5.0, 5.0))

    private class Blob(val left: Int, val top: Int, val width: Int, val height: Int, val area: Int)

    fun analyze(
        bitmap: Bitmap,
        excludeNorm: FloatArray? = null,
        playerLaneHint: Int = Playfield.CENTRE_LANE
    ): SceneAnalysis {
        if (bitmap.width <= 0 || bitmap.height <= 0) return SceneAnalysis()

        val w = WORK_WIDTH
        val h = (bitmap.height.toFloat() * w / bitmap.width).roundToInt().coerceAtLeast(120)
        val hint = playerLaneHint.coerceIn(0, Playfield.LANE_COUNT - 1)
        val roiTop = (h * Playfield.ROI_TOP).roundToInt().coerceIn(1, h - 2)
        val roiBottom = (h * Playfield.ROI_BOTTOM).roundToInt().coerceIn(roiTop + 1, h - 1)
        val roiH = roiBottom - roiTop

        Utils.bitmapToMat(bitmap, rgba)
        Imgproc.cvtColor(rgba, rgbFull, Imgproc.COLOR_RGBA2RGB)
        Imgproc.resize(rgbFull, work, Size(w.toDouble(), h.toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)
        Imgproc.cvtColor(work, hsv, Imgproc.COLOR_RGB2HSV)
        Imgproc.cvtColor(work, gray, Imgproc.COLOR_RGB2GRAY)
        Imgproc.GaussianBlur(gray, blurred, Size(5.0, 5.0), 0.0)
        Imgproc.Canny(blurred, edges, 55.0, 140.0)

        // ----- ground classes: pixels that are NOT an obstacle -----
        // Lavender track, light purple shadow and blue-white snow banks.
        Core.inRange(hsv, Scalar(104.0, 25.0, 185.0), Scalar(152.0, 190.0, 255.0), ground)
        // White snow and star glare.
        Core.inRange(hsv, Scalar(0.0, 0.0, 205.0), Scalar(179.0, 70.0, 255.0), maskA)
        Core.bitwise_or(ground, maskA, ground)
        // Dusty rose track ties and pink light glows.
        Core.inRange(hsv, Scalar(150.0, 40.0, 140.0), Scalar(172.0, 140.0, 255.0), maskA)
        Core.bitwise_or(ground, maskA, ground)
        Core.inRange(hsv, Scalar(173.0, 40.0, 140.0), Scalar(179.0, 150.0, 255.0), maskA)
        Core.bitwise_or(ground, maskA, ground)
        Core.inRange(hsv, Scalar(0.0, 40.0, 140.0), Scalar(6.0, 150.0, 255.0), maskA)
        Core.bitwise_or(ground, maskA, ground)
        // Bluish-grey rails.
        Core.inRange(hsv, Scalar(100.0, 50.0, 130.0), Scalar(122.0, 150.0, 200.0), maskA)
        Core.bitwise_or(ground, maskA, ground)
        // Warm pixels: coins, power-ups, lamps, orange lights (dilated so the
        // anti-aliased halo around a coin does not count as an obstacle).
        Core.inRange(hsv, Scalar(8.0, 60.0, 90.0), Scalar(48.0, 255.0, 255.0), warm)
        Imgproc.dilate(warm, warmD, kernel5)
        Core.bitwise_or(ground, warmD, ground)
        // Bright cyan / blue pickups and ice glow.
        Core.inRange(hsv, Scalar(90.0, 150.0, 175.0), Scalar(118.0, 255.0, 255.0), maskA)
        Imgproc.dilate(maskA, maskA, kernel3)
        Core.bitwise_or(ground, maskA, ground)
        Core.bitwise_not(ground, obstacle)

        // ----- valid mask for the ROI -----
        validRoi.setTo(Scalar(255.0))
        val exclude = makeExcludeRect(excludeNorm, w, h)
        var overlayOverTrack = false
        if (exclude != null) {
            zeroRect(validRoi, exclude[0], exclude[1] - roiTop, exclude[2], exclude[3] - roiTop)
            val top = max(exclude[1], roiTop)
            val bottom = minOf(exclude[3], roiBottom)
            if (bottom > top) {
                val area = (bottom - top).toFloat() * (exclude[2] - exclude[0])
                overlayOverTrack = area / (roiH.toFloat() * w) > 0.004f
            }
        }
        // Left HUD icon column (star / fire counters).
        zeroRect(validRoi, 0, (h * HUD_LEFT_TOP).roundToInt() - roiTop, (w * HUD_LEFT_COL).roundToInt(), roiH)
        // Right HUD score cards.
        zeroRect(validRoi, (w * HUD_RIGHT_COL).roundToInt(), 0, w, (h * HUD_RIGHT_BOTTOM).roundToInt() - roiTop)
        // The runner's own body: the hidden strip is wider than the current
        // track, so the whole current lane is ignored below PLAYER_MASK_TOP.
        val px = Playfield.laneCenterX(hint, Playfield.PLAYER_Y, hint) * w
        val strip = Playfield.PLAYER_MASK_HALF * w
        val maskTopRow = (h * Playfield.PLAYER_MASK_TOP).roundToInt()
        zeroRect(
            validRoi,
            floor(px - strip).toInt(), maskTopRow - roiTop,
            ceil(px + strip).toInt(), roiH
        )
        val validRoiPixels = Core.countNonZero(validRoi)

        // Obstacles inside the ROI, and edges for the barrier shape test.
        val roiRect = Rect(0, roiTop, w, roiH)
        val rawObstacle = obstacle.submat(roiRect)
        Core.bitwise_and(rawObstacle, validRoi, obstacleRoi)
        val rawEdges = edges.submat(roiRect).clone()
        val warmRoi = warm.submat(roiRect)
        Core.bitwise_not(warmRoi, maskB)
        Core.bitwise_and(rawEdges, maskB, rawEdges)
        Core.bitwise_and(rawEdges, validRoi, rawEdges)
        Imgproc.integral(rawEdges, edgeIntegral, CvType.CV_32S)
        rawEdges.release()

        val meanGray = Core.mean(gray).`val`[0]
        val obstCount = Core.countNonZero(obstacleRoi)
        val roiFraction = if (validRoiPixels > 0) obstCount.toFloat() / validRoiPixels else 0f
        if (meanGray < 20.0 || meanGray > 246.0 || validRoiPixels < roiH * w * 0.20f ||
            roiFraction < 0.002f || roiFraction > 0.75f
        ) {
            return SceneAnalysis(
                validGame = false,
                overlayOverTrack = overlayOverTrack,
                occludedFraction = 1f - validRoiPixels.toFloat() / (roiH * w),
                nearEdgeDensity = roiFraction
            )
        }

        // ----- obstacle blobs -----
        val labelCount = Imgproc.connectedComponentsWithStats(
            obstacleRoi, labels, stats, centroids, 8, CvType.CV_32S
        )
        val minWidth = max(4, (w * MIN_BLOB_WIDTH).roundToInt())
        val minArea = max(12, (w * roiH * MIN_BLOB_AREA).roundToInt())
        val sens = sensitivity.coerceIn(0.5f, 1.6f)

        val blobs = ArrayList<Blob>()
        val row = IntArray(5)
        for (i in 1 until labelCount) {
            stats.get(i, 0, row)
            val left = row[0]
            val top = row[1]
            val width = row[2]
            val height = row[3]
            val area = row[4]
            if (width < minWidth || height < MIN_BLOB_HEIGHT || area < minArea) continue
            blobs.add(Blob(left, top, width, height, area))
        }
        mergeBlobs(blobs, max(2, (roiH * MERGE_GAP).roundToInt()))

        val hazards = HashMap<Int, LaneHazard>()
        for (blob in blobs) {
            val bottomRow = blob.top + blob.height - 1
            val yBottom = (roiTop + bottomRow + 1).toFloat() / h
            val yTop = (roiTop + blob.top).toFloat() / h
            val xc = (blob.left + blob.width * 0.5f) / w

            // A blob blocks every lane whose base window it covers (walls of
            // trains span more than one lane). Narrow blobs go to the nearest
            // lane to their base.
            val xl = blob.left.toFloat() / w
            val xr = (blob.left + blob.width).toFloat() / w
            val half = Playfield.laneHalfWidth(yBottom)
            val lanes = ArrayList<Int>(Playfield.LANE_COUNT)
            for (candidate in 0 until Playfield.LANE_COUNT) {
                val cxn = Playfield.laneCenterX(candidate, yBottom, hint)
                val overlap = minOf(xr, cxn + half) - max(xl, cxn - half)
                if (overlap >= 0.6f * 2f * half) lanes.add(candidate)
            }
            if (lanes.isEmpty()) {
                var lane = 0
                var bestDist = Float.MAX_VALUE
                for (candidate in 0 until Playfield.LANE_COUNT) {
                    val d = abs(xc - Playfield.laneCenterX(candidate, yBottom, hint))
                    if (d < bestDist) {
                        bestDist = d
                        lane = candidate
                    }
                }
                lanes.add(lane)
            }

            val laneWidthPx = max(4f, 2f * Playfield.laneHalfWidth(yBottom) * w)
            val relHeight = blob.height / laneWidthPx
            val reachesTop = blob.top <= 1
            val third = max(1, blob.height / 3)
            val topAvg = edgeDensity(edgeIntegral, blob.top, minOf(bottomRow + 1, blob.top + third), blob.left, blob.left + blob.width)
            val botAvg = edgeDensity(edgeIntegral, max(blob.top, bottomRow - third + 1), bottomRow + 1, blob.left, blob.left + blob.width)
            val elevated = blob.height >= 7 &&
                (botAvg < topAvg * 0.62f || (botAvg < 0.045f && topAvg > 0.08f))

            val scaledRel = relHeight * sens
            val type = when {
                reachesTop || scaledRel >= 0.68f -> HazardType.TRAIN
                elevated && scaledRel >= 0.28f -> HazardType.HIGH_BARRIER
                scaledRel >= 0.50f -> HazardType.UNKNOWN
                else -> HazardType.LOW_BARRIER
            }
            val clamped = (roiTop + bottomRow) >= maskTopRow - 2
            val candidate = LaneHazard(
                type = type,
                yBottom = yBottom,
                yTop = yTop,
                bottomClampedByMask = clamped
            )
            for (lane in lanes) {
                val existing = hazards[lane]
                if (existing == null || candidate.yBottom > existing.yBottom) {
                    hazards[lane] = candidate
                }
            }
        }

        return SceneAnalysis(
            validGame = true,
            hazards = hazards,
            overlayOverTrack = overlayOverTrack,
            occludedFraction = 1f - validRoiPixels.toFloat() / (roiH * w),
            nearEdgeDensity = roiFraction
        )
    }

    /** Merges pieces of one object: lantern strings or coins can split a blob. */
    private fun mergeBlobs(blobs: MutableList<Blob>, gapLimit: Int) {
        var changed = true
        while (changed) {
            changed = false
            var i = 0
            while (i < blobs.size && !changed) {
                var j = i + 1
                while (j < blobs.size) {
                    val a = blobs[i]
                    val b = blobs[j]
                    val overlap = minOf(a.left + a.width, b.left + b.width) - max(a.left, b.left)
                    if (overlap > 0) {
                        val narrower = minOf(a.width, b.width)
                        val gap = max(a.top, b.top) - minOf(a.top + a.height, b.top + b.height)
                        if (overlap >= 0.5f * narrower && gap <= gapLimit) {
                            val nl = minOf(a.left, b.left)
                            val nr = max(a.left + a.width, b.left + b.width)
                            val nt = minOf(a.top, b.top)
                            val nb = max(a.top + a.height, b.top + b.height)
                            blobs[i] = Blob(nl, nt, nr - nl, nb - nt, a.area + b.area)
                            blobs.removeAt(j)
                            changed = true
                            break
                        }
                    }
                    j++
                }
                i++
            }
        }
    }

    private fun edgeDensity(integral: Mat, y0: Int, y1: Int, x0: Int, x1: Int): Float {
        if (y1 <= y0 || x1 <= x0) return 0f
        val count = sum(integral, y0, y1, x0, x1) / 255f
        return count / ((y1 - y0) * (x1 - x0))
    }

    private fun sum(integral: Mat, y0: Int, y1: Int, x0: Int, x1: Int): Int {
        if (y1 <= y0 || x1 <= x0) return 0
        val a = integral.get(y1, x1)[0].toInt()
        val b = integral.get(y0, x1)[0].toInt()
        val c = integral.get(y1, x0)[0].toInt()
        val d = integral.get(y0, x0)[0].toInt()
        return a - b - c + d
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

    private fun zeroRect(mat: Mat, x0: Int, y0: Int, x1: Int, y1: Int) {
        val left = x0.coerceIn(0, mat.cols())
        val top = y0.coerceIn(0, mat.rows())
        val right = x1.coerceIn(0, mat.cols())
        val bottom = y1.coerceIn(0, mat.rows())
        if (right <= left || bottom <= top) return
        val sub = mat.submat(Rect(left, top, right - left, bottom - top))
        sub.setTo(Scalar(0.0))
        sub.release()
    }

    companion object {
        private const val WORK_WIDTH = 270
        private const val EXCLUDE_PAD = 2
        private const val HUD_LEFT_COL = 0.235f
        private const val HUD_LEFT_TOP = 0.58f
        private const val HUD_RIGHT_COL = 0.80f
        private const val HUD_RIGHT_BOTTOM = 0.50f
        private const val MIN_BLOB_WIDTH = 0.04f
        private const val MIN_BLOB_AREA = 0.002f
        private const val MIN_BLOB_HEIGHT = 5
        private const val MERGE_GAP = 0.02f
    }
}
