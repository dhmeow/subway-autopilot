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
 * Heuristic vision pass for the 3-lane Subway Surfers runner view:
 * - track, snow, rails and their shadows, ties and pickups are "ground";
 * - the rest of the play field is cut into blobs;
 * - a blob goes to the lanes under its base band (pixel counts), and its base
 *   must sit on one of the three tracks, so scenery beside the tracks is
 *   dropped;
 * - the runner, the top HUD bar, the left mission column and the right score
 *   cards are ignored.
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
    private val kernel3 = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(3.0, 3.0))
    private val kernel5 = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(5.0, 5.0))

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

        // Ground classes: pixels that are NOT an obstacle (HSV, OpenCV 0-179).
        // The mask must have the work-frame size before the first bitwise_or.
        if (ground.rows() != h || ground.cols() != w || ground.type() != CvType.CV_8UC1) {
            ground.create(h, w, CvType.CV_8UC1)
        }
        ground.setTo(Scalar(0.0))
        groundClass(104.0, 25.0, 140.0, 152.0, 190.0, 255.0)   // lavender track
        groundClass(0.0, 0.0, 205.0, 179.0, 70.0, 255.0)      // white snow / glare
        groundClass(150.0, 40.0, 140.0, 172.0, 140.0, 255.0)  // rose ties
        groundClass(173.0, 40.0, 140.0, 179.0, 150.0, 255.0)  // pink glow
        groundClass(0.0, 40.0, 140.0, 6.0, 150.0, 255.0)      // pink glow
        groundClass(100.0, 50.0, 105.0, 122.0, 205.0, 200.0)  // rails and rail shadow
        groundClass(112.0, 55.0, 90.0, 145.0, 160.0, 139.0)   // shadowed lavender
        // Warm coins, lamps and lights (dilated so coin halos are ground).
        Core.inRange(hsv, Scalar(8.0, 60.0, 90.0), Scalar(48.0, 255.0, 255.0), warm)
        Imgproc.dilate(warm, warmD, kernel5)
        Core.bitwise_or(ground, warmD, ground)
        // Bright cyan / blue pickups and ice glow.
        Core.inRange(hsv, Scalar(90.0, 150.0, 175.0), Scalar(118.0, 255.0, 255.0), maskA)
        Imgproc.dilate(maskA, maskA, kernel3)
        Core.bitwise_or(ground, maskA, ground)
        Core.bitwise_not(ground, obstacle)

        // Valid mask for the ROI. It must be ROI-sized, because bitwise_and
        // below combines it with ROI sub-mats of the same size.
        if (validRoi.rows() != roiH || validRoi.cols() != w || validRoi.type() != CvType.CV_8UC1) {
            validRoi.create(roiH, w, CvType.CV_8UC1)
        }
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
        zeroRect(validRoi, 0, 0, w, (h * HUD_TOP).roundToInt() - roiTop)
        zeroRect(validRoi, 0, (h * HUD_LEFT_TOP).roundToInt() - roiTop, (w * HUD_LEFT_COL).roundToInt(), roiH)
        zeroRect(validRoi, (w * HUD_RIGHT_COL).roundToInt(), 0, w, (h * HUD_RIGHT_BOTTOM).roundToInt() - roiTop)
        // Runner: narrow head strip, then the wide coat / outfit / pet.
        val px = Playfield.laneCenterX(hint, Playfield.PLAYER_Y, hint) * w
        val maskTopRow = (h * Playfield.PLAYER_MASK_TOP).roundToInt()
        zeroRect(
            validRoi,
            floor(px - Playfield.PLAYER_MASK_HALF * w).toInt(), maskTopRow - roiTop,
            ceil(px + Playfield.PLAYER_MASK_HALF * w).toInt(), roiH
        )
        zeroRect(
            validRoi,
            floor(px - Playfield.PLAYER_BODY_HALF * w).toInt(), (h * Playfield.PLAYER_BODY_TOP).roundToInt() - roiTop,
            ceil(px + Playfield.PLAYER_BODY_HALF * w).toInt(), roiH
        )
        val validRoiPixels = Core.countNonZero(validRoi)

        // Obstacles inside the ROI, and edges for the barrier shape test.
        val roiRect = Rect(0, roiTop, w, roiH)
        val rawObstacle = obstacle.submat(roiRect)
        Core.bitwise_and(rawObstacle, validRoi, obstacleRoi)
        rawObstacle.release()
        val rawEdges = edges.submat(roiRect).clone()
        val warmRoi = warm.submat(roiRect)
        Core.bitwise_not(warmRoi, maskB)
        warmRoi.release()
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

        // Obstacle blobs.
        val labelCount = Imgproc.connectedComponentsWithStats(obstacleRoi, labels, stats, centroids, 8, CvType.CV_32S)
        val minWidth = max(4, (w * MIN_BLOB_WIDTH).roundToInt())
        val minArea = max(12, (w * roiH * MIN_BLOB_AREA).roundToInt())
        val sens = sensitivity.coerceIn(0.5f, 1.6f)

        val blobs = ArrayList<Blob>()
        val row = IntArray(5)
        for (i in 1 until labelCount) {
            stats.get(i, 0, row)
            if (row[2] < minWidth || row[3] < MIN_BLOB_HEIGHT || row[4] < minArea) continue
            blobs.add(Blob(row[0], row[1], row[2], row[3], row[4]))
        }
        mergeBlobs(blobs, max(2, (roiH * MERGE_GAP).roundToInt()))

        val hazards = HashMap<Int, LaneHazard>()
        for (blob in blobs) {
            val bottomRow = blob.top + blob.height - 1
            val yBottom = (roiTop + bottomRow + 1).toFloat() / h
            val yTop = (roiTop + blob.top).toFloat() / h

            // Base band: lowest quarter of the blob (min 4 rows), counted per column.
            val bandTop = max(blob.top, bottomRow - max(4, blob.height / 4) + 1)
            val band = obstacleRoi.submat(Rect(blob.left, bandTop, blob.width, bottomRow - bandTop + 1))
            val bytes = ByteArray(blob.width * band.rows())
            band.get(0, 0, bytes)
            val bandRows = band.rows()
            band.release()
            val counts = IntArray(blob.width)
            var total = 0
            for (r in 0 until bandRows) {
                val base = r * blob.width
                for (c in 0 until blob.width) {
                    if (bytes[base + c].toInt() != 0) {
                        counts[c]++
                        total++
                    }
                }
            }
            if (total == 0) continue
            var weightedX = 0.0
            for (c in 0 until blob.width) weightedX += (blob.left + c) * counts[c].toDouble()
            val xc = (weightedX / total / w).toFloat()

            // The base must sit on one of the three tracks, not on scenery.
            val tol = Playfield.trackHalfWidth(yBottom) * TRACK_PAD + 0.01f
            var onTrack = false
            for (lane in 0 until Playfield.LANE_COUNT) {
                if (abs(xc - Playfield.laneCenterX(lane, yBottom, hint)) <= tol) onTrack = true
            }
            if (!onTrack) continue

            // Lane membership by pixel count per lane cell.
            val half = Playfield.laneHalfWidth(yBottom)
            val frac = FloatArray(Playfield.LANE_COUNT)
            for (lane in 0 until Playfield.LANE_COUNT) {
                val cxn = Playfield.laneCenterX(lane, yBottom, hint)
                val x0 = (cxn - half) * w
                val x1 = (cxn + half) * w
                var inside = 0
                for (c in 0 until blob.width) {
                    val cx = blob.left + c
                    if (cx >= x0 && cx <= x1) inside += counts[c]
                }
                frac[lane] = inside.toFloat() / total
            }
            val lanes = ArrayList<Int>(Playfield.LANE_COUNT)
            for (lane in 0 until Playfield.LANE_COUNT) if (frac[lane] >= 0.6f) lanes.add(lane)
            if (lanes.isEmpty()) {
                var best = 0
                for (lane in 1 until Playfield.LANE_COUNT) if (frac[lane] > frac[best]) best = lane
                lanes.add(best)
                for (lane in 0 until Playfield.LANE_COUNT) {
                    if (lane != best && frac[lane] >= 0.3f) lanes.add(lane)
                }
            }

            val laneWidthPx = max(4f, 2f * half * w)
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
            val candidate = LaneHazard(
                type = type,
                yBottom = yBottom,
                yTop = yTop,
                bottomClampedByMask = (roiTop + bottomRow) >= maskTopRow - 2
            )
            for (lane in lanes) {
                val existing = hazards[lane]
                if (existing == null || candidate.yBottom > existing.yBottom) hazards[lane] = candidate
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

    private fun groundClass(h0: Double, s0: Double, v0: Double, h1: Double, s1: Double, v1: Double) {
        Core.inRange(hsv, Scalar(h0, s0, v0), Scalar(h1, s1, v1), maskA)
        Core.bitwise_or(ground, maskA, ground)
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
        private const val HUD_TOP = 0.16f
        private const val HUD_LEFT_COL = 0.24f
        private const val HUD_LEFT_TOP = 0.60f
        private const val HUD_RIGHT_COL = 0.84f
        private const val HUD_RIGHT_BOTTOM = 0.50f
        private const val TRACK_PAD = 1.35f
        private const val MIN_BLOB_WIDTH = 0.03f
        private const val MIN_BLOB_AREA = 0.001f
        private const val MIN_BLOB_HEIGHT = 5
        private const val MERGE_GAP = 0.05f
    }
}
