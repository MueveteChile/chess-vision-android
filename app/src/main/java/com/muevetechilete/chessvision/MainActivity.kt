package com.muevetechilete.chessvision

import android.Manifest
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.SharedPreferences
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.view.TextureView
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.muevetechilete.chessvision.databinding.ActivityMainBinding
import com.muevetechilete.chessvision.service.ChessVisionService

/**
 * Main entry point UI.
 *
 * The user's workflow:
 * 1. Enter Lichess API token (saved to SharedPreferences)
 * 2. Connect USB-C camera
 * 3. Place the EMPTY board under the camera, tap "Calibrate Board"
 * 4. Place pieces in starting position
 * 5. Tap "Start Game" → app minimises, service runs in background
 * 6. App/browser Lichess is played on the same phone
 *
 * When the service detects a move, the large "last move" text updates
 * even while the service runs in background (via BroadcastReceiver).
 */
class MainActivity : AppCompatActivity(), TextureView.SurfaceTextureListener {

    companion object {
        private const val PREF_FILE = "chess_vision_prefs"
        private const val PREF_TOKEN = "lichess_api_token"
        private const val REQUEST_NOTIFICATION_PERMISSION = 1001
        private const val TAG = "MainActivity"
    }

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: SharedPreferences

    private var chessService: ChessVisionService? = null
    private var serviceBound = false

    private var isManualCalibrationMode = false

    // ---------------------------------------------------------------------------
    // Service connection
    // ---------------------------------------------------------------------------

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val local = (binder as? ChessVisionService.LocalBinder) ?: return
            chessService = local.getService()
            serviceBound = true

            // Register UI callback
            chessService?.uiCallback = { status, lastMove, log ->
                runOnUiThread {
                    binding.tvStatus.text = status
                    binding.tvLastMove.text = lastMove
                    binding.tvLog.text = log
                }
            }

            // Attach camera preview TextureView to service's camera manager
            chessService?.getCameraManager()?.attach(binding.tvCamera)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            chessService = null
            serviceBound = false
        }
    }

    // ---------------------------------------------------------------------------
    // BroadcastReceiver for background updates
    // ---------------------------------------------------------------------------

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != ChessVisionService.ACTION_STATUS_UPDATE) return
            val status = intent.getStringExtra(ChessVisionService.EXTRA_STATUS) ?: return
            val lastMove = intent.getStringExtra(ChessVisionService.EXTRA_LAST_MOVE) ?: "—"
            val log = intent.getStringExtra(ChessVisionService.EXTRA_LOG) ?: ""
            binding.tvStatus.text = status
            binding.tvLastMove.text = lastMove
            binding.tvLog.text = log
        }
    }

    // ---------------------------------------------------------------------------
    // Activity lifecycle
    // ---------------------------------------------------------------------------

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefs = getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE)

        // Restore saved token
        binding.etApiToken.setText(prefs.getString(PREF_TOKEN, ""))

        // Camera preview surface listener
        binding.tvCamera.surfaceTextureListener = this

        setupButtons()

        // Request notification permission on Android 13+
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(
                    this, Manifest.permission.POST_NOTIFICATIONS
                ) != android.content.pm.PackageManager.PERMISSION_GRANTED
            ) {
                ActivityCompat.requestPermissions(
                    this,
                    arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                    REQUEST_NOTIFICATION_PERMISSION
                )
            }
        }
    }

    override fun onStart() {
        super.onStart()
        // Register broadcast receiver
        val filter = IntentFilter(ChessVisionService.ACTION_STATUS_UPDATE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(statusReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(statusReceiver, filter)
        }

        // Bind to service if running
        val bindIntent = Intent(this, ChessVisionService::class.java)
        bindService(bindIntent, serviceConnection, 0)  // don't auto-start
    }

    override fun onStop() {
        super.onStop()
        unregisterReceiver(statusReceiver)
        if (serviceBound) {
            unbindService(serviceConnection)
            serviceBound = false
        }
    }

    // ---------------------------------------------------------------------------
    // TextureView listener (camera preview)
    // ---------------------------------------------------------------------------

    override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
        // Aspect-ratio correction for 16:9 preview
        adjustPreviewAspectRatio(width, height)
    }

    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
        adjustPreviewAspectRatio(width, height)
    }

    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean = true
    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}

    private fun adjustPreviewAspectRatio(viewWidth: Int, viewHeight: Int) {
        val camWidth = 1280f; val camHeight = 720f
        val scaleX = viewWidth / camWidth
        val scaleY = viewHeight / camHeight
        val scale = minOf(scaleX, scaleY)
        val matrix = Matrix()
        matrix.setScale(
            camWidth * scale / viewWidth,
            camHeight * scale / viewHeight,
            viewWidth / 2f,
            viewHeight / 2f
        )
        binding.tvCamera.setTransform(matrix)
    }

    // ---------------------------------------------------------------------------
    // Button setup
    // ---------------------------------------------------------------------------

    private fun setupButtons() {
        binding.btnCalibrate.setOnClickListener {
            handleCalibrate()
        }

        binding.btnStart.setOnClickListener {
            handleStart()
        }

        binding.btnStop.setOnClickListener {
            handleStop()
        }

        // Manual corner tap on camera preview
        binding.tvCamera.setOnTouchListener { _, event ->
            if (isManualCalibrationMode) {
                val service = chessService ?: return@setOnTouchListener false
                val frame = service.getCameraManager().getLatestFrame()
                    ?: return@setOnTouchListener false

                // Map touch coordinates to image coordinates
                val scaleX = 1280f / binding.tvCamera.width
                val scaleY = 720f / binding.tvCamera.height
                val imgX = event.x * scaleX
                val imgY = event.y * scaleY

                val done = service.getCalibrator().addManualCorner(imgX, imgY, frame)
                if (done) {
                    isManualCalibrationMode = false
                    binding.tvTapInstruction.visibility = View.GONE
                    Toast.makeText(this, R.string.calibration_success, Toast.LENGTH_SHORT).show()
                    binding.tvStatus.text = getString(R.string.calibration_success)
                }
                true
            } else false
        }
    }

    private fun handleCalibrate() {
        val service = chessService ?: run {
            // Start service first so camera manager is available
            ensureServiceStarted(prefs.getString(PREF_TOKEN, "") ?: "")
            Toast.makeText(this, "Starting service, please retry calibration…", Toast.LENGTH_SHORT).show()
            return
        }

        binding.tvStatus.text = getString(R.string.status_calibrating)

        val frame = service.getCameraManager().getLatestFrame()
        if (frame == null) {
            Toast.makeText(this, getString(R.string.no_camera), Toast.LENGTH_LONG).show()
            return
        }

        // Try automatic calibration first
        val success = service.getCalibrator().calibrateAutomatic(frame)
        if (success) {
            Toast.makeText(this, getString(R.string.calibration_success), Toast.LENGTH_SHORT).show()
            binding.tvStatus.text = getString(R.string.calibration_success)
        } else {
            // Automatic failed — switch to manual tap mode
            Toast.makeText(this, getString(R.string.calibration_failed), Toast.LENGTH_LONG).show()
            isManualCalibrationMode = true
            binding.tvTapInstruction.visibility = View.VISIBLE
            service.getCalibrator().resetManualCorners()
            service.getCalibrator().onCornerAdded = { count ->
                runOnUiThread {
                    binding.tvStatus.text = "Tap corner $count/4…"
                }
            }
        }
    }

    private fun handleStart() {
        val token = binding.etApiToken.text?.toString()?.trim() ?: ""
        if (token.isBlank()) {
            Toast.makeText(this, getString(R.string.token_missing), Toast.LENGTH_SHORT).show()
            return
        }
        // Save token
        prefs.edit().putString(PREF_TOKEN, token).apply()

        ensureServiceStarted(token)
    }

    private fun handleStop() {
        chessService?.stopListening()
        val stopIntent = Intent(this, ChessVisionService::class.java).apply {
            action = ChessVisionService.ACTION_STOP
        }
        stopService(stopIntent)
        binding.tvStatus.text = getString(R.string.status_idle)
    }

    private fun ensureServiceStarted(apiToken: String) {
        val intent = Intent(this, ChessVisionService::class.java).apply {
            action = ChessVisionService.ACTION_START
            putExtra("api_token", apiToken)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
        bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
    }
}
