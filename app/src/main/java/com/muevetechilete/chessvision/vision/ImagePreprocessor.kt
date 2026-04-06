package com.muevetechilete.chessvision.vision

import android.util.Log
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfDouble
import org.opencv.core.MatOfFloat
import org.opencv.core.MatOfInt
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc

/**
 * Low-level image preprocessing utilities used by the vision pipeline.
 *
 * All methods are stateless — they take input Mats and write to output Mats.
 * Callers are responsible for acquiring/releasing Mats via [MatPool].
 */
object ImagePreprocessor {

    private const val TAG = "ImagePreprocessor"

    // ---------------------------------------------------------------------------
    // Configuration constants
    // ---------------------------------------------------------------------------

    /** CLAHE clip limit for local contrast enhancement */
    const val CLAHE_CLIP_LIMIT = 3.0

    /** CLAHE tile grid size */
    const val CLAHE_TILE_SIZE = 8

    /** Gaussian blur kernel size (must be odd) */
    const val BLUR_KERNEL_SIZE = 5

    /** Auto-Canny sigma: lower = median * (1 - sigma), upper = median * (1 + sigma) */
    const val AUTO_CANNY_SIGMA = 0.33

    // ---------------------------------------------------------------------------
    // Public methods
    // ---------------------------------------------------------------------------

    /**
     * Apply CLAHE (Contrast Limited Adaptive Histogram Equalization) to a grayscale [Mat].
     * Compensates for uneven illumination across the board.
     *
     * @param src  Input grayscale Mat
     * @param dst  Output Mat (same size/type as src)
     */
    fun applyClahe(src: Mat, dst: Mat) {
        val clahe = Imgproc.createCLAHE(
            CLAHE_CLIP_LIMIT,
            Size(CLAHE_TILE_SIZE.toDouble(), CLAHE_TILE_SIZE.toDouble())
        )
        clahe.apply(src, dst)
    }

    /**
     * Apply a Gaussian blur to reduce high-frequency noise.
     *
     * @param src  Input Mat
     * @param dst  Output Mat
     */
    fun applyGaussianBlur(src: Mat, dst: Mat) {
        val ksize = Size(BLUR_KERNEL_SIZE.toDouble(), BLUR_KERNEL_SIZE.toDouble())
        Imgproc.GaussianBlur(src, dst, ksize, 0.0)
    }

    /**
     * Canny edge detection with automatic threshold selection.
     * Thresholds are derived from the median pixel value:
     *   lower = max(0,   median * (1 - sigma))
     *   upper = min(255, median * (1 + sigma))
     *
     * @param src  Grayscale input Mat
     * @param dst  Output edge Mat (CV_8UC1)
     */
    fun autoCanny(src: Mat, dst: Mat) {
        val median = computeMedian(src)
        val lower = maxOf(0.0, median * (1.0 - AUTO_CANNY_SIGMA))
        val upper = minOf(255.0, median * (1.0 + AUTO_CANNY_SIGMA))
        Imgproc.Canny(src, dst, lower, upper)
    }

    /**
     * Compute the pixel-wise negative of a grayscale Mat: `dst = 255 - src`.
     * Used for dark squares to improve contrast when the piece colour is also dark.
     */
    fun invert(src: Mat, dst: Mat) {
        Core.bitwise_not(src, dst)
    }

    /**
     * Local normalization: dst = (src - mean(src)) / std(src), scaled to [0, 255].
     * Removes the DC component (illumination offset) so only local texture matters.
     *
     * @param src    Input grayscale Mat (CV_8UC1)
     * @param dst    Output normalized Mat (CV_8UC1)
     */
    fun localNormalize(src: Mat, dst: Mat) {
        val float32 = Mat()
        src.convertTo(float32, CvType.CV_32F)

        val mean = MatOfDouble()
        val stddev = MatOfDouble()
        Core.meanStdDev(float32, mean, stddev)

        val m = mean.toArray()[0]
        val s = stddev.toArray()[0].coerceAtLeast(1.0)

        // normalized = (I - mean) / std → shift to [0..255]
        Core.subtract(float32, Scalar(m), float32)
        Core.divide(float32, Scalar(s), float32)

        // Map roughly [-3σ, +3σ] to [0, 255]
        Core.add(float32, Scalar(3.0), float32)
        Core.multiply(float32, Scalar(255.0 / 6.0), float32)
        Core.min(float32, Scalar(255.0), float32)
        Core.max(float32, Scalar(0.0), float32)

        float32.convertTo(dst, CvType.CV_8UC1)
        float32.release()
    }

    // ---------------------------------------------------------------------------
    // Internal helpers
    // ---------------------------------------------------------------------------

    private fun computeMedian(mat: Mat): Double {
        val hist = Mat()
        val images = listOf(mat)
        val channels = MatOfInt(0)
        val histSize = MatOfInt(256)
        val ranges = MatOfFloat(0f, 256f)
        Imgproc.calcHist(images, channels, Mat(), hist, histSize, ranges)

        val totalPixels = mat.rows() * mat.cols()
        val half = totalPixels / 2.0
        var cumulative = 0.0
        for (i in 0 until 256) {
            cumulative += hist.get(i, 0)[0]
            if (cumulative >= half) {
                hist.release()
                channels.release()
                histSize.release()
                ranges.release()
                return i.toDouble()
            }
        }
        hist.release()
        channels.release()
        histSize.release()
        ranges.release()
        return 127.0
    }
}
