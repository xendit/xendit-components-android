package co.xendit.components.data.network.sessionupdate

import co.xendit.components.data.network.repo.session.COMPONENT_VERSION
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.sse.EventSource
import okhttp3.sse.EventSourceListener
import okhttp3.sse.EventSources
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * [SessionStreamSource] backed by okhttp-sse.
 *
 * Unlike the browser's EventSource, okhttp-sse never reconnects by itself;
 * reconnecting is up to [StreamWorker].
 */
internal class OkHttpSessionStreamSource(
  private val baseClientProvider: () -> OkHttpClient,
  private val baseUrlProvider: () -> HttpUrl,
) : SessionStreamSource {

  constructor(
    baseClient: OkHttpClient,
    baseUrlProvider: () -> HttpUrl,
  ) : this({ baseClient }, baseUrlProvider)

  // StreamWorker's watchdog detects silent connections, so don't let OkHttp time out reads.
  private val factory: EventSource.Factory by lazy {
    EventSources.createFactory(
      baseClientProvider().newBuilder().readTimeout(0, TimeUnit.MILLISECONDS).build()
    )
  }

  override fun open(
    sessionAuthKey: String,
    tokenRequestId: String?,
    listener: SessionStreamSource.Listener
  ): SessionStreamSource.Connection {
    val opened = AtomicBoolean(false)
    val canceled = AtomicBoolean(false)
    val eventSource =
      factory.newEventSource(
        buildRequest(baseUrlProvider(), sessionAuthKey, tokenRequestId),
        object : EventSourceListener() {
          override fun onOpen(eventSource: EventSource, response: Response) {
            opened.set(true)
            listener.onOpen()
          }

          override fun onEvent(eventSource: EventSource, id: String?, type: String?, data: String) =
            listener.onEvent(type, data)

          override fun onClosed(eventSource: EventSource) = listener.onClosed()

          override fun onFailure(eventSource: EventSource, t: Throwable?, response: Response?) {
            // okhttp-sse passes the stripped 200 OK response to onFailure on mid-stream I/O errors
            // and cancellations too. Only treat a response as a refusal if the stream never opened
            // and was not locally canceled.
            val refused = !opened.get() && !canceled.get() && response != null
            listener.onFailure(refused = refused)
          }
        }
      )
    return object : SessionStreamSource.Connection {
      override fun cancel() {
        canceled.set(true)
        eventSource.cancel()
      }
    }
  }

  companion object {
    internal fun buildRequest(
      baseUrl: HttpUrl,
      sessionAuthKey: String,
      tokenRequestId: String?,
    ): Request {
      val url =
        baseUrl
          .newBuilder()
          .addPathSegments("api/sessions")
          .addPathSegment(sessionAuthKey)
          .addPathSegment("stream")
          .apply { tokenRequestId?.let { addQueryParameter("token_request_id", it) } }
          .addQueryParameter("components_version", COMPONENT_VERSION)
          .build()
      return Request.Builder()
        .url(url)
        .header("Accept", "text/event-stream")
        // A refused stream falls back to polling silently; don't show a global error.
        .header("HANDLE_ERROR_MANUALLY_HEADER", "true")
        .build()
    }
  }
}
