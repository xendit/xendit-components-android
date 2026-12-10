package co.xendit.components.data.network.sessionupdate

import android.content.Context
import co.xendit.components.core.model.GlobalErrorHandler
import co.xendit.components.core.network.interceptor.ErrorInterceptor
import co.xendit.components.data.network.repo.session.COMPONENT_VERSION
import io.mockk.mockk
import io.mockk.spyk
import io.mockk.verify
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class OkHttpSessionStreamSourceTest {

  private val baseUrl = "https://checkout-ui-gateway.xendit.co".toHttpUrl()

  private fun streamingBody(source: Source, contentType: MediaType = "text/event-stream".toMediaType()): ResponseBody =
    object : ResponseBody() {
      override fun contentType(): MediaType = contentType

      override fun contentLength(): Long = -1L

      override fun source(): BufferedSource = source.buffer()
    }

  @Test
  fun `buildRequest builds stream URL with token_request_id, components_version, and SSE headers`() {
    val request =
      OkHttpSessionStreamSource.buildRequest(
        baseUrl = baseUrl,
        sessionAuthKey = "sess_key_123",
        tokenRequestId = "tok_req_456",
      )

    assertEquals("GET", request.method)
    assertEquals(
      listOf("api", "sessions", "sess_key_123", "stream"),
      request.url.pathSegments,
    )
    assertEquals("tok_req_456", request.url.queryParameter("token_request_id"))
    assertEquals(COMPONENT_VERSION, request.url.queryParameter("components_version"))
    assertEquals("text/event-stream", request.header("Accept"))
    assertEquals("true", request.header("HANDLE_ERROR_MANUALLY_HEADER"))
  }

  @Test
  fun `buildRequest omits token_request_id when null`() {
    val request =
      OkHttpSessionStreamSource.buildRequest(
        baseUrl = baseUrl,
        sessionAuthKey = "sess_key_123",
        tokenRequestId = null,
      )

    assertNull(request.url.queryParameter("token_request_id"))
    assertEquals(COMPONENT_VERSION, request.url.queryParameter("components_version"))
  }

  @Test
  fun `buildRequest encodes special characters in sessionAuthKey as a single path segment`() {
    val request =
      OkHttpSessionStreamSource.buildRequest(
        baseUrl = "https://checkout-ui-gateway.xendit.co/prefix/".toHttpUrl(),
        sessionAuthKey = "key/with space",
        tokenRequestId = null,
      )

    assertEquals(
      listOf("prefix", "api", "sessions", "key/with space", "stream"),
      request.url.pathSegments,
    )
    assertEquals(
      "/prefix/api/sessions/key%2Fwith%20space/stream",
      request.url.encodedPath,
    )
  }

  @Test
  fun `open parses SSE events and calls onClosed on clean EOF`() {
    val ssePayload =
      "event: heartbeat\ndata: \n\n" +
        "event: update\ndata: {\"session\":{\"status\":\"PENDING\"}}\n\n" +
        "event: final\ndata: {\"session\":{\"status\":\"COMPLETED\"}}\n\n"

    val client =
      OkHttpClient.Builder()
        .addInterceptor(
          Interceptor { chain ->
            Response.Builder()
              .request(chain.request())
              .protocol(Protocol.HTTP_1_1)
              .code(200)
              .message("OK")
              .body(ssePayload.toResponseBody("text/event-stream".toMediaType()))
              .build()
          }
        )
        .build()

    val source = OkHttpSessionStreamSource({ client }, { baseUrl })
    val openedCount = AtomicInteger(0)
    val events = Collections.synchronizedList(mutableListOf<Pair<String?, String>>())
    val failureRefused = AtomicReference<Boolean?>(null)
    val closedLatch = CountDownLatch(1)

    source.open(
      sessionAuthKey = "sess_1",
      tokenRequestId = null,
      listener =
        object : SessionStreamSource.Listener {
          override fun onOpen() {
            openedCount.incrementAndGet()
          }

          override fun onEvent(type: String?, data: String) {
            events.add(type to data)
          }

          override fun onClosed() {
            closedLatch.countDown()
          }

          override fun onFailure(refused: Boolean) {
            failureRefused.set(refused)
            closedLatch.countDown()
          }
        }
    )

    assertTrue("Timed out waiting for stream close", closedLatch.await(5, TimeUnit.SECONDS))
    assertEquals(1, openedCount.get())
    assertNull(failureRefused.get())
    assertEquals(
      listOf(
        "heartbeat" to "",
        "update" to """{"session":{"status":"PENDING"}}""",
        "final" to """{"session":{"status":"COMPLETED"}}""",
      ),
      events,
    )
  }

  @Test
  fun `open reports refused false on mid-stream IOException after onOpen`() {
    val failingSource =
      object : Source {
        private val initial = Buffer().writeUtf8("event: heartbeat\ndata: \n\n")

        override fun read(sink: Buffer, byteCount: Long): Long {
          if (initial.size > 0L) {
            return initial.read(sink, byteCount)
          }
          throw IOException("connection reset mid-stream")
        }

        override fun timeout(): Timeout = Timeout.NONE

        override fun close() = Unit
      }

    val client =
      OkHttpClient.Builder()
        .addInterceptor(
          Interceptor { chain ->
            Response.Builder()
              .request(chain.request())
              .protocol(Protocol.HTTP_1_1)
              .code(200)
              .message("OK")
              .body(streamingBody(failingSource))
              .build()
          }
        )
        .build()

    val source = OkHttpSessionStreamSource({ client }, { baseUrl })
    val openedCount = AtomicInteger(0)
    val events = Collections.synchronizedList(mutableListOf<Pair<String?, String>>())
    val failureRefused = AtomicReference<Boolean?>(null)
    val doneLatch = CountDownLatch(1)

    source.open(
      sessionAuthKey = "sess_1",
      tokenRequestId = null,
      listener =
        object : SessionStreamSource.Listener {
          override fun onOpen() {
            openedCount.incrementAndGet()
          }

          override fun onEvent(type: String?, data: String) {
            events.add(type to data)
          }

          override fun onClosed() {
            doneLatch.countDown()
          }

          override fun onFailure(refused: Boolean) {
            failureRefused.set(refused)
            doneLatch.countDown()
          }
        }
    )

    assertTrue("Timed out waiting for mid-stream failure", doneLatch.await(5, TimeUnit.SECONDS))
    assertEquals(1, openedCount.get())
    assertEquals(listOf("heartbeat" to ""), events)
    assertEquals(false, failureRefused.get())
  }

  @Test
  fun `open reports refused true on HTTP error response and suppresses ErrorInterceptor`() {
    val errorHandler = spyk(GlobalErrorHandler(mockk<Context>(relaxed = true)))
    val client =
      OkHttpClient.Builder()
        .addInterceptor(ErrorInterceptor(errorHandler))
        .addInterceptor(
          Interceptor { chain ->
            Response.Builder()
              .request(chain.request())
              .protocol(Protocol.HTTP_1_1)
              .code(503)
              .message("Service Unavailable")
              .body("""{"error_code":"UNAVAILABLE","message":"down"}""".toResponseBody("application/json".toMediaType()))
              .build()
          }
        )
        .build()

    val source = OkHttpSessionStreamSource({ client }, { baseUrl })
    val failureRefused = AtomicReference<Boolean?>(null)
    val doneLatch = CountDownLatch(1)

    source.open(
      sessionAuthKey = "sess_1",
      tokenRequestId = null,
      listener =
        object : SessionStreamSource.Listener {
          override fun onOpen() = Unit

          override fun onEvent(type: String?, data: String) = Unit

          override fun onClosed() {
            doneLatch.countDown()
          }

          override fun onFailure(refused: Boolean) {
            failureRefused.set(refused)
            doneLatch.countDown()
          }
        }
    )

    assertTrue("Timed out waiting for HTTP refusal", doneLatch.await(5, TimeUnit.SECONDS))
    assertEquals(true, failureRefused.get())
    verify(exactly = 0) { errorHandler.postError(any(), any()) }
  }

  @Test
  fun `open reports refused true on HTTP 200 with non-SSE content type`() {
    val client =
      OkHttpClient.Builder()
        .addInterceptor(
          Interceptor { chain ->
            Response.Builder()
              .request(chain.request())
              .protocol(Protocol.HTTP_1_1)
              .code(200)
              .message("OK")
              .body("""{"status":"ok"}""".toResponseBody("application/json".toMediaType()))
              .build()
          }
        )
        .build()

    val source = OkHttpSessionStreamSource({ client }, { baseUrl })
    val failureRefused = AtomicReference<Boolean?>(null)
    val doneLatch = CountDownLatch(1)

    source.open(
      sessionAuthKey = "sess_1",
      tokenRequestId = null,
      listener =
        object : SessionStreamSource.Listener {
          override fun onOpen() = Unit

          override fun onEvent(type: String?, data: String) = Unit

          override fun onClosed() {
            doneLatch.countDown()
          }

          override fun onFailure(refused: Boolean) {
            failureRefused.set(refused)
            doneLatch.countDown()
          }
        }
    )

    assertTrue("Timed out waiting for content-type refusal", doneLatch.await(5, TimeUnit.SECONDS))
    assertEquals(true, failureRefused.get())
  }

  @Test
  fun `open reports refused false on network IOException before HTTP response`() {
    val client =
      OkHttpClient.Builder()
        .addInterceptor(
          Interceptor {
            throw IOException("no network")
          }
        )
        .build()

    val source = OkHttpSessionStreamSource({ client }, { baseUrl })
    val failureRefused = AtomicReference<Boolean?>(null)
    val doneLatch = CountDownLatch(1)

    source.open(
      sessionAuthKey = "sess_1",
      tokenRequestId = null,
      listener =
        object : SessionStreamSource.Listener {
          override fun onOpen() = Unit

          override fun onEvent(type: String?, data: String) = Unit

          override fun onClosed() {
            doneLatch.countDown()
          }

          override fun onFailure(refused: Boolean) {
            failureRefused.set(refused)
            doneLatch.countDown()
          }
        }
    )

    assertTrue("Timed out waiting for network failure", doneLatch.await(5, TimeUnit.SECONDS))
    assertEquals(false, failureRefused.get())
  }

  @Test
  fun `open reports refused false when canceled locally`() {
    val releaseRead = CountDownLatch(1)
    val blockingSource =
      object : Source {
        private val initial = Buffer().writeUtf8("event: heartbeat\ndata: \n\n")

        override fun read(sink: Buffer, byteCount: Long): Long {
          if (initial.size > 0L) {
            return initial.read(sink, byteCount)
          }
          releaseRead.await(5, TimeUnit.SECONDS)
          throw IOException("canceled")
        }

        override fun timeout(): Timeout = Timeout.NONE

        override fun close() {
          releaseRead.countDown()
        }
      }

    val client =
      OkHttpClient.Builder()
        .addInterceptor(
          Interceptor { chain ->
            Response.Builder()
              .request(chain.request())
              .protocol(Protocol.HTTP_1_1)
              .code(200)
              .message("OK")
              .body(streamingBody(blockingSource))
              .build()
          }
        )
        .build()

    val source = OkHttpSessionStreamSource({ client }, { baseUrl })
    val heartbeatLatch = CountDownLatch(1)
    val failureRefused = AtomicReference<Boolean?>(null)
    val doneLatch = CountDownLatch(1)

    val connection =
      source.open(
        sessionAuthKey = "sess_1",
        tokenRequestId = null,
        listener =
          object : SessionStreamSource.Listener {
            override fun onOpen() = Unit

            override fun onEvent(type: String?, data: String) {
              if (type == "heartbeat") heartbeatLatch.countDown()
            }

            override fun onClosed() {
              doneLatch.countDown()
            }

            override fun onFailure(refused: Boolean) {
              failureRefused.set(refused)
              doneLatch.countDown()
            }
          }
      )

    assertTrue("Timed out waiting for heartbeat", heartbeatLatch.await(5, TimeUnit.SECONDS))
    connection.cancel()
    releaseRead.countDown()

    assertTrue("Timed out waiting for cancel callback", doneLatch.await(5, TimeUnit.SECONDS))
    assertFalse(failureRefused.get() == true)
  }
}
