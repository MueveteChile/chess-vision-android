package com.muevetechilete.chessvision.lichess

import android.util.Log
import com.google.gson.Gson
import com.google.gson.JsonSyntaxException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Lichess board API client using OkHttp + Kotlin Coroutines.
 *
 * This provides the equivalent of the Python berserk library but for Android.
 * Key design notes:
 * - Board API is used (not the full bot API) — works for any normal account
 * - NDJSON streaming is handled line-by-line in a Flow
 * - Exponential back-off on stream failure
 * - Supports arbitrary starting positions (initialFen != "startpos") for puzzles
 */
class LichessClient(private val apiToken: String) {

    // ---------------------------------------------------------------------------
    // Configuration constants
    // ---------------------------------------------------------------------------
    companion object {
        private const val TAG = "LichessClient"
        private const val BASE_URL = "https://lichess.org"
        private const val BACKOFF_INITIAL_MS = 1_000L
        private const val BACKOFF_MAX_MS = 30_000L
        private const val BACKOFF_MULTIPLIER = 2.0
    }

    private val gson = Gson()

    private val httpClient = OkHttpClient.Builder()
        .addInterceptor { chain ->
            val request = chain.request().newBuilder()
                .header("Authorization", "Bearer $apiToken")
                .header("Accept", "application/x-ndjson")
                .build()
            chain.proceed(request)
        }
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.SECONDS)   // streaming – no read timeout
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    // ---------------------------------------------------------------------------
    // Public API
    // ---------------------------------------------------------------------------

    /**
     * Fetch the list of games the authenticated user is currently playing.
     * Corresponds to GET /api/account/playing
     */
    suspend fun getActiveGames(): List<PlayingGame> = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("$BASE_URL/api/account/playing")
            .get()
            .build()

        httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                Log.e(TAG, "getActiveGames failed: ${response.code}")
                return@withContext emptyList()
            }
            val body = response.body?.string() ?: return@withContext emptyList()
            try {
                val wrapper = gson.fromJson(body, AccountPlayingResponse::class.java)
                wrapper.nowPlaying
            } catch (e: JsonSyntaxException) {
                Log.e(TAG, "JSON parse error in getActiveGames", e)
                emptyList()
            }
        }
    }

    /**
     * Stream game events for [gameId] as a [Flow] of raw JSON strings (one per line).
     * Reconnects automatically with exponential back-off on failure.
     *
     * Each emitted string is a raw NDJSON line. Callers should parse with
     * [parseStreamEvent] to obtain typed events.
     *
     * The flow completes when the game ends (status != "started") or when
     * the collector cancels.
     */
    fun streamGame(gameId: String): Flow<String> = flow {
        var backoff = BACKOFF_INITIAL_MS
        while (true) {
            try {
                val request = Request.Builder()
                    .url("$BASE_URL/api/board/game/stream/$gameId")
                    .get()
                    .build()

                httpClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        Log.e(TAG, "streamGame HTTP ${response.code} for $gameId")
                        delay(backoff)
                        backoff = (backoff * BACKOFF_MULTIPLIER).toLong().coerceAtMost(BACKOFF_MAX_MS)
                        return@use
                    }
                    // Reset back-off on successful connection
                    backoff = BACKOFF_INITIAL_MS
                    val reader = response.body?.charStream()?.buffered()
                        ?: run {
                            Log.e(TAG, "Empty body in streamGame for $gameId")
                            return@use
                        }

                    reader.useLines { lines ->
                        for (line in lines) {
                            if (line.isBlank()) {
                                // Keep-alive ping — ignore
                                continue
                            }
                            emit(line)

                            // Check if the game has ended so we can stop streaming
                            if (isGameOver(line)) {
                                Log.i(TAG, "Game $gameId over — stopping stream")
                                return@useLines
                            }
                        }
                    }
                }
            } catch (e: IOException) {
                Log.e(TAG, "streamGame IOException for $gameId: ${e.message}")
                delay(backoff)
                backoff = (backoff * BACKOFF_MULTIPLIER).toLong().coerceAtMost(BACKOFF_MAX_MS)
            }
            // If we exit the request block without a "game over", reconnect
            if (backoff >= BACKOFF_MAX_MS) {
                Log.w(TAG, "Stream reconnection back-off at max for $gameId")
            }
        }
    }.flowOn(Dispatchers.IO)

    /**
     * Submit a move for [gameId] in UCI format (e.g. "e2e4", "e1g1" for O-O, "e7e8q").
     * Returns true on success.
     *
     * Corresponds to POST /api/board/game/{id}/move/{move}
     */
    suspend fun makeMove(gameId: String, move: String): Boolean = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("$BASE_URL/api/board/game/$gameId/move/$move")
            .post("".toRequestBody("application/json".toMediaType()))
            .build()

        try {
            httpClient.newCall(request).execute().use { response ->
                if (response.isSuccessful) {
                    Log.i(TAG, "Move $move sent for game $gameId")
                    true
                } else {
                    Log.e(TAG, "makeMove failed: HTTP ${response.code} for $move in $gameId")
                    false
                }
            }
        } catch (e: IOException) {
            Log.e(TAG, "makeMove IOException: ${e.message}", e)
            false
        }
    }

    // ---------------------------------------------------------------------------
    // Parsing helpers
    // ---------------------------------------------------------------------------

    /**
     * Parse a raw NDJSON line into one of the typed event objects.
     * Returns null for unrecognised types or parse errors.
     */
    fun parseStreamEvent(line: String): Any? {
        return try {
            val discriminator = gson.fromJson(line, StreamEvent::class.java)
            when (discriminator.type) {
                "gameFull"  -> gson.fromJson(line, GameFull::class.java)
                "gameState" -> gson.fromJson(line, GameState::class.java)
                "chatLine"  -> gson.fromJson(line, ChatLine::class.java)
                else -> {
                    Log.d(TAG, "Unknown stream event type: ${discriminator.type}")
                    null
                }
            }
        } catch (e: JsonSyntaxException) {
            Log.e(TAG, "Failed to parse stream line: $line", e)
            null
        }
    }

    private fun isGameOver(line: String): Boolean {
        return try {
            val state = gson.fromJson(line, GameState::class.java)
            state.type == "gameState" && state.status != "started"
        } catch (_: JsonSyntaxException) {
            false
        }
    }
}
