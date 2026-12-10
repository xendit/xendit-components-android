package co.xendit.components.data.network.sessionupdate

import co.xendit.components.data.model.PollResponse

internal typealias OnSessionUpdate = (PollResponse) -> Unit

/** Delivers session updates until [stop] is called. Instances can't be restarted. */
internal interface SessionUpdateWorker {
  fun start()

  fun stop()

  fun isRunning(): Boolean
}

/** Reason [StreamWorker] switched to polling. */
internal enum class StreamFallbackReason {
  /** An update or final message had invalid JSON or no session. */
  INVALID_MESSAGE,
  /** The server sent an error event other than a stream timeout. */
  SERVER_ERROR,
  /** The server answered with an error status or a wrong content type. */
  STREAM_REFUSED,
  /** The connection dropped [StreamWorker.MAX_DROPS] times in a row. */
  TOO_MANY_DROPS,
  /** The watchdog fired before any heartbeat. */
  NO_HEARTBEAT,
}

/** How the latest worker got session updates. */
internal data class SessionUpdateSummary(
  val mode: Mode,
  val fallbackReason: StreamFallbackReason? = null,
) {
  enum class Mode {
    POLL,
    STREAM,
    STREAM_FALLBACK_POLL,
  }
}
