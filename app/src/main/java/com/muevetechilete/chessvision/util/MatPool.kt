package com.muevetechilete.chessvision.util

import android.util.Log
import org.opencv.core.CvType
import org.opencv.core.Mat
import java.util.concurrent.ConcurrentLinkedDeque

/**
 * Simple object pool for OpenCV [Mat] instances to avoid repeated allocation/GC
 * in the hot detection loop.
 *
 * Pooled mats are keyed by (rows, cols, type). Mats with different dimensions are
 * never returned to the pool — they are released via Mat.release() instead so that
 * native memory is freed immediately.
 */
class MatPool(private val maxSize: Int = 32) {

    private val pool = ConcurrentLinkedDeque<Mat>()

    /**
     * Acquire a [Mat] of the given dimensions and type.
     * Prefers a pooled instance; allocates a new one if none is available or
     * the pooled one has different dimensions.
     */
    fun acquire(rows: Int, cols: Int, type: Int = CvType.CV_8UC1): Mat {
        // Try to find a matching mat in the pool
        val iterator = pool.iterator()
        while (iterator.hasNext()) {
            val mat = iterator.next()
            if (mat.rows() == rows && mat.cols() == cols && mat.type() == type) {
                iterator.remove()
                return mat
            }
        }
        // None found — allocate a new one
        return Mat(rows, cols, type)
    }

    /**
     * Return a [Mat] to the pool. If the pool is full the mat is released
     * (native memory freed) instead of being pooled.
     */
    fun release(mat: Mat?) {
        if (mat == null || mat.empty()) return
        if (pool.size >= maxSize) {
            mat.release()
            Log.d(TAG, "Pool full, releasing mat ${mat.rows()}x${mat.cols()}")
        } else {
            pool.addFirst(mat)
        }
    }

    /**
     * Release all pooled mats and clear the pool.
     * Call this when the vision pipeline is shut down.
     */
    fun clear() {
        var count = 0
        while (pool.isNotEmpty()) {
            pool.pollFirst()?.release()
            count++
        }
        Log.d(TAG, "MatPool cleared ($count mats released)")
    }

    companion object {
        private const val TAG = "MatPool"
    }
}
