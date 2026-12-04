package co.xendit.components.data.network.sessionupdate

import co.xendit.components.data.network.repo.session.XenditRepository
import com.google.gson.Gson
import kotlinx.coroutines.CoroutineScope

/**
 * Creates a [SessionUpdateWorker] for the current session:
 * - Uses [StreamWorker] when [streamEnabled] is true and we are not returning from a redirect
 *   challenge ([redirectReturn] == false, since SSE only pushes subsequent changes).
 * - Uses [PollWorker] otherwise.
 *
 * Calls [onSummary] with the initial mode, and again if [StreamWorker] falls back to polling.
 */
internal fun createSessionUpdateWorker(
  scope: CoroutineScope,
  repository: XenditRepository,
  streamSource: SessionStreamSource,
  gson: Gson,
  sessionAuthKey: String,
  tokenRequestId: String?,
  streamEnabled: Boolean,
  redirectReturn: Boolean,
  onSummary: (SessionUpdateSummary) -> Unit,
  onResult: OnSessionUpdate,
): SessionUpdateWorker {
  val pollFactory = {
    PollWorker(
      scope = scope,
      repository = repository,
      sessionAuthKey = sessionAuthKey,
      tokenRequestId = tokenRequestId,
      onResult = onResult,
    )
  }
  val useStream = streamEnabled && !redirectReturn
  onSummary(
    SessionUpdateSummary(
      mode = if (useStream) SessionUpdateSummary.Mode.STREAM else SessionUpdateSummary.Mode.POLL
    )
  )
  return if (useStream) {
    StreamWorker(
      scope = scope,
      source = streamSource,
      gson = gson,
      sessionAuthKey = sessionAuthKey,
      tokenRequestId = tokenRequestId,
      onResult = onResult,
      onFallback = { reason ->
        onSummary(
          SessionUpdateSummary(
            mode = SessionUpdateSummary.Mode.STREAM_FALLBACK_POLL,
            fallbackReason = reason,
          )
        )
      },
      pollWorkerFactory = pollFactory,
    )
  } else {
    pollFactory()
  }
}
