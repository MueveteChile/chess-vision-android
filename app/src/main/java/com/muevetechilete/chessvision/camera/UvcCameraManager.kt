package com.muevetechilete.chessvision.camera

import android.content.Context
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.util.Log
import android.view.TextureView
import com.jiangdg.ausbc.MultiCameraClient
import com.jiangdg.ausbc.callback.ICameraStateCallBack
import com.jiangdg.ausbc.callback.IPreviewDataCallBack
import com.jiangdg.ausbc.camera.CameraUVC
import com.jiangdg.ausbc.camera.bean.CameraRequest
import java.util.concurrent.atomic.AtomicReference

/**
 * Manages the UVC (USB Video Class) webcam connected via USB-C hub.
 *
 * Uses the AndroidUSBCamera (jiangdongguo/AndroidUSBCamera libausbc) library.
 *
 * Key responsibilities:
 * - Open/close the UVC camera at 1280×720 (720p)
 * - Provide [getLatestFrame] for on-demand snapshot (thread-safe, no accumulation)
 * - Display preview in a [TextureView] during calibration
 * - Forward camera state events to the service
 *
 * Usage:
 * ```
 * val cam = UvcCameraManager(context)
 * cam.attach(textureView)
 * cam.init()          // register USB receiver
 * // camera opens automatically when USB device attaches
 * val bmp = cam.getLatestFrame()
 * cam.destroy()
 * ```
 */
class UvcCameraManager(private val context: Context) {

    // ---------------------------------------------------------------------------
    // Configuration
    // ---------------------------------------------------------------------------
    companion object {
        private const val TAG = "UvcCameraManager"
        const val PREVIEW_WIDTH  = 1280
        const val PREVIEW_HEIGHT = 720
    }

    // ---------------------------------------------------------------------------
    // State
    // ---------------------------------------------------------------------------

    private var multiCameraClient: MultiCameraClient? = null
    private var textureView: TextureView? = null

    /** Latest decoded frame, updated by the preview callback */
    private val latestFrame = AtomicReference<Bitmap?>(null)

    /** Listener for camera connect/disconnect events */
    var onCameraConnected: ((Boolean) -> Unit)? = null

    // ---------------------------------------------------------------------------
    // Lifecycle
    // ---------------------------------------------------------------------------

    /**
     * Attach a [TextureView] to display the camera preview.
     * Must be called before [init].
     */
    fun attach(tv: TextureView) {
        textureView = tv
    }

    /**
     * Initialise the USB camera client (call from Activity.onStart / Service.onCreate).
     */
    fun init() {
        multiCameraClient = MultiCameraClient(context, object : MultiCameraClient.IDeviceConnectCallBack {
            override fun onAttachDev(device: UsbDevice?) {
                Log.i(TAG, "USB device attached: ${device?.deviceName}")
                device?.let { requestOpenCamera(it) }
            }

            override fun onDetachDev(device: UsbDevice?) {
                Log.i(TAG, "USB device detached: ${device?.deviceName}")
                onCameraConnected?.invoke(false)
                latestFrame.getAndSet(null)?.recycle()
            }

            override fun onConnectDev(device: UsbDevice?, ctrlBlock: Any?) {
                Log.i(TAG, "USB device connected: ${device?.deviceName}")
            }

            override fun onDisConnectDev(device: UsbDevice?, ctrlBlock: Any?) {
                Log.i(TAG, "USB device disconnected: ${device?.deviceName}")
                onCameraConnected?.invoke(false)
            }
        })
        multiCameraClient?.register()
        Log.d(TAG, "MultiCameraClient registered")

        // Auto-connect to any already-plugged UVC camera
        getConnectedDevice()?.let { device ->
            Log.i(TAG, "Auto-connecting to ${device.deviceName}")
            requestOpenCamera(device)
        }
    }

    /**
     * Request to open the UVC camera for [device].
     * The library handles USB permission dialogs internally.
     */
    fun requestOpenCamera(device: UsbDevice) {
        val request = buildCameraRequest()
        multiCameraClient?.openCamera(device, getCameraStateCallback(), request)
    }

    /**
     * Close the active camera and release resources.
     */
    fun closeCamera() {
        multiCameraClient?.closeCamera()
        latestFrame.getAndSet(null)?.recycle()
    }

    /**
     * Unregister the camera client (call from Activity.onStop / Service.onDestroy).
     */
    fun destroy() {
        closeCamera()
        multiCameraClient?.unRegister()
        multiCameraClient?.destroy()
        multiCameraClient = null
        Log.d(TAG, "UvcCameraManager destroyed")
    }

    // ---------------------------------------------------------------------------
    // Frame capture
    // ---------------------------------------------------------------------------

    /**
     * Return the most recently captured frame as a [Bitmap], or null if no frame
     * is available yet.
     *
     * Thread-safe.
     */
    fun getLatestFrame(): Bitmap? = latestFrame.get()

    // ---------------------------------------------------------------------------
    // Internal: camera state and frame callbacks
    // ---------------------------------------------------------------------------

    private fun getCameraStateCallback() = object : ICameraStateCallBack {
        override fun onCameraState(
            self: MultiCameraClient.ICamera,
            code: ICameraStateCallBack.State,
            msg: String?
        ) {
            when (code) {
                ICameraStateCallBack.State.OPENED -> {
                    Log.i(TAG, "Camera opened")
                    onCameraConnected?.invoke(true)
                    startPreview(self as? CameraUVC)
                }
                ICameraStateCallBack.State.CLOSED -> {
                    Log.i(TAG, "Camera closed")
                    onCameraConnected?.invoke(false)
                }
                ICameraStateCallBack.State.ERROR -> {
                    Log.e(TAG, "Camera error: $msg")
                    onCameraConnected?.invoke(false)
                }
            }
        }
    }

    private fun startPreview(camera: CameraUVC?) {
        camera ?: return

        // Register a raw frame callback for occupancy detection
        camera.addPreviewDataCallBack(object : IPreviewDataCallBack {
            override fun onPreviewData(
                data: ByteArray?,
                width: Int,
                height: Int,
                format: IPreviewDataCallBack.DataFormat
            ) {
                if (data == null) return
                try {
                    val bmp = decodeToBitmap(data, width, height, format) ?: return
                    val old = latestFrame.getAndSet(bmp)
                    old?.recycle()
                } catch (e: Exception) {
                    Log.w(TAG, "Frame decode error: ${e.message}")
                }
            }
        })

        // Start preview on TextureView if available
        textureView?.let { tv ->
            camera.startPreview(buildCameraRequest(), tv)
        } ?: camera.startPreview(buildCameraRequest(), null)
    }

    private fun decodeToBitmap(
        data: ByteArray,
        width: Int,
        height: Int,
        format: IPreviewDataCallBack.DataFormat
    ): Bitmap? {
        return when (format) {
            IPreviewDataCallBack.DataFormat.NV21 -> {
                // YUV NV21 → ARGB Bitmap
                val yuv = android.graphics.YuvImage(
                    data, PixelFormat.YCbCr_420_SP, width, height, null
                )
                val out = java.io.ByteArrayOutputStream()
                yuv.compressToJpeg(android.graphics.Rect(0, 0, width, height), 90, out)
                val jpg = out.toByteArray()
                android.graphics.BitmapFactory.decodeByteArray(jpg, 0, jpg.size)
            }
            IPreviewDataCallBack.DataFormat.MJPEG -> {
                android.graphics.BitmapFactory.decodeByteArray(data, 0, data.size)
            }
            else -> {
                // For RGB / RGBA formats, create bitmap directly
                val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                bmp.copyPixelsFromBuffer(java.nio.ByteBuffer.wrap(data))
                bmp
            }
        }
    }

    private fun buildCameraRequest() = CameraRequest.CameraRequestBuilder()
        .setPreviewWidth(PREVIEW_WIDTH)
        .setPreviewHeight(PREVIEW_HEIGHT)
        .create()

    // ---------------------------------------------------------------------------
    // USB device enumeration
    // ---------------------------------------------------------------------------

    /**
     * Return the first connected UVC device, or null if none is present.
     */
    fun getConnectedDevice(): UsbDevice? {
        val usbManager = context.getSystemService(Context.USB_SERVICE) as UsbManager
        return usbManager.deviceList.values.firstOrNull { device ->
            device.deviceClass == 0xEF || device.deviceClass == 0x0E ||
                    (0 until device.interfaceCount).any { i ->
                        device.getInterface(i).interfaceClass == 0x0E  // CC_VIDEO
                    }
        }
    }
}

