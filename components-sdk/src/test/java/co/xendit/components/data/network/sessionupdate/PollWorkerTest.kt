package co.xendit.components.data.network.sessionupdate

import co.xendit.components.data.model.PollResponse
import co.xendit.components.data.network.repo.session.XenditRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Response

@OptIn(ExperimentalCoroutinesApi::class)
class PollWorkerTest {

  private fun emptyPollResponse() =
    PollResponse(
      session = null,
      paymentRequest = null,
      paymentToken = null,
      succeededChannel = null,
    )

  @Test
  fun `polls immediately then backs off 3s x1_2 up to 10s cap`() =
    runTest(StandardTestDispatcher()) {
      val repository = mockk<XenditRepository>()
      coEvery { repository.pollSession("auth-1", "tok-1", any()) } returns
        Response.success(emptyPollResponse())

      val received = mutableListOf<PollResponse>()
      val worker =
        PollWorker(
          scope = this,
          repository = repository,
          sessionAuthKey = "auth-1",
          tokenRequestId = "tok-1",
          onResult = { received += it },
        )

      worker.start()
      assertTrue(worker.isRunning())

      // Immediate first poll at t = 0
      runCurrent()
      assertEquals(1, received.size)

      // Expected delays: 3000, 3600, 4320, 5184, 6220, 7464, 8956, 10000, 10000
      val expectedDelays = listOf(3000L, 3600L, 4320L, 5184L, 6220L, 7464L, 8956L, 10000L, 10000L)
      expectedDelays.forEachIndexed { idx, delayMs ->
        val countBefore = idx + 1
        advanceTimeBy(delayMs - 1)
        runCurrent()
        assertEquals("Should not poll before ${delayMs}ms (step $idx)", countBefore, received.size)

        advanceTimeBy(1)
        runCurrent()
        assertEquals("Should poll at ${delayMs}ms (step $idx)", countBefore + 1, received.size)
      }

      worker.stop()
      runCurrent()
      assertFalse(worker.isRunning())
    }

  @Test
  fun `retries on failed HTTP responses and exceptions`() =
    runTest(StandardTestDispatcher()) {
      val repository = mockk<XenditRepository>()
      val errorResponse =
        Response.error<PollResponse>(
          500,
          """{"message":"fail"}""".toResponseBody("application/json".toMediaType()),
        )
      coEvery { repository.pollSession("auth-1", null, any()) } returnsMany
        listOf(errorResponse, Response.success(emptyPollResponse())) andThenThrows
        RuntimeException("network glitch") andThen
        Response.success(emptyPollResponse())

      val received = mutableListOf<PollResponse>()
      val worker =
        PollWorker(
          scope = this,
          repository = repository,
          sessionAuthKey = "auth-1",
          tokenRequestId = null,
          onResult = { received += it },
        )

      worker.start()
      runCurrent()
      // 1st call: 500 error -> not delivered
      assertEquals(0, received.size)

      // 2nd call (+3000ms): success -> delivered
      advanceTimeBy(3000L)
      runCurrent()
      assertEquals(1, received.size)

      // 3rd call (+3600ms): exception -> caught, continues
      advanceTimeBy(3600L)
      runCurrent()
      assertEquals(1, received.size)

      // 4th call (+4320ms): success -> delivered
      advanceTimeBy(4320L)
      runCurrent()
      assertEquals(2, received.size)

      worker.stop()
      runCurrent()
    }

  @Test
  fun `stop cancels loop and prevents further polls`() =
    runTest(StandardTestDispatcher()) {
      val repository = mockk<XenditRepository>()
      coEvery { repository.pollSession("auth-1", null, any()) } returns
        Response.success(emptyPollResponse())

      val received = mutableListOf<PollResponse>()
      val worker =
        PollWorker(
          scope = this,
          repository = repository,
          sessionAuthKey = "auth-1",
          tokenRequestId = null,
          onResult = { received += it },
        )

      worker.start()
      runCurrent()
      assertEquals(1, received.size)

      worker.stop()
      runCurrent()
      assertFalse(worker.isRunning())

      advanceTimeBy(30_000L)
      runCurrent()
      assertEquals(1, received.size)
      coVerify(exactly = 1) { repository.pollSession("auth-1", null, any()) }
    }

  @Test
  fun `stop called inside onResult stops polling immediately`() =
    runTest(StandardTestDispatcher()) {
      val repository = mockk<XenditRepository>()
      coEvery { repository.pollSession("auth-1", null, any()) } returns
        Response.success(emptyPollResponse())

      lateinit var worker: PollWorker
      var deliveries = 0
      worker =
        PollWorker(
          scope = this,
          repository = repository,
          sessionAuthKey = "auth-1",
          tokenRequestId = null,
          onResult = {
            deliveries++
            worker.stop()
          },
        )

      worker.start()
      runCurrent()
      advanceTimeBy(30_000L)
      runCurrent()

      assertEquals(1, deliveries)
      assertFalse(worker.isRunning())
    }

  @Test
  fun `calling start twice while running does not launch duplicate loops`() =
    runTest(StandardTestDispatcher()) {
      val repository = mockk<XenditRepository>()
      coEvery { repository.pollSession("auth-1", null, any()) } returns
        Response.success(emptyPollResponse())

      val worker =
        PollWorker(
          scope = this,
          repository = repository,
          sessionAuthKey = "auth-1",
          tokenRequestId = null,
          onResult = {},
        )

      worker.start()
      worker.start()
      runCurrent()

      coVerify(exactly = 1) { repository.pollSession("auth-1", null, any()) }

      worker.stop()
      runCurrent()
    }

  @Test(expected = IllegalStateException::class)
  fun `start after stop throws IllegalStateException`() =
    runTest(StandardTestDispatcher()) {
      val worker =
        PollWorker(
          scope = this,
          repository = mockk(relaxed = true),
          sessionAuthKey = "auth-1",
          tokenRequestId = null,
          onResult = {},
        )
      worker.start()
      worker.stop()
      worker.start()
    }

  @Test
  fun `cancelling parent scope marks PollWorker as not running`() =
    runTest(StandardTestDispatcher()) {
      val childScope = CoroutineScope(coroutineContext + Job())
      val repository = mockk<XenditRepository>()
      coEvery { repository.pollSession("auth-1", null, any()) } returns
        Response.success(emptyPollResponse())

      val worker =
        PollWorker(
          scope = childScope,
          repository = repository,
          sessionAuthKey = "auth-1",
          tokenRequestId = null,
          onResult = {},
        )

      worker.start()
      runCurrent()
      assertTrue(worker.isRunning())

      childScope.cancel()
      runCurrent()
      assertFalse(worker.isRunning())
    }
}
