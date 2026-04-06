package com.muevetechilete.chessvision.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import com.muevetechilete.chessvision.MainActivity
import com.muevetechilete.chessvision.R
import com.muevetechilete.chessvision.camera.UvcCameraManager
import com.muevetechilete.chessvision.chess.MoveResolver
import com.muevetechilete.chessvision.lichess.GameFull
import com.muevetechilete.chessvision.lichess.GameState
import com.muevetechilete.chessvision.lichess.LichessClient
import com.muevetechilete.chessvision.vision.BoardCalibrator
import com.muevetechilete.chessvision.vision.OccupancyDetector
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.launch

/**
 * Foreground service that runs the chess move detection loop.
 *
 * State machine:
 *   IDLE → WAITING_FOR_GAME → OPPONENTS_TURN ↔ MY_TURN_WATCHING → MOVE_DETECTED
 *
 * The service binds to [MainActivity] so the UI receives status + move updates.
 * It also broadcasts updates via [Intent] for when the activity is not in the foreground.
 */
class ChessVisionService : Service() {

    // ---------------------------------------------------------------------------
    // Constants
    // ---------------------------------------------------------------------------
    companion object {
        private const val TAG = "ChessVisionService"

        const val CHANNEL_ID = "chess_vision_channel"
        const val NOTIF_ID = 1

        const val ACTION_STATUS_UPDATE = "com.muevetechilete.chessvision.STATUS_UPDATE"
        const val EXTRA_STATUS = "status"
        const val EXTRA_LAST_MOVE = "last_move"
        const val EXTRA_LOG = "log"

        // Intent actions
        const val ACTION_START = "com.muevetechilete.chessvision.START"
        const val ACTION_STOP  = "com.muevetechilete.chessvision.STOP"

        /** Detection polling interval (ms) */
        const val POLL_INTERVAL_MS = 500L
    }

    // ---------------------------------------------------------------------------
    // State
    // ---------------------------------------------------------------------------

    enum class ServiceState {
        IDLE,
        WAITING_FOR_GAME,
        OPPONENTS_TURN,
        MY_TURN_WATCHING,
        MOVE_DETECTED
    }

    private var serviceState = ServiceState.IDLE
    private var lastMove: String = "—"
    private val logLines = ArrayDeque<String>(20)

    // Components (initialised in onCreate)
    private lateinit var cameraManager: UvcCameraManager
    private lateinit var calibrator: BoardCalibrator
    private lateinit var occupancyDetector: OccupancyDetector
    private lateinit var moveResolver: MoveResolver
    private var lichessClient: LichessClient? = null

    // Coroutine scope for all service work
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var gameStreamJob: Job? = null
    private var detectionJob: Job? = null

    // Current game info
    private var currentGameId: String? = null
    private var myColor: String = "white"            // "white" | "black"
    private var currentFen: String = "startpos"
    private var initialFen: String = "startpos"
    private var isMyTurn: Boolean = false

    // Move history
    private val moveHistory = mutableListOf<String>()

    // ---------------------------------------------------------------------------
    // Binder
    // ---------------------------------------------------------------------------

    inner class LocalBinder : Binder() {
        fun getService(): ChessVisionService = this@ChessVisionService
    }

    private val binder = LocalBinder()

    /** Callback to MainActivity — set by activity after binding */
    var uiCallback: ((String, String, String) -> Unit)? = null

    override fun onBind(intent: Intent): IBinder = binder

    // ---------------------------------------------------------------------------
    // Service lifecycle
    // ---------------------------------------------------------------------------

    override fun onCreate() {
        super.onCreate()
        Log.i(TAG, "Service created")

        calibrator = BoardCalibrator(applicationContext)
        cameraManager = UvcCameraManager(applicationContext)
        occupancyDetector = OccupancyDetector(calibrator)
        moveResolver = MoveResolver()

        cameraManager.init()
        cameraManager.onCameraConnected = { connected ->
            appendLog(if (connected) "Camera connected" else "Camera disconnected")
            notifyUpdate()
        }

        // Auto-connect to any already-plugged UVC camera
        cameraManager.getConnectedDevice()?.let { device ->
            Log.i(TAG, "Auto-connecting to ${device.deviceName}")
            cameraManager.requestOpenCamera(device)
        }

        createNotificationChannel()
        startForeground(NOTIF_ID, buildNotification())
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val token = intent.getStringExtra("api_token") ?: ""
                val gameId = intent.getStringExtra("game_id")
                startListening(token, gameId)
            }
            ACTION_STOP -> stopSelf()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        Log.i(TAG, "Service destroyed")
        serviceScope.cancel()
        cameraManager.destroy()
        super.onDestroy()
    }

    // ---------------------------------------------------------------------------
    // Public API (called from bound Activity)
    // ---------------------------------------------------------------------------

    fun startListening(apiToken: String, gameId: String? = null) {
        if (apiToken.isBlank()) {
            appendLog("ERROR: no API token")
            return
        }
        lichessClient = LichessClient(apiToken)
        setServiceState(ServiceState.WAITING_FOR_GAME)
        appendLog("Connecting to Lichess…")

        serviceScope.launch {
            val gid = gameId ?: findActiveGameId()
            if (gid == null) {
                appendLog("No active game found on Lichess")
                setServiceState(ServiceState.IDLE)
                return@launch
            }
            currentGameId = gid
            appendLog("Streaming game $gid")
            startGameStream(gid)
        }
    }

    fun stopListening() {
        gameStreamJob?.cancel()
        detectionJob?.cancel()
        setServiceState(ServiceState.IDLE)
        appendLog("Stopped")
    }

    fun getCalibrator(): BoardCalibrator = calibrator
    fun getCameraManager(): UvcCameraManager = cameraManager
    fun getLastMove(): String = lastMove
    fun getState(): ServiceState = serviceState

    // ---------------------------------------------------------------------------
    // Lichess game stream
    // ---------------------------------------------------------------------------

    private suspend fun findActiveGameId(): String? {
        val client = lichessClient ?: return null
        val games = client.getActiveGames()
        val game = games.firstOrNull()
        if (game == null) {
            Log.w(TAG, "getActiveGames returned empty list")
            return null
        }
        // Store player color from the playing-games endpoint
        myColor = game.color
        Log.i(TAG, "Found active game: ${game.gameId}, playing as $myColor")
        return game.gameId
    }

    private fun startGameStream(gameId: String) {
        gameStreamJob?.cancel()
        gameStreamJob = serviceScope.launch {
            val client = lichessClient ?: return@launch
            client.streamGame(gameId)
                .catch { e ->
                    appendLog("Stream error: ${e.message}")
                    Log.e(TAG, "Stream error", e)
                }
                .collect { line ->
                    handleStreamLine(line)
                }
            appendLog("Game stream ended")
            setServiceState(ServiceState.IDLE)
        }
    }

    private fun handleStreamLine(line: String) {
        val client = lichessClient ?: return
        when (val event = client.parseStreamEvent(line)) {
            is GameFull -> {
                Log.i(TAG, "GameFull received: ${event.id}")
                initialFen = if (event.initialFen == "startpos" || event.initialFen.isNullOrBlank()) {
                    "startpos"
                } else event.initialFen

                // Replay moves to get current FEN
                currentFen = moveResolver.fenAfterMoves(initialFen, event.state.moves)
                isMyTurn = isTurnMine(event.state.moves)
                appendLog("Game started. My color: $myColor. My turn: $isMyTurn")
                updateTurnState()
            }
            is GameState -> {
                Log.d(TAG, "GameState: moves=${event.moves} status=${event.status}")
                if (event.status != "started") {
                    appendLog("Game ended: ${event.status} winner=${event.winner ?: "none"}")
                    setServiceState(ServiceState.IDLE)
                    detectionJob?.cancel()
                    return
                }
                currentFen = moveResolver.fenAfterMoves(initialFen, event.moves)
                isMyTurn = isTurnMine(event.moves)

                // Track opponent's move in log
                val moveParts = event.moves.trim().split(" ")
                if (moveParts.isNotEmpty() && moveParts.last().isNotBlank()) {
                    val lastOpponentMove = moveParts.last()
                    moveHistory.add(lastOpponentMove)
                    if (!isMyTurn) appendLog("Opponent played: $lastOpponentMove")
                }
                updateTurnState()
            }
            else -> { /* ignore chatLine etc */ }
        }
    }

    private fun isTurnMine(movesStr: String): Boolean {
        val moves = movesStr.trim().split(" ").filter { it.isNotBlank() }
        val whiteTurn = moves.size % 2 == 0
        return if (myColor == "white") whiteTurn else !whiteTurn
    }

    private fun updateTurnState() {
        if (isMyTurn) {
            setServiceState(ServiceState.MY_TURN_WATCHING)
            startDetectionLoop()
        } else {
            setServiceState(ServiceState.OPPONENTS_TURN)
            detectionJob?.cancel()
        }
    }

    // ---------------------------------------------------------------------------
    // Detection loop
    // ---------------------------------------------------------------------------

    private fun startDetectionLoop() {
        detectionJob?.cancel()
        detectionJob = serviceScope.launch {
            Log.d(TAG, "Detection loop started")
            var expectedOccupancy = moveResolver.fenToOccupancy(currentFen)
            moveResolver.debounce(null)  // reset debounce

            while (isMyTurn) {
                delay(POLL_INTERVAL_MS)

                val frame = cameraManager.getLatestFrame() ?: continue
                if (!calibrator.isCalibrated) {
                    Log.v(TAG, "Not calibrated yet, skipping detection")
                    continue
                }

                val visualOccupancy = occupancyDetector.detect(frame)

                // Compare with expected
                if (occupancyEqual(expectedOccupancy, visualOccupancy)) {
                    // No change — discard frame
                    continue
                }

                // There is a visual diff — try to find the matching legal move
                val candidate = moveResolver.findMove(expectedOccupancy, visualOccupancy, currentFen)

                // Debounce: require 2 consecutive identical detections
                val confirmed = moveResolver.debounce(candidate)
                if (confirmed != null) {
                    Log.i(TAG, "Confirmed move: $confirmed")
                    sendMove(confirmed)
                    expectedOccupancy = moveResolver.fenToOccupancy(currentFen)
                }
            }
            Log.d(TAG, "Detection loop exited (no longer my turn)")
        }
    }

    private suspend fun sendMove(move: String) {
        val gid = currentGameId ?: return
        val client = lichessClient ?: return

        setServiceState(ServiceState.MOVE_DETECTED)
        lastMove = move
        appendLog("Sending move: $move")

        val success = client.makeMove(gid, move)
        if (success) {
            appendLog("Move sent: $move")
            moveHistory.add(move)
            notifyUpdate()
        } else {
            appendLog("Failed to send move: $move")
            setServiceState(ServiceState.MY_TURN_WATCHING)
        }
    }

    // ---------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------

    private fun occupancyEqual(
        a: Array<BooleanArray>,
        b: Array<BooleanArray>
    ): Boolean {
        for (r in 0 until 8) for (f in 0 until 8) {
            if (a[r][f] != b[r][f]) return false
        }
        return true
    }

    private fun setServiceState(state: ServiceState) {
        serviceState = state
        notifyUpdate()
        updateNotification()
    }

    private fun appendLog(msg: String) {
        Log.i(TAG, msg)
        if (logLines.size >= 20) logLines.removeFirst()
        logLines.addLast(msg)
        notifyUpdate()
    }

    private fun notifyUpdate() {
        val statusText = serviceState.name.replace('_', ' ')
        val logText = logLines.joinToString("\n")
        uiCallback?.invoke(statusText, lastMove, logText)

        val broadcastIntent = Intent(ACTION_STATUS_UPDATE).apply {
            putExtra(EXTRA_STATUS, statusText)
            putExtra(EXTRA_LAST_MOVE, lastMove)
            putExtra(EXTRA_LOG, logText)
        }
        sendBroadcast(broadcastIntent)
    }

    // ---------------------------------------------------------------------------
    // Notification
    // ---------------------------------------------------------------------------

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.channel_description)
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val tapIntent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this, 0, tapIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val contentText = when (serviceState) {
            ServiceState.IDLE -> getString(R.string.status_idle)
            ServiceState.WAITING_FOR_GAME -> getString(R.string.status_waiting_game)
            ServiceState.OPPONENTS_TURN -> getString(R.string.status_opponents_turn)
            ServiceState.MY_TURN_WATCHING -> getString(R.string.status_my_turn)
            ServiceState.MOVE_DETECTED -> "${getString(R.string.status_move_detected)} $lastMove"
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(contentText)
            .setSmallIcon(R.drawable.ic_chess)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun updateNotification() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIF_ID, buildNotification())
    }
}
