package co.xendit.components.data.network.sessionupdate

import co.xendit.components.core.CoreSdkComponent
import co.xendit.components.data.model.PollResponse
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class StreamWorkerTest {

  private class FakeConnection : SessionStreamSource.Connection {
    var cancelled = false

    override fun cancel() {
      cancelled = true
    }
  }

  private data class OpenedStream(
    val sessionAuthKey: String,
    val tokenRequestId: String?,
    val listener: SessionStreamSource.Listener,
    val connection: FakeConnection,
  )

  private class FakeSessionStreamSource : SessionStreamSource {
    val opened = mutableListOf<OpenedStream>()

    val latest: OpenedStream
      get() = opened.last()

    override fun open(
      sessionAuthKey: String,
      tokenRequestId: String?,
      listener: SessionStreamSource.Listener,
    ): SessionStreamSource.Connection {
      val conn = FakeConnection()
      opened += OpenedStream(sessionAuthKey, tokenRequestId, listener, conn)
      return conn
    }
  }

  private class FakeFallbackWorker : SessionUpdateWorker {
    var startCount = 0
    var stopCount = 0
    private var running = false

    override fun start() {
      startCount++
      running = true
    }

    override fun stop() {
      stopCount++
      running = false
    }

    override fun isRunning(): Boolean = running
  }

  private fun validPollJson(status: String = "ACTIVE"): String =
    """{"session":{"id":"ps-1","payment_session_id":"ps-1","status":"$status"}}"""

  private fun timeoutErrorJson(): String =
    """{"error_code":"SESSION_STREAM_TIMEOUT","message":"Stream timeout"}"""

  @Test
  fun `delivers update and keeps stream open`() =
    runTest(StandardTestDispatcher()) {
      val source = FakeSessionStreamSource()
      val received = mutableListOf<PollResponse>()
      val fallbacks = mutableListOf<StreamFallbackReason>()
      val fallback = FakeFallbackWorker()

      val worker =
        StreamWorker(
          scope = this,
          source = source,
          gson = CoreSdkComponent.gson,
          sessionAuthKey = "auth-1",
          tokenRequestId = "tok-1",
          onResult = { received += it },
          onFallback = { fallbacks += it },
          pollWorkerFactory = { fallback },
        )

      worker.start()
      runCurrent()
      assertEquals(1, source.opened.size)
      assertEquals("auth-1", source.latest.sessionAuthKey)
      assertEquals("tok-1", source.latest.tokenRequestId)
      assertTrue(worker.isRunning())

      source.latest.listener.onOpen()
      source.latest.listener.onEvent("heartbeat", "")
      source.latest.listener.onEvent("update", validPollJson("PENDING"))
      runCurrent()

      assertEquals(1, received.size)
      assertEquals("ps-1", received.first().session?.id)
      assertFalse(source.latest.connection.cancelled)
      assertTrue(fallbacks.isEmpty())
      assertEquals(0, fallback.startCount)
      assertTrue(worker.isRunning())

      worker.stop()
      runCurrent()
    }

  @Test
  fun `closes after final without fallback`() =
    runTest(StandardTestDispatcher()) {
      val source = FakeSessionStreamSource()
      val received = mutableListOf<PollResponse>()
      val fallbacks = mutableListOf<StreamFallbackReason>()
      val fallback = FakeFallbackWorker()

      val worker =
        StreamWorker(
          scope = this,
          source = source,
          gson = CoreSdkComponent.gson,
          sessionAuthKey = "auth-1",
          tokenRequestId = null,
          onResult = { received += it },
          onFallback = { fallbacks += it },
          pollWorkerFactory = { fallback },
        )

      worker.start()
      runCurrent()
      source.latest.listener.onOpen()
      source.latest.listener.onEvent("final", validPollJson("COMPLETED"))
      runCurrent()

      assertEquals(1, received.size)
      assertTrue(source.latest.connection.cancelled)
      assertFalse(worker.isRunning())

      // Advancing past watchdog must NOT reopen or fall back.
      advanceTimeBy(StreamWorker.WATCHDOG_MS * 2)
      runCurrent()
      assertEquals(1, source.opened.size)
      assertTrue(fallbacks.isEmpty())
      assertEquals(0, fallback.startCount)
    }

  @Test
  fun `ignores heartbeat and unknown events`() =
    runTest(StandardTestDispatcher()) {
      val source = FakeSessionStreamSource()
      val received = mutableListOf<PollResponse>()
      val fallbacks = mutableListOf<StreamFallbackReason>()

      val worker =
        StreamWorker(
          scope = this,
          source = source,
          gson = CoreSdkComponent.gson,
          sessionAuthKey = "auth-1",
          tokenRequestId = null,
          onResult = { received += it },
          onFallback = { fallbacks += it },
          pollWorkerFactory = { FakeFallbackWorker() },
        )

      worker.start()
      runCurrent()
      source.latest.listener.onOpen()
      source.latest.listener.onEvent("heartbeat", "")
      source.latest.listener.onEvent("unknown_event", "not even json")
      source.latest.listener.onEvent(null, "also ignored")
      runCurrent()

      assertTrue(received.isEmpty())
      assertTrue(fallbacks.isEmpty())
      assertFalse(source.latest.connection.cancelled)

      worker.stop()
      runCurrent()
    }

  @Test
  fun `SESSION_STREAM_TIMEOUT reconnects immediately on close and does not count as drop`() =
    runTest(StandardTestDispatcher()) {
      val source = FakeSessionStreamSource()
      val fallbacks = mutableListOf<StreamFallbackReason>()

      val worker =
        StreamWorker(
          scope = this,
          source = source,
          gson = CoreSdkComponent.gson,
          sessionAuthKey = "auth-1",
          tokenRequestId = null,
          onResult = {},
          onFallback = { fallbacks += it },
          pollWorkerFactory = { FakeFallbackWorker() },
        )

      worker.start()
      runCurrent()

      // Repeat 5 times (> MAX_DROPS) to prove timeout closes never increment drops.
      repeat(5) { idx ->
        val current = source.latest
        current.listener.onOpen()
        current.listener.onEvent("error", timeoutErrorJson())
        current.listener.onClosed()
        runCurrent()

        assertTrue(current.connection.cancelled)
        assertEquals(idx + 2, source.opened.size)
        assertTrue(fallbacks.isEmpty())
      }

      worker.stop()
      runCurrent()
    }

  @Test
  fun `tolerates drops below MAX_DROPS and reconnects after RECONNECT_DELAY_MS`() =
    runTest(StandardTestDispatcher()) {
      val source = FakeSessionStreamSource()
      val fallbacks = mutableListOf<StreamFallbackReason>()

      val worker =
        StreamWorker(
          scope = this,
          source = source,
          gson = CoreSdkComponent.gson,
          sessionAuthKey = "auth-1",
          tokenRequestId = null,
          onResult = {},
          onFallback = { fallbacks += it },
          pollWorkerFactory = { FakeFallbackWorker() },
        )

      worker.start()
      runCurrent()
      assertEquals(1, source.opened.size)

      // Drop #1
      source.latest.listener.onFailure(refused = false)
      runCurrent()
      assertTrue(source.opened[0].connection.cancelled)
      assertEquals(1, source.opened.size)

      // Before RECONNECT_DELAY_MS -> still not reconnected
      advanceTimeBy(StreamWorker.RECONNECT_DELAY_MS - 1)
      runCurrent()
      assertEquals(1, source.opened.size)

      // At RECONNECT_DELAY_MS -> reconnects
      advanceTimeBy(1)
      runCurrent()
      assertEquals(2, source.opened.size)
      assertTrue(fallbacks.isEmpty())

      // Drop #2 (clean close without timeout also counts as drop)
      source.latest.listener.onClosed()
      runCurrent()
      advanceTimeBy(StreamWorker.RECONNECT_DELAY_MS)
      runCurrent()
      assertEquals(3, source.opened.size)
      assertTrue(fallbacks.isEmpty())

      worker.stop()
      runCurrent()
    }

  @Test
  fun `heartbeat resets drop count`() =
    runTest(StandardTestDispatcher()) {
      val source = FakeSessionStreamSource()
      val fallbacks = mutableListOf<StreamFallbackReason>()

      val worker =
        StreamWorker(
          scope = this,
          source = source,
          gson = CoreSdkComponent.gson,
          sessionAuthKey = "auth-1",
          tokenRequestId = null,
          onResult = {},
          onFallback = { fallbacks += it },
          pollWorkerFactory = { FakeFallbackWorker() },
        )

      worker.start()
      runCurrent()

      // 2 drops
      repeat(2) {
        source.latest.listener.onFailure(refused = false)
        runCurrent()
        advanceTimeBy(StreamWorker.RECONNECT_DELAY_MS)
        runCurrent()
      }
      assertEquals(3, source.opened.size)
      assertTrue(fallbacks.isEmpty())

      // Heartbeat resets drop counter to 0
      source.latest.listener.onOpen()
      source.latest.listener.onEvent("heartbeat", "")
      runCurrent()

      // Another 2 drops should still be tolerated
      repeat(2) {
        source.latest.listener.onFailure(refused = false)
        runCurrent()
        advanceTimeBy(StreamWorker.RECONNECT_DELAY_MS)
        runCurrent()
      }
      assertEquals(5, source.opened.size)
      assertTrue(fallbacks.isEmpty())

      // 3rd consecutive drop triggers fallback
      source.latest.listener.onFailure(refused = false)
      runCurrent()
      assertEquals(listOf(StreamFallbackReason.TOO_MANY_DROPS), fallbacks)

      worker.stop()
      runCurrent()
    }

  @Test
  fun `healthy stream that goes silent is reopened by watchdog`() =
    runTest(StandardTestDispatcher()) {
      val source = FakeSessionStreamSource()
      val fallbacks = mutableListOf<StreamFallbackReason>()

      val worker =
        StreamWorker(
          scope = this,
          source = source,
          gson = CoreSdkComponent.gson,
          sessionAuthKey = "auth-1",
          tokenRequestId = null,
          onResult = {},
          onFallback = { fallbacks += it },
          pollWorkerFactory = { FakeFallbackWorker() },
        )

      worker.start()
      runCurrent()
      source.latest.listener.onOpen()
      source.latest.listener.onEvent("heartbeat", "")
      runCurrent()

      // Just before watchdog fires -> still same connection
      advanceTimeBy(StreamWorker.WATCHDOG_MS - 1)
      runCurrent()
      assertEquals(1, source.opened.size)

      // At watchdog -> healthy stream is reopened without fallback
      advanceTimeBy(1)
      runCurrent()
      assertTrue(source.opened[0].connection.cancelled)
      assertEquals(2, source.opened.size)
      assertTrue(fallbacks.isEmpty())

      worker.stop()
      runCurrent()
    }

  @Test
  fun `new connection after watchdog reopen needs fresh heartbeat to count as healthy`() =
    runTest(StandardTestDispatcher()) {
      val source = FakeSessionStreamSource()
      val fallbacks = mutableListOf<StreamFallbackReason>()
      val fallback = FakeFallbackWorker()

      val worker =
        StreamWorker(
          scope = this,
          source = source,
          gson = CoreSdkComponent.gson,
          sessionAuthKey = "auth-1",
          tokenRequestId = null,
          onResult = {},
          onFallback = { fallbacks += it },
          pollWorkerFactory = { fallback },
        )

      worker.start()
      runCurrent()
      source.latest.listener.onOpen()
      source.latest.listener.onEvent("heartbeat", "")
      runCurrent()

      // First silence reopens
      advanceTimeBy(StreamWorker.WATCHDOG_MS)
      runCurrent()
      assertEquals(2, source.opened.size)
      assertTrue(fallbacks.isEmpty())

      // Second connection opens but sends NO heartbeat -> watchdog falls back with NO_HEARTBEAT
      source.latest.listener.onOpen()
      runCurrent()
      advanceTimeBy(StreamWorker.WATCHDOG_MS)
      runCurrent()

      assertEquals(listOf(StreamFallbackReason.NO_HEARTBEAT), fallbacks)
      assertEquals(1, fallback.startCount)
      assertTrue(source.opened[1].connection.cancelled)

      worker.stop()
      runCurrent()
    }

  @Test
  fun `3 drops triggers too_many_drops and never streams again`() =
    runTest(StandardTestDispatcher()) {
      val source = FakeSessionStreamSource()
      val fallbacks = mutableListOf<StreamFallbackReason>()
      val fallback = FakeFallbackWorker()

      val worker =
        StreamWorker(
          scope = this,
          source = source,
          gson = CoreSdkComponent.gson,
          sessionAuthKey = "auth-1",
          tokenRequestId = null,
          onResult = {},
          onFallback = { fallbacks += it },
          pollWorkerFactory = { fallback },
        )

      worker.start()
      runCurrent()

      // Drop 1 & 2 reconnect
      repeat(2) {
        source.latest.listener.onFailure(refused = false)
        runCurrent()
        advanceTimeBy(StreamWorker.RECONNECT_DELAY_MS)
        runCurrent()
      }
      assertEquals(3, source.opened.size)

      // Drop 3 -> permanent fallback
      source.latest.listener.onFailure(refused = false)
      runCurrent()

      assertEquals(listOf(StreamFallbackReason.TOO_MANY_DROPS), fallbacks)
      assertEquals(1, fallback.startCount)
      assertTrue(worker.isRunning())

      // Advancing time never opens another stream
      advanceTimeBy(StreamWorker.WATCHDOG_MS * 3)
      runCurrent()
      assertEquals(3, source.opened.size)

      worker.stop()
      runCurrent()
    }

  @Test
  fun `HTTP refusal switches to stream_refused immediately`() =
    runTest(StandardTestDispatcher()) {
      val source = FakeSessionStreamSource()
      val fallbacks = mutableListOf<StreamFallbackReason>()
      val fallback = FakeFallbackWorker()

      val worker =
        StreamWorker(
          scope = this,
          source = source,
          gson = CoreSdkComponent.gson,
          sessionAuthKey = "auth-1",
          tokenRequestId = null,
          onResult = {},
          onFallback = { fallbacks += it },
          pollWorkerFactory = { fallback },
        )

      worker.start()
      runCurrent()
      source.latest.listener.onFailure(refused = true)
      runCurrent()

      assertEquals(listOf(StreamFallbackReason.STREAM_REFUSED), fallbacks)
      assertEquals(1, fallback.startCount)
      assertTrue(source.opened[0].connection.cancelled)

      advanceTimeBy(StreamWorker.WATCHDOG_MS * 2)
      runCurrent()
      assertEquals(1, source.opened.size)

      worker.stop()
      runCurrent()
    }

  @Test
  fun `silent before any heartbeat triggers no_heartbeat`() =
    runTest(StandardTestDispatcher()) {
      val source = FakeSessionStreamSource()
      val fallbacks = mutableListOf<StreamFallbackReason>()
      val fallback = FakeFallbackWorker()

      val worker =
        StreamWorker(
          scope = this,
          source = source,
          gson = CoreSdkComponent.gson,
          sessionAuthKey = "auth-1",
          tokenRequestId = null,
          onResult = {},
          onFallback = { fallbacks += it },
          pollWorkerFactory = { fallback },
        )

      worker.start()
      runCurrent()

      // Never even opens
      advanceTimeBy(StreamWorker.WATCHDOG_MS)
      runCurrent()

      assertEquals(listOf(StreamFallbackReason.NO_HEARTBEAT), fallbacks)
      assertEquals(1, fallback.startCount)
      assertTrue(source.opened[0].connection.cancelled)

      worker.stop()
      runCurrent()
    }

  @Test
  fun `updates without heartbeats do not keep a dropping stream alive`() =
    runTest(StandardTestDispatcher()) {
      val source = FakeSessionStreamSource()
      val received = mutableListOf<PollResponse>()
      val fallbacks = mutableListOf<StreamFallbackReason>()
      val fallback = FakeFallbackWorker()

      val worker =
        StreamWorker(
          scope = this,
          source = source,
          gson = CoreSdkComponent.gson,
          sessionAuthKey = "auth-1",
          tokenRequestId = null,
          onResult = { received += it },
          onFallback = { fallbacks += it },
          pollWorkerFactory = { fallback },
        )

      worker.start()
      runCurrent()

      // Each connection delivers an update (but no heartbeat), then drops.
      repeat(StreamWorker.MAX_DROPS) { attempt ->
        source.latest.listener.onOpen()
        source.latest.listener.onEvent("update", validPollJson("ACTIVE"))
        source.latest.listener.onFailure(refused = false)
        runCurrent()
        if (attempt < StreamWorker.MAX_DROPS - 1) {
          advanceTimeBy(StreamWorker.RECONNECT_DELAY_MS)
          runCurrent()
        }
      }

      assertEquals(StreamWorker.MAX_DROPS, received.size)
      assertEquals(listOf(StreamFallbackReason.TOO_MANY_DROPS), fallbacks)
      assertEquals(1, fallback.startCount)

      worker.stop()
      runCurrent()
    }

  @Test
  fun `non-timeout server error triggers server_error fallback`() =
    runTest(StandardTestDispatcher()) {
      val source = FakeSessionStreamSource()
      val fallbacks = mutableListOf<StreamFallbackReason>()
      val fallback = FakeFallbackWorker()

      val worker =
        StreamWorker(
          scope = this,
          source = source,
          gson = CoreSdkComponent.gson,
          sessionAuthKey = "auth-1",
          tokenRequestId = null,
          onResult = {},
          onFallback = { fallbacks += it },
          pollWorkerFactory = { fallback },
        )

      worker.start()
      runCurrent()
      source.latest.listener.onOpen()
      source.latest.listener.onEvent(
        "error",
        """{"error_code":"INTERNAL_ERROR","message":"boom"}""",
      )
      runCurrent()

      assertEquals(listOf(StreamFallbackReason.SERVER_ERROR), fallbacks)
      assertEquals(1, fallback.startCount)
      assertTrue(source.opened[0].connection.cancelled)

      worker.stop()
      runCurrent()
    }

  @Test
  fun `invalid JSON or missing session triggers invalid_message fallback`() =
    runTest(StandardTestDispatcher()) {
      for (badPayload in listOf("not-json", "", """{"payment_request":null}""")) {
        val source = FakeSessionStreamSource()
        val fallbacks = mutableListOf<StreamFallbackReason>()
        val fallback = FakeFallbackWorker()

        val worker =
          StreamWorker(
            scope = this,
            source = source,
            gson = CoreSdkComponent.gson,
            sessionAuthKey = "auth-1",
            tokenRequestId = null,
            onResult = {},
            onFallback = { fallbacks += it },
            pollWorkerFactory = { fallback },
          )

        worker.start()
        runCurrent()
        source.latest.listener.onOpen()
        source.latest.listener.onEvent("update", badPayload)
        runCurrent()

        assertEquals(
          "Expected INVALID_MESSAGE for payload='$badPayload'",
          listOf(StreamFallbackReason.INVALID_MESSAGE),
          fallbacks,
        )
        assertEquals(1, fallback.startCount)

        worker.stop()
        runCurrent()
      }
    }

  @Test
  fun `stop called from inside onResult cancels connection and does not fall back`() =
    runTest(StandardTestDispatcher()) {
      val source = FakeSessionStreamSource()
      val fallbacks = mutableListOf<StreamFallbackReason>()
      val fallback = FakeFallbackWorker()
      val received = mutableListOf<PollResponse>()
      lateinit var worker: StreamWorker

      worker =
        StreamWorker(
          scope = this,
          source = source,
          gson = CoreSdkComponent.gson,
          sessionAuthKey = "auth-1",
          tokenRequestId = null,
          onResult = {
            received += it
            worker.stop()
          },
          onFallback = { fallbacks += it },
          pollWorkerFactory = { fallback },
        )

      worker.start()
      runCurrent()
      source.latest.listener.onOpen()
      source.latest.listener.onEvent("update", validPollJson("COMPLETED"))
      source.latest.listener.onEvent("update", validPollJson("COMPLETED"))
      runCurrent()

      assertEquals(1, received.size)
      assertTrue(source.latest.connection.cancelled)
      assertFalse(worker.isRunning())

      advanceTimeBy(StreamWorker.WATCHDOG_MS * 2)
      runCurrent()
      assertTrue(fallbacks.isEmpty())
      assertEquals(0, fallback.startCount)
    }

  @Test
  fun `stop right after start does not fall back`() =
    runTest(StandardTestDispatcher()) {
      val source = FakeSessionStreamSource()
      val fallbacks = mutableListOf<StreamFallbackReason>()
      val fallback = FakeFallbackWorker()

      val worker =
        StreamWorker(
          scope = this,
          source = source,
          gson = CoreSdkComponent.gson,
          sessionAuthKey = "auth-1",
          tokenRequestId = null,
          onResult = {},
          onFallback = { fallbacks += it },
          pollWorkerFactory = { fallback },
        )

      worker.start()
      worker.stop()
      runCurrent()

      assertFalse(worker.isRunning())
      assertTrue(source.latest.connection.cancelled)

      advanceTimeBy(StreamWorker.WATCHDOG_MS * 2)
      runCurrent()
      assertTrue(fallbacks.isEmpty())
      assertEquals(0, fallback.startCount)
    }

  @Test
  fun `stop also stops the fallback poller`() =
    runTest(StandardTestDispatcher()) {
      val source = FakeSessionStreamSource()
      val fallback = FakeFallbackWorker()

      val worker =
        StreamWorker(
          scope = this,
          source = source,
          gson = CoreSdkComponent.gson,
          sessionAuthKey = "auth-1",
          tokenRequestId = null,
          onResult = {},
          onFallback = {},
          pollWorkerFactory = { fallback },
        )

      worker.start()
      runCurrent()
      source.latest.listener.onFailure(refused = true)
      runCurrent()

      assertEquals(1, fallback.startCount)
      assertTrue(fallback.isRunning())
      assertTrue(worker.isRunning())

      worker.stop()
      runCurrent()

      assertEquals(1, fallback.stopCount)
      assertFalse(fallback.isRunning())
      assertFalse(worker.isRunning())
    }

  @Test
  fun `exception thrown by onResult is caught and streaming continues`() =
    runTest(StandardTestDispatcher()) {
      val source = FakeSessionStreamSource()
      val fallbacks = mutableListOf<StreamFallbackReason>()
      var callCount = 0

      val worker =
        StreamWorker(
          scope = this,
          source = source,
          gson = CoreSdkComponent.gson,
          sessionAuthKey = "auth-1",
          tokenRequestId = null,
          onResult = {
            callCount++
            if (callCount == 1) throw RuntimeException("callback boom")
          },
          onFallback = { fallbacks += it },
          pollWorkerFactory = { FakeFallbackWorker() },
        )

      worker.start()
      runCurrent()
      source.latest.listener.onOpen()
      source.latest.listener.onEvent("update", validPollJson("ACTIVE"))
      source.latest.listener.onEvent("update", validPollJson("PENDING"))
      runCurrent()

      assertEquals(2, callCount)
      assertTrue(fallbacks.isEmpty())
      assertFalse(source.latest.connection.cancelled)

      worker.stop()
      runCurrent()
    }

  @Test
  fun `events from an old connection are ignored`() =
    runTest(StandardTestDispatcher()) {
      val source = FakeSessionStreamSource()
      val received = mutableListOf<PollResponse>()
      val fallbacks = mutableListOf<StreamFallbackReason>()

      val worker =
        StreamWorker(
          scope = this,
          source = source,
          gson = CoreSdkComponent.gson,
          sessionAuthKey = "auth-1",
          tokenRequestId = null,
          onResult = { received += it },
          onFallback = { fallbacks += it },
          pollWorkerFactory = { FakeFallbackWorker() },
        )

      worker.start()
      runCurrent()
      val firstStream = source.opened[0]

      // Trigger timeout reconnect so a second connection becomes active.
      firstStream.listener.onOpen()
      firstStream.listener.onEvent("error", timeoutErrorJson())
      firstStream.listener.onClosed()
      runCurrent()
      assertEquals(2, source.opened.size)

      // Late signals from the first (stale) connection must be completely ignored.
      firstStream.listener.onEvent("update", validPollJson("COMPLETED"))
      firstStream.listener.onFailure(refused = true)
      firstStream.listener.onClosed()
      runCurrent()

      assertTrue(received.isEmpty())
      assertTrue(fallbacks.isEmpty())
      assertFalse(source.opened[1].connection.cancelled)

      worker.stop()
      runCurrent()
    }

  @Test(expected = IllegalStateException::class)
  fun `start after stop throws IllegalStateException`() =
    runTest(StandardTestDispatcher()) {
      val worker =
        StreamWorker(
          scope = this,
          source = FakeSessionStreamSource(),
          gson = CoreSdkComponent.gson,
          sessionAuthKey = "auth-1",
          tokenRequestId = null,
          onResult = {},
          onFallback = {},
          pollWorkerFactory = { FakeFallbackWorker() },
        )
      worker.start()
      worker.stop()
      worker.start()
    }

  @Test
  fun `stop called inside onFallback does not start fallback poller`() =
    runTest(StandardTestDispatcher()) {
      val source = FakeSessionStreamSource()
      val fallback = FakeFallbackWorker()
      lateinit var worker: StreamWorker

      worker =
        StreamWorker(
          scope = this,
          source = source,
          gson = CoreSdkComponent.gson,
          sessionAuthKey = "auth-1",
          tokenRequestId = null,
          onResult = {},
          onFallback = { worker.stop() },
          pollWorkerFactory = { fallback },
        )

      worker.start()
      runCurrent()
      source.latest.listener.onFailure(refused = true)
      runCurrent()

      assertEquals(0, fallback.startCount)
      assertFalse(worker.isRunning())
    }

  @Test
  fun `SESSION_STREAM_TIMEOUT followed by non-refused failure reconnects immediately without counting as drop`() =
    runTest(StandardTestDispatcher()) {
      val source = FakeSessionStreamSource()
      val fallbacks = mutableListOf<StreamFallbackReason>()

      val worker =
        StreamWorker(
          scope = this,
          source = source,
          gson = CoreSdkComponent.gson,
          sessionAuthKey = "auth-1",
          tokenRequestId = null,
          onResult = {},
          onFallback = { fallbacks += it },
          pollWorkerFactory = { FakeFallbackWorker() },
        )

      worker.start()
      runCurrent()

      repeat(5) { idx ->
        val current = source.latest
        current.listener.onOpen()
        current.listener.onEvent("error", timeoutErrorJson())
        current.listener.onFailure(refused = false)
        runCurrent()

        assertTrue(current.connection.cancelled)
        assertEquals(idx + 2, source.opened.size)
        assertTrue(fallbacks.isEmpty())
      }

      worker.stop()
      runCurrent()
    }

  @Test
  fun `cancelling parent scope cancels active connection and marks worker not running`() =
    runTest(StandardTestDispatcher()) {
      val childScope = CoroutineScope(coroutineContext + Job())
      val source = FakeSessionStreamSource()
      val fallbacks = mutableListOf<StreamFallbackReason>()

      val worker =
        StreamWorker(
          scope = childScope,
          source = source,
          gson = CoreSdkComponent.gson,
          sessionAuthKey = "auth-1",
          tokenRequestId = null,
          onResult = {},
          onFallback = { fallbacks += it },
          pollWorkerFactory = { FakeFallbackWorker() },
        )

      worker.start()
      runCurrent()
      assertEquals(1, source.opened.size)
      assertTrue(worker.isRunning())
      assertFalse(source.latest.connection.cancelled)

      childScope.cancel()
      runCurrent()

      assertTrue(source.latest.connection.cancelled)
      assertFalse(worker.isRunning())
      assertTrue(fallbacks.isEmpty())
    }

  @Test
  fun `start on already cancelled scope does not open a stream`() =
    runTest(StandardTestDispatcher()) {
      val cancelledScope = CoroutineScope(coroutineContext + Job()).apply { cancel() }
      val source = FakeSessionStreamSource()

      val worker =
        StreamWorker(
          scope = cancelledScope,
          source = source,
          gson = CoreSdkComponent.gson,
          sessionAuthKey = "auth-1",
          tokenRequestId = null,
          onResult = {},
          onFallback = {},
          pollWorkerFactory = { FakeFallbackWorker() },
        )

      worker.start()
      runCurrent()

      assertEquals(0, source.opened.size)
      assertFalse(worker.isRunning())
    }
}
