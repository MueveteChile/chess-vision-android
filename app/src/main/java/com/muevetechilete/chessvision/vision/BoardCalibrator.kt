package com.muevetechilete.chessvision.vision

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import org.opencv.android.Utils
import org.opencv.calib3d.Calib3d
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfDouble
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Point
import org.opencv.core.Rect
import org.opencv.core.Size
import org.opencv.core.TermCriteria
import org.opencv.imgproc.Imgproc
import java.io.File
import java.io.ObjectInputStream
import java.io.ObjectOutputStream
import java.io.Serializable

/**
 * Handles one-time board calibration:
 * 1. Detects 7×7 inner chessboard corners automatically (OpenCV findChessboardCorners)
 * 2. Falls back to manual 4-corner tap if automatic detection fails
 * 3. Computes a perspective transform matrix M (→ 800×800 px)
 * 4. Captures the empty-board reference frame and stores per-cell statistics
 *
 * Calibration data is persisted to a file so the user only needs to calibrate once.
 */
class BoardCalibrator(private val context: Context) {

    // ---------------------------------------------------------------------------
    // Configuration constants
    // ---------------------------------------------------------------------------
    companion object {
        private const val TAG = "BoardCalibrator"

        const val WARP_SIZE = 800
        const val CELL_SIZE = WARP_SIZE / 8    // 100 px per cell

        /** 7×7 inner corners on a standard 8×8 chessboard */
        private const val INNER_CORNERS_X = 7
        private const val INNER_CORNERS_Y = 7

        private const val CALIBRATION_FILE = "board_calibration.dat"
    }

    // ---------------------------------------------------------------------------
    // Public state
    // ---------------------------------------------------------------------------

    var isCalibrated = false
        private set

    /** Perspective transform matrix (3×3, CV_64F) */
    private var transformMatrix: Mat? = null

    /** Warped empty-board reference cells, indexed [rank][file] */
    private var refCells: Array<Array<Mat>>? = null

    /** Per-cell mean pixel value in reference (for threshold calculation) */
    private var cellMean: Array<FloatArray>? = null

    /** Per-cell std deviation in reference */
    private var cellStd: Array<FloatArray>? = null

    /**
     * Auto-calibrated threshold per cell: separate values for light and dark squares.
     * A detection score above this means "occupied".
     */
    private var cellThreshold: Array<FloatArray>? = null

    // Manual calibration corners (set from UI taps)
    private val manualCorners = mutableListOf<Point>()
    var onCornerAdded: ((Int) -> Unit)? = null  // callback with count of corners so far

    // ---------------------------------------------------------------------------
    // Init – try to restore persisted calibration
    // ---------------------------------------------------------------------------

    init {
        tryLoadCalibration()
    }

    // ---------------------------------------------------------------------------
    // Automatic calibration
    // ---------------------------------------------------------------------------

    /**
     * Attempt automatic calibration from [frame] (a bitmap from the UVC camera).
     * On success, warps the frame as the empty-board reference and persists.
     *
     * @return true on success, false if findChessboardCorners failed.
     */
    fun calibrateAutomatic(frame: Bitmap): Boolean {
        Log.i(TAG, "Starting automatic calibration (findChessboardCorners)")

        val src = Mat()
        Utils.bitmapToMat(frame, src)

        val gray = Mat()
        Imgproc.cvtColor(src, gray, Imgproc.COLOR_RGBA2GRAY)

        val corners = MatOfPoint2f()
        val patternSize = Size(INNER_CORNERS_X.toDouble(), INNER_CORNERS_Y.toDouble())
        val found = Calib3d.findChessboardCorners(
            gray, patternSize, corners,
            Calib3d.CALIB_CB_ADAPTIVE_THRESH + Calib3d.CALIB_CB_NORMALIZE_IMAGE
        )

        if (!found) {
            Log.w(TAG, "findChessboardCorners failed")
            src.release(); gray.release(); corners.release()
            return false
        }

        // Refine corner positions to sub-pixel accuracy
        val criteria = TermCriteria(
            TermCriteria.EPS + TermCriteria.COUNT, 30, 0.001
        )
        Imgproc.cornerSubPix(gray, corners, Size(11.0, 11.0), Size(-1.0, -1.0), criteria)

        // Derive the 4 outer corners from the 7×7 inner corners
        // corners[0] = top-left inner, corners[48] = bottom-right inner
        // We need to extrapolate outward by one cell
        val pts = corners.toArray()
        val outerCorners = extrapolateOuterCorners(pts)

        Log.i(TAG, "Auto-detected outer corners: ${outerCorners.map { "(${it.x.toInt()},${it.y.toInt()})" }}")

        val success = buildTransformAndReference(outerCorners, src)
        src.release(); gray.release(); corners.release()

        if (success) saveCalibration()
        return success
    }

    // ---------------------------------------------------------------------------
    // Manual calibration (tap mode)
    // ---------------------------------------------------------------------------

    /** Reset manual corner collection */
    fun resetManualCorners() {
        manualCorners.clear()
        Log.d(TAG, "Manual corners reset")
    }

    /**
     * Register a user tap at [x],[y] (in the TextureView's coordinate space,
     * already transformed to image space by the caller).
     *
     * Corners must be added in order: top-left, top-right, bottom-right, bottom-left.
     *
     * @return true when all 4 corners have been collected and calibration was attempted.
     */
    fun addManualCorner(x: Float, y: Float, frame: Bitmap): Boolean {
        if (manualCorners.size >= 4) manualCorners.clear()
        manualCorners.add(Point(x.toDouble(), y.toDouble()))
        Log.d(TAG, "Manual corner ${manualCorners.size}/4: ($x, $y)")
        onCornerAdded?.invoke(manualCorners.size)

        if (manualCorners.size == 4) {
            val src = Mat()
            Utils.bitmapToMat(frame, src)
            val success = buildTransformAndReference(manualCorners.toTypedArray(), src)
            src.release()
            if (success) saveCalibration()
            return success
        }
        return false
    }

    // ---------------------------------------------------------------------------
    // Frame warping (runtime)
    // ---------------------------------------------------------------------------

    /**
     * Warp [frame] using the calibrated perspective transform.
     * Returns an 800×800 grayscale Mat after CLAHE + blur preprocessing.
     * Caller is responsible for releasing the returned Mat.
     *
     * Returns null if not calibrated.
     */
    fun warpFrame(frame: Bitmap): Mat? {
        val M = transformMatrix ?: return null

        val src = Mat()
        Utils.bitmapToMat(frame, src)

        val rgb = Mat()
        Imgproc.cvtColor(src, rgb, Imgproc.COLOR_RGBA2RGB)

        val warped = Mat()
        Imgproc.warpPerspective(rgb, warped, M, Size(WARP_SIZE.toDouble(), WARP_SIZE.toDouble()))

        val gray = Mat()
        Imgproc.cvtColor(warped, gray, Imgproc.COLOR_RGB2GRAY)

        // Apply CLAHE
        val clahe = Mat()
        ImagePreprocessor.applyClahe(gray, clahe)

        // Gaussian blur
        val blurred = Mat()
        ImagePreprocessor.applyGaussianBlur(clahe, blurred)

        src.release(); rgb.release(); warped.release(); gray.release(); clahe.release()
        return blurred
    }

    /**
     * Extract a 100×100 ROI for cell at [rank],[file] (0-indexed, rank 0 = rank 1 of chess).
     * Returns a reference to the sub-matrix — caller should not release it independently
     * if it's a sub-region; clone if needed.
     */
    fun extractCell(warpedMat: Mat, rank: Int, file: Int): Mat {
        val x = file * CELL_SIZE
        val y = (7 - rank) * CELL_SIZE    // flip: rank 7 is at the top of the image
        val roi = Rect(x, y, CELL_SIZE, CELL_SIZE)
        return warpedMat.submat(roi)
    }

    /**
     * Get the per-cell threshold for detection.
     * Returns a conservative default if not calibrated.
     */
    fun getCellThreshold(rank: Int, file: Int): Float {
        return cellThreshold?.get(rank)?.get(file) ?: OccupancyDetector.DEFAULT_THRESHOLD
    }

    fun getRefCell(rank: Int, file: Int): Mat? = refCells?.get(rank)?.get(file)

    // ---------------------------------------------------------------------------
    // Internal: build transform matrix and reference cells
    // ---------------------------------------------------------------------------

    private fun buildTransformAndReference(
        srcCorners: Array<Point>,
        srcMat: Mat
    ): Boolean {
        if (srcCorners.size != 4) {
            Log.e(TAG, "Expected 4 corners, got ${srcCorners.size}")
            return false
        }

        // Order: top-left, top-right, bottom-right, bottom-left
        val srcPts = MatOfPoint2f(*srcCorners)
        val w = WARP_SIZE.toDouble()
        val dstPts = MatOfPoint2f(
            Point(0.0, 0.0),
            Point(w, 0.0),
            Point(w, w),
            Point(0.0, w)
        )

        val M = Imgproc.getPerspectiveTransform(srcPts, dstPts)
        transformMatrix?.release()
        transformMatrix = M

        // Warp the source frame to get the empty-board reference
        val rgb = Mat()
        Imgproc.cvtColor(srcMat, rgb, Imgproc.COLOR_RGBA2RGB)

        val warped = Mat()
        Imgproc.warpPerspective(rgb, warped, M, Size(w, w))

        val gray = Mat()
        Imgproc.cvtColor(warped, gray, Imgproc.COLOR_RGB2GRAY)

        val clahe = Mat()
        ImagePreprocessor.applyClahe(gray, clahe)

        val blurred = Mat()
        ImagePreprocessor.applyGaussianBlur(clahe, blurred)

        // Extract and store reference cells + compute statistics
        val newRefCells = Array(8) { rank -> Array(8) { file -> Mat() } }
        val newMean = Array(8) { FloatArray(8) }
        val newStd = Array(8) { FloatArray(8) }
        val newThresh = Array(8) { FloatArray(8) }

        for (rank in 0 until 8) {
            for (file in 0 until 8) {
                val cell = extractCell(blurred, rank, file).clone()
                newRefCells[rank][file] = cell

                val meanMat = MatOfDouble()
                val stdMat = MatOfDouble()
                Core.meanStdDev(cell, meanMat, stdMat)

                val mean = meanMat.toArray()[0].toFloat()
                val std = stdMat.toArray()[0].toFloat()
                newMean[rank][file] = mean
                newStd[rank][file] = std

                // Adaptive threshold: base + 1 std dev above natural noise
                val isLight = isLightSquare(rank, file)
                newThresh[rank][file] = if (isLight) {
                    OccupancyDetector.BASE_THRESHOLD_LIGHT + std * 0.5f
                } else {
                    OccupancyDetector.BASE_THRESHOLD_DARK + std * 0.5f
                }

                meanMat.release(); stdMat.release()
            }
        }

        // Release old references
        refCells?.forEach { row -> row.forEach { it.release() } }
        refCells = newRefCells
        cellMean = newMean
        cellStd = newStd
        cellThreshold = newThresh

        rgb.release(); warped.release(); gray.release(); clahe.release(); blurred.release()
        srcPts.release(); dstPts.release()

        isCalibrated = true
        Log.i(TAG, "Board calibrated successfully")
        return true
    }

    // ---------------------------------------------------------------------------
    // Corner extrapolation helper
    // ---------------------------------------------------------------------------

    /**
     * Given 7×7 inner corner positions, extrapolate the 4 outer board corners
     * by extending one cell beyond each inner edge corner.
     *
     * Inner corner layout (row-major):
     * [0]         ... [6]       (top row, corners a7-g7 area)
     * ...
     * [42]        ... [48]      (bottom row, corners a2-g2 area)
     */
    private fun extrapolateOuterCorners(pts: Array<Point>): Array<Point> {
        // Top-left inner: pts[0], step right: pts[1]-pts[0], step down: pts[7]-pts[0]
        val topLeft0 = pts[0]
        val topRight0 = pts[INNER_CORNERS_X - 1]
        val bottomLeft0 = pts[(INNER_CORNERS_Y - 1) * INNER_CORNERS_X]
        val bottomRight0 = pts[INNER_CORNERS_X * INNER_CORNERS_Y - 1]

        val stepRight = Point(
            (topRight0.x - topLeft0.x) / (INNER_CORNERS_X - 1),
            (topRight0.y - topLeft0.y) / (INNER_CORNERS_X - 1)
        )
        val stepDown = Point(
            (bottomLeft0.x - topLeft0.x) / (INNER_CORNERS_Y - 1),
            (bottomLeft0.y - topLeft0.y) / (INNER_CORNERS_Y - 1)
        )

        // Outer corners = inner corners ± one step in each direction
        val outerTopLeft = Point(
            topLeft0.x - stepRight.x - stepDown.x,
            topLeft0.y - stepRight.y - stepDown.y
        )
        val outerTopRight = Point(
            topRight0.x + stepRight.x - stepDown.x,
            topRight0.y + stepRight.y - stepDown.y
        )
        val outerBottomRight = Point(
            bottomRight0.x + stepRight.x + stepDown.x,
            bottomRight0.y + stepRight.y + stepDown.y
        )
        val outerBottomLeft = Point(
            bottomLeft0.x - stepRight.x + stepDown.x,
            bottomLeft0.y - stepRight.y + stepDown.y
        )

        return arrayOf(outerTopLeft, outerTopRight, outerBottomRight, outerBottomLeft)
    }

    // ---------------------------------------------------------------------------
    // Persistence
    // ---------------------------------------------------------------------------

    private fun saveCalibration() {
        try {
            val M = transformMatrix ?: return
            val file = File(context.filesDir, CALIBRATION_FILE)
            ObjectOutputStream(file.outputStream()).use { oos ->
                // Save the 3×3 transform matrix as a DoubleArray
                val data = DoubleArray(9)
                M.get(0, 0, data)
                oos.writeObject(CalibrationData(data))
            }
            Log.i(TAG, "Calibration saved to ${file.absolutePath}")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save calibration", e)
        }
    }

    private fun tryLoadCalibration() {
        try {
            val file = File(context.filesDir, CALIBRATION_FILE)
            if (!file.exists()) return

            ObjectInputStream(file.inputStream()).use { ois ->
                val data = ois.readObject() as? CalibrationData ?: return
                val M = Mat(3, 3, CvType.CV_64F)
                M.put(0, 0, *data.matrix)
                transformMatrix = M
                // Note: reference cells are NOT persisted (they require a fresh frame).
                // isCalibrated remains false until the user recalibrates or provides a frame.
                Log.i(TAG, "Transform matrix loaded from disk (reference cells need re-capture)")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not load persisted calibration: ${e.message}")
        }
    }

    // ---------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------

    private fun isLightSquare(rank: Int, file: Int) = (rank + file) % 2 != 0

    data class CalibrationData(val matrix: DoubleArray) : Serializable
}
