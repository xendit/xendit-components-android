package co.xendit.components.data.network.sessionupdate

import co.xendit.components.core.CoreSdkComponent
import co.xendit.components.data.model.PollResponse
import co.xendit.components.data.network.repo.session.XenditRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Response

@OptIn(ExperimentalCoroutinesApi::class)
class SessionUpdateWorkerFactoryTest {

  private class RecordingStreamSource : SessionStreamSource {
    var openCount = 0
    var lastListener: SessionStreamSource.Listener? = null

    override fun open(
      sessionAuthKey: String,
      tokenRequestId: String?,
      listener: SessionStreamSource.Listener,
    ): SessionStreamSource.Connection {
      openCount++
      lastListener = listener
      return object : SessionStreamSource.Connection {
        override fun cancel() = Unit
      }
    }
  }

  @Test
  fun `streamEnabled true and redirectReturn false creates StreamWorker with STREAM summary`() =
    runTest(StandardTestDispatcher()) {
      val summaries = mutableListOf<SessionUpdateSummary>()
      val streamSource = RecordingStreamSource()

      val worker =
        createSessionUpdateWorker(
          scope = this,
          repository = mockk(relaxed = true),
          streamSource = streamSource,
          gson = CoreSdkComponent.gson,
          sessionAuthKey = "auth-1",
          tokenRequestId = null,
          streamEnabled = true,
          redirectReturn = false,
          onSummary = { summaries += it },
          onResult = {},
        )

      assertTrue(worker is StreamWorker)
      assertEquals(listOf(SessionUpdateSummary(SessionUpdateSummary.Mode.STREAM)), summaries)
    }

  @Test
  fun `streamEnabled false creates PollWorker with POLL summary`() =
    runTest(StandardTestDispatcher()) {
      val summaries = mutableListOf<SessionUpdateSummary>()

      val worker =
        createSessionUpdateWorker(
          scope = this,
          repository = mockk(relaxed = true),
          streamSource = RecordingStreamSource(),
          gson = CoreSdkComponent.gson,
          sessionAuthKey = "auth-1",
          tokenRequestId = null,
          streamEnabled = false,
          redirectReturn = false,
          onSummary = { summaries += it },
          onResult = {},
        )

      assertTrue(worker is PollWorker)
      assertEquals(listOf(SessionUpdateSummary(SessionUpdateSummary.Mode.POLL)), summaries)
      assertNull(summaries.first().fallbackReason)
    }

  @Test
  fun `redirectReturn true creates PollWorker even when streamEnabled is true`() =
    runTest(StandardTestDispatcher()) {
      val summaries = mutableListOf<SessionUpdateSummary>()

      val worker =
        createSessionUpdateWorker(
          scope = this,
          repository = mockk(relaxed = true),
          streamSource = RecordingStreamSource(),
          gson = CoreSdkComponent.gson,
          sessionAuthKey = "auth-1",
          tokenRequestId = null,
          streamEnabled = true,
          redirectReturn = true,
          onSummary = { summaries += it },
          onResult = {},
        )

      assertTrue(worker is PollWorker)
      assertEquals(listOf(SessionUpdateSummary(SessionUpdateSummary.Mode.POLL)), summaries)
    }

  @Test
  fun `stream fallback updates summary to STREAM_FALLBACK_POLL and starts polling`() =
    runTest(StandardTestDispatcher()) {
      val repository = mockk<XenditRepository>()
      coEvery { repository.pollSession("auth-1", "tok-1", any()) } returns
        Response.success(PollResponse(null, null, null, null))

      val summaries = mutableListOf<SessionUpdateSummary>()
      val streamSource = RecordingStreamSource()

      val worker =
        createSessionUpdateWorker(
          scope = this,
          repository = repository,
          streamSource = streamSource,
          gson = CoreSdkComponent.gson,
          sessionAuthKey = "auth-1",
          tokenRequestId = "tok-1",
          streamEnabled = true,
          redirectReturn = false,
          onSummary = { summaries += it },
          onResult = {},
        )

      worker.start()
      runCurrent()
      assertEquals(1, streamSource.openCount)

      streamSource.lastListener!!.onFailure(refused = true)
      runCurrent()

      assertEquals(
        listOf(
          SessionUpdateSummary(SessionUpdateSummary.Mode.STREAM),
          SessionUpdateSummary(
            SessionUpdateSummary.Mode.STREAM_FALLBACK_POLL,
            StreamFallbackReason.STREAM_REFUSED,
          ),
        ),
        summaries,
      )
      coVerify(exactly = 1) { repository.pollSession("auth-1", "tok-1", any()) }

      worker.stop()
      runCurrent()
    }
}
