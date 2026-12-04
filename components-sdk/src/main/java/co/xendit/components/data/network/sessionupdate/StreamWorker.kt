package co.xendit.components.data.network.sessionupdate

import co.xendit.components.data.model.PollResponse
import co.xendit.components.data.model.StreamErrorData
import co.xendit.components.util.XLogger
import com.google.gson.Gson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Streams session updates over SSE (`GET /api/sessions/{key}/stream`) and permanently falls back
 * to polling if the stream cannot be used.
 *
 * Port of web SDK's `StreamWorker` (`stream-worker.ts`). Because okhttp-sse does not reconnect
 * automatically like the browser's `EventSource`, reconnects after `SESSION_STREAM_TIMEOUT` and
 * transient drops are scheduled explicitly here.
 *
 * Listener callbacks may arrive on OkHttp threads; they are forwarded through an unlimited
 * [Channel] consumed by a single coroutine in [scope] so all state transitions are serialized.
 */
internal class StreamWorker(
  private val scope: CoroutineScope,
  private val source: SessionStreamSource,
  private val gson: Gson,
  private val sessionAuthKey: String,
  private val tokenRequestId: String?,
  private val onResult: OnSessionUpdate,
  private val onFallback: (StreamFallbackReason) -> Unit,
  private val pollWorkerFactory: () -> SessionUpdateWorker,
) : SessionUpdateWorker {

  companion object {
    /** 3x the server's 5s heartbeat interval. */
    const val WATCHDOG_MS = 15_000L
    const val MAX_DROPS = 3
    /** Matches the browser EventSource default retry interval. */
    const val RECONNECT_DELAY_MS = 3_000L
    const val STREAM_TIMEOUT_CODE = "SESSION_STREAM_TIMEOUT"
  }

  private sealed interface Signal {
    val gen: Int

    data class Open(override val gen: Int) : Signal

    data class Event(override val gen: Int, val type: String?, val data: String) : Signal

    data class Closed(override val gen: Int) : Signal

    data class Failure(override val gen: Int, val refused: Boolean) : Signal
  }

  private val signals = Channel<Signal>(Channel.UNLIMITED)
  private var connection: SessionStreamSource.Connection? = null
  private var generation = 0
  private var healthy = false
  private var drops = 0
  private var expectingTimeoutClose = false
  private var watchdog: Job? = null
  private var reconnectJob: Job? = null
  private var loop: Job? = null
  private var fallbackWorker: SessionUpdateWorker? = null
  private var fallenBack = false
  private var started = false
  private var stopped = false
  private var finished = false

  override fun start() {
    check(!stopped && !finished) {
      "StreamWorker has been stopped, make a new instance instead of calling start again"
    }
    if (started) return
    started = true
    loop =
      scope
        .launch {
          for (signal in signals) {
            if (signal.gen == generation && !stopped && !finished && !fallenBack) {
              handle(signal)
            }
          }
        }
        .also { loopJob ->
          loopJob.invokeOnCompletion {
            // Ensure the underlying SSE connection and channel are cleaned up if `scope` is
            // cancelled externally without calling stop().
            if (!stopped && !finished && !fallenBack) {
              closeStream()
              signals.close()
            }
          }
        }
    openStream()
  }

  private fun handle(signal: Signal) {
    when (signal) {
      is Signal.Open -> resetWatchdog()
      is Signal.Event -> handleEvent(signal.type, signal.data)
      is Signal.Closed -> {
        if (expectingTimeoutClose) {
          expectingTimeoutClose = false
          reopen()
        } else {
          handleDrop()
        }
      }
      is Signal.Failure -> {
        if (signal.refused) {
          switchToFallback(StreamFallbackReason.STREAM_REFUSED)
        } else if (expectingTimeoutClose) {
          expectingTimeoutClose = false
          reopen()
        } else {
          handleDrop()
        }
      }
    }
  }

  private fun handleEvent(type: String?, data: String) {
    when (type) {
      "heartbeat" -> {
        healthy = true
        drops = 0
        resetWatchdog()
      }
      "update" -> deliver(data, isFinal = false)
      "final" -> deliver(data, isFinal = true)
      "error" -> handleServerError(data)
      else -> Unit // Unknown events are ignored.
    }
  }

  private fun deliver(data: String, isFinal: Boolean) {
    resetWatchdog()
    val response = runCatching { gson.fromJson(data, PollResponse::class.java) }.getOrNull()
    if (response?.session == null) {
      switchToFallback(StreamFallbackReason.INVALID_MESSAGE)
      return
    }
    try {
      onResult(response)
    } catch (e: Exception) {
      XLogger.e("Failed to handle session update", e)
    }
    if (isFinal && !stopped) {
      finished = true
      closeStream()
      loop?.cancel()
      loop = null
      signals.close()
    }
  }

  private fun handleServerError(data: String) {
    val err = runCatching { gson.fromJson(data, StreamErrorData::class.java) }.getOrNull()
    if (err?.errorCode == STREAM_TIMEOUT_CODE) {
      // The server closes the stream right after sending SESSION_STREAM_TIMEOUT; reconnect on close.
      expectingTimeoutClose = true
    } else {
      switchToFallback(StreamFallbackReason.SERVER_ERROR)
    }
  }

  private fun handleDrop() {
    healthy = false
    drops += 1
    if (drops >= MAX_DROPS) {
      switchToFallback(StreamFallbackReason.TOO_MANY_DROPS)
      return
    }
    cancelConnection()
    // Falls back with NO_HEARTBEAT if we fail to reconnect and receive a heartbeat in time.
    resetWatchdog()
    reconnectJob?.cancel()
    reconnectJob =
      scope.launch {
        delay(RECONNECT_DELAY_MS)
        openStream(resetWatchdog = false)
      }
  }

  private fun resetWatchdog() {
    watchdog?.cancel()
    watchdog =
      scope.launch {
        delay(WATCHDOG_MS)
        if (healthy) {
          reopen()
        } else {
          switchToFallback(StreamFallbackReason.NO_HEARTBEAT)
        }
      }
  }

  private fun openStream(resetWatchdog: Boolean = true) {
    if (stopped || finished || fallenBack || !scope.isActive) return
    val gen = ++generation
    healthy = false
    expectingTimeoutClose = false
    val conn =
      source.open(
        sessionAuthKey = sessionAuthKey,
        tokenRequestId = tokenRequestId,
        listener =
          object : SessionStreamSource.Listener {
            override fun onOpen() {
              signals.trySend(Signal.Open(gen))
            }

            override fun onEvent(type: String?, data: String) {
              signals.trySend(Signal.Event(gen, type, data))
            }

            override fun onClosed() {
              signals.trySend(Signal.Closed(gen))
            }

            override fun onFailure(refused: Boolean) {
              signals.trySend(Signal.Failure(gen, refused))
            }
          }
      )
    if (stopped || finished || generation != gen) {
      conn.cancel()
      return
    }
    connection = conn
    if (resetWatchdog) {
      // A request that never responds emits no events; the watchdog catches it.
      resetWatchdog()
    }
  }

  private fun reopen() {
    closeStream()
    openStream()
  }

  private fun switchToFallback(reason: StreamFallbackReason) {
    if (stopped || finished || fallenBack) return
    fallenBack = true
    closeStream()
    loop?.cancel()
    loop = null
    signals.close()
    onFallback(reason)
    if (stopped || !scope.isActive) return
    val fallback = pollWorkerFactory()
    fallbackWorker = fallback
    fallback.start()
  }

  private fun cancelConnection() {
    generation++
    expectingTimeoutClose = false
    connection?.cancel()
    connection = null
  }

  private fun closeStream() {
    watchdog?.cancel()
    watchdog = null
    reconnectJob?.cancel()
    reconnectJob = null
    cancelConnection()
  }

  override fun isRunning(): Boolean =
    fallbackWorker?.isRunning()
      ?: (started && !stopped && !finished && !fallenBack && loop?.isActive == true)

  override fun stop() {
    started = false
    stopped = true
    closeStream()
    loop?.cancel()
    loop = null
    signals.close()
    fallbackWorker?.stop()
  }
}
