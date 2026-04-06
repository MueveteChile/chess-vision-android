package com.muevetechilete.chessvision.vision

import android.graphics.Bitmap
import android.util.Log
import com.muevetechilete.chessvision.util.MatPool
import org.opencv.core.Core
import org.opencv.core.Mat

/**
 * Analyses one warped camera frame and returns an 8×8 occupancy grid.
 *
 * Per-cell pipeline (called every 500 ms during the player's turn):
 * 1. Extract 100×100 ROI
 * 2. Local normalization: (I - mean) / std
 * 3. For dark squares: invert to improve contrast for dark pieces
 * 4. Intensity channel: score_abs = mean(|actual - ref|)
 * 5. Edge channel:      score_edge = mean(|Canny(actual) - Canny(ref)|)
 * 6. Fusion:            score = W_ABS * score_abs + W_EDGE * score_edge
 * 7. Threshold (separate T_light / T_dark per cell)
 * 8. Result: occupied[rank][file] = score > T
 */
class OccupancyDetector(
    private val calibrator: BoardCalibrator,
    private val pool: MatPool = MatPool()
) {

    companion object {
        private const val TAG = "OccupancyDetector"

        // Score fusion weights
        const val W_ABS  = 0.6f
        const val W_EDGE = 0.4f

        // Base thresholds (calibrator adjusts these adaptively per cell)
        const val BASE_THRESHOLD_LIGHT = 18.0f
        const val BASE_THRESHOLD_DARK  = 22.0f
        const val DEFAULT_THRESHOLD    = 20.0f

        const val CELL_SIZE = BoardCalibrator.CELL_SIZE
    }

    // ---------------------------------------------------------------------------
    // Public API
    // ---------------------------------------------------------------------------

    /**
     * Detect occupancy for all 64 squares.
     *
     * @param frame  Latest bitmap from the UVC camera (any resolution)
     * @return 8×8 Boolean array, [rank][file], rank 0 = White's back rank (rank 1)
     */
    fun detect(frame: Bitmap): Array<BooleanArray> {
        val warpedMat = calibrator.warpFrame(frame)
            ?: return Array(8) { BooleanArray(8) }   // not calibrated

        val result = Array(8) { BooleanArray(8) }

        for (rank in 0 until 8) {
            for (file in 0 until 8) {
                result[rank][file] = analyseCell(warpedMat, rank, file)
            }
        }

        warpedMat.release()
        return result
    }

    // ---------------------------------------------------------------------------
    // Per-cell analysis
    // ---------------------------------------------------------------------------

    private fun analyseCell(warpedMat: Mat, rank: Int, file: Int): Boolean {
        val refCell = calibrator.getRefCell(rank, file) ?: return false
        val threshold = calibrator.getCellThreshold(rank, file)
        val isDark = !isLightSquare(rank, file)

        // Extract actual cell ROI
        val actual = calibrator.extractCell(warpedMat, rank, file).clone()

        try {
            // Local normalize both actual and reference
            val actualNorm = pool.acquire(CELL_SIZE, CELL_SIZE)
            val refNorm = pool.acquire(CELL_SIZE, CELL_SIZE)
            ImagePreprocessor.localNormalize(actual, actualNorm)
            ImagePreprocessor.localNormalize(refCell, refNorm)

            // For dark squares, invert to improve dark-piece-on-dark-square contrast
            if (isDark) {
                ImagePreprocessor.invert(actualNorm, actualNorm)
                ImagePreprocessor.invert(refNorm, refNorm)
            }

            // ── Intensity channel ──────────────────────────────────────────────
            val diff = pool.acquire(CELL_SIZE, CELL_SIZE)
            Core.absdiff(actualNorm, refNorm, diff)
            val scoreAbs = Core.mean(diff).`val`[0].toFloat()

            // ── Edge channel ───────────────────────────────────────────────────
            val actualEdge = pool.acquire(CELL_SIZE, CELL_SIZE)
            val refEdge = pool.acquire(CELL_SIZE, CELL_SIZE)
            ImagePreprocessor.autoCanny(actualNorm, actualEdge)
            ImagePreprocessor.autoCanny(refNorm, refEdge)

            val edgeDiff = pool.acquire(CELL_SIZE, CELL_SIZE)
            Core.absdiff(actualEdge, refEdge, edgeDiff)
            val scoreEdge = Core.mean(edgeDiff).`val`[0].toFloat()

            // ── Score fusion ───────────────────────────────────────────────────
            val score = W_ABS * scoreAbs + W_EDGE * scoreEdge
            val occupied = score > threshold

            // Release pooled mats
            pool.release(actualNorm)
            pool.release(refNorm)
            pool.release(diff)
            pool.release(actualEdge)
            pool.release(refEdge)
            pool.release(edgeDiff)

            if (occupied) {
                Log.v(TAG, "r${rank}f${file} OCCUPIED score=${"%.1f".format(score)} (T=$threshold)")
            }

            return occupied
        } finally {
            actual.release()
        }
    }

    private fun isLightSquare(rank: Int, file: Int) = (rank + file) % 2 != 0
}
