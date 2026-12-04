package co.xendit.components.data.network.sessionupdate

import co.xendit.components.data.network.repo.session.XenditRepository
import co.xendit.components.util.XLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Polls the session status until [stop] is called.
 * Waits [INITIAL_DELAY_MS] after each request, growing by [BACKOFF_FACTOR] up to [MAX_DELAY_MS].
 */
internal class PollWorker(
  private val scope: CoroutineScope,
  private val repository: XenditRepository,
  private val sessionAuthKey: String,
  private val tokenRequestId: String?,
  private val onResult: OnSessionUpdate,
) : SessionUpdateWorker {

  companion object {
    const val INITIAL_DELAY_MS = 3_000L
    const val MAX_DELAY_MS = 10_000L
    const val BACKOFF_FACTOR = 1.2
  }

  private var job: Job? = null
  private var started = false
  private var stopped = false

  override fun start() {
    check(!stopped) {
      "PollWorker has been stopped, make a new instance instead of calling start again"
    }
    if (started) return
    started = true
    job =
      scope.launch {
        var delayMs = INITIAL_DELAY_MS
        while (isActive && !stopped) {
          try {
            val res = repository.pollSession(sessionAuthKey, tokenRequestId)
            val body = res.body()
            if (stopped) return@launch
            if (res.isSuccessful && body != null) {
              onResult(body)
            } else {
              // On unauthorized or errors, just back off and retry
              XLogger.d("Poll error: $res")
            }
          } catch (e: CancellationException) {
            throw e
          } catch (e: Exception) {
            XLogger.e("Polling error: ${e.message}")
          }
          delay(delayMs)
          delayMs = minOf((delayMs * BACKOFF_FACTOR).toLong(), MAX_DELAY_MS)
        }
      }
  }

  override fun isRunning(): Boolean = job?.isActive == true && !stopped

  override fun stop() {
    started = false
    stopped = true
    job?.cancel()
    job = null
  }
}
