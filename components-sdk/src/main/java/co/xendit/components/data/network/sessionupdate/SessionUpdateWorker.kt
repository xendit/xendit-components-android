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
internal enum class StreamFallbackReason(val wire: String) {
  /** An update or final message had invalid JSON or no session. */
  INVALID_MESSAGE("invalid_message"),
  /** The server sent an error event other than a stream timeout. */
  SERVER_ERROR("server_error"),
  /** The server answered with an error status or a wrong content type. */
  STREAM_REFUSED("stream_refused"),
  /** The connection dropped [StreamWorker.MAX_DROPS] times in a row. */
  TOO_MANY_DROPS("too_many_drops"),
  /** The watchdog fired before any heartbeat. */
  NO_HEARTBEAT("no_heartbeat"),
}

/** How the latest worker got session updates. */
internal data class SessionUpdateSummary(
  val mode: Mode,
  val fallbackReason: StreamFallbackReason? = null,
) {
  enum class Mode(val wire: String) {
    POLL("poll"),
    STREAM("stream"),
    STREAM_FALLBACK_POLL("stream_fallback_poll"),
  }
}
