package co.xendit.components.ui

import android.content.Context
import co.xendit.components.core.model.GlobalErrorHandler
import co.xendit.components.data.model.BffExperiments
import co.xendit.components.data.model.BffSession
import co.xendit.components.data.model.BffSessionAllowSavePaymentMethod
import co.xendit.components.data.model.BffSessionType
import co.xendit.components.data.model.PaymentSessionStatus
import co.xendit.components.data.model.PollResponse
import co.xendit.components.data.model.SessionResponse
import co.xendit.components.data.network.repo.session.XenditRepository
import co.xendit.components.data.network.sessionupdate.SessionStreamSource
import co.xendit.components.data.network.sessionupdate.SessionUpdateSummary
import co.xendit.components.data.network.sessionupdate.StreamFallbackReason
import co.xendit.components.telemetry.SessionTelemetry
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import retrofit2.Response
import java.math.BigDecimal

@OptIn(ExperimentalCoroutinesApi::class)
class PaymentViewModelSessionUpdateTest {

  private class FakeStreamSource : SessionStreamSource {
    var openCount = 0
    var cancelledCount = 0
    var lastListener: SessionStreamSource.Listener? = null
    var lastAuthKey: String? = null
    var lastTokenRequestId: String? = null

    override fun open(
      sessionAuthKey: String,
      tokenRequestId: String?,
      listener: SessionStreamSource.Listener,
    ): SessionStreamSource.Connection {
      openCount++
      lastAuthKey = sessionAuthKey
      lastTokenRequestId = tokenRequestId
      lastListener = listener
      return object : SessionStreamSource.Connection {
        override fun cancel() {
          cancelledCount++
        }
      }
    }
  }

  private val testDispatcher = StandardTestDispatcher()
  private lateinit var repository: XenditRepository
  private lateinit var errorHandler: GlobalErrorHandler
  private lateinit var telemetry: SessionTelemetry
  private lateinit var streamSource: FakeStreamSource
  private lateinit var viewModel: PaymentViewModel

  @Before
  fun setUp() {
    Dispatchers.setMain(testDispatcher)
    repository = mockk(relaxed = true)
    errorHandler = GlobalErrorHandler(context = mockk<Context>(relaxed = true))
    telemetry = mockk(relaxed = true)
    streamSource = FakeStreamSource()
    viewModel =
      PaymentViewModel(
        xenditRepository = repository,
        globalErrorHandler = errorHandler,
        telemetry = telemetry,
        sessionStreamSource = streamSource,
      )
  }

  @After
  fun tearDown() {
    if (::viewModel.isInitialized) {
      runCatching { viewModel.wipeAllSensitiveData() }
    }
    Dispatchers.resetMain()
  }

  private fun injectSession(experiments: BffExperiments? = null) {
    val session =
      BffSession(
        id = "ps-1",
        paymentSessionId = "ps-1",
        status = PaymentSessionStatus.ACTIVE,
        sessionType = BffSessionType.PAY,
        allowSavePaymentMethod = BffSessionAllowSavePaymentMethod.DISABLED,
        referenceId = "ref-1",
        currency = "IDR",
        country = "ID",
        amount = BigDecimal.TEN,
        items = emptyList(),
      )
    viewModel.injectSessionState(
      sessionResponse =
        SessionResponse(
          session = session,
          paymentChannels = emptyList(),
          succeededChannel = null,
          experiments = experiments,
        ),
      sessionType = BffSessionType.PAY,
      paymentSessionId = "ps-1",
      sessionAuthKey = "auth-key-1",
      publicKey = "pk-1",
      lastSessionTokenRequestId = "tok-1",
    )
  }

  @Test
  fun `ChallengeCompleted with stream-session enabled streams updates and falls back on refusal`() =
    runTest(testDispatcher) {
      coEvery { repository.pollSession("auth-key-1", "tok-1", any()) } returns
        Response.success(PollResponse(null, null, null, null))
      injectSession(experiments = BffExperiments(streamSession = true))

      viewModel.dispatch(ActionIntent.ChallengeCompleted(forceStart = false))
      runCurrent()

      assertEquals(1, streamSource.openCount)
      assertEquals("auth-key-1", streamSource.lastAuthKey)
      assertEquals("tok-1", streamSource.lastTokenRequestId)
      assertEquals(
        SessionUpdateSummary(SessionUpdateSummary.Mode.STREAM),
        viewModel.sessionUpdateSummary,
      )
      coVerify(exactly = 0) { repository.pollSession(any(), any(), any()) }

      streamSource.lastListener!!.onOpen()
      streamSource.lastListener!!.onEvent(
        "update",
        """{"session":{"id":"ps-1","payment_session_id":"ps-1","status":"PENDING"}}""",
      )
      runCurrent()

      assertEquals(
        PaymentSessionStatus.PENDING,
        viewModel.state.value.pollResponse?.session?.status,
      )

      // Refusal switches to polling and records summary
      streamSource.lastListener!!.onFailure(refused = true)
      runCurrent()

      assertEquals(
        SessionUpdateSummary(
          SessionUpdateSummary.Mode.STREAM_FALLBACK_POLL,
          StreamFallbackReason.STREAM_REFUSED,
        ),
        viewModel.sessionUpdateSummary,
      )
      coVerify(exactly = 1) { repository.pollSession("auth-key-1", "tok-1", any()) }

      viewModel.wipeAllSensitiveData()
      runCurrent()
      assertNull(viewModel.sessionUpdateSummary)
      assertTrue(streamSource.cancelledCount >= 1)
    }

  @Test
  fun `ChallengeCompleted with forceStart uses polling even when stream-session is enabled`() =
    runTest(testDispatcher) {
      coEvery { repository.pollSession("auth-key-1", "tok-1", any()) } returns
        Response.success(PollResponse(null, null, null, null))
      injectSession(experiments = BffExperiments(streamSession = true))

      viewModel.dispatch(ActionIntent.ChallengeCompleted(forceStart = true))
      runCurrent()

      assertEquals(0, streamSource.openCount)
      assertEquals(
        SessionUpdateSummary(SessionUpdateSummary.Mode.POLL),
        viewModel.sessionUpdateSummary,
      )
      coVerify(exactly = 1) { repository.pollSession("auth-key-1", "tok-1", any()) }

      viewModel.wipeAllSensitiveData()
      runCurrent()
    }

  @Test
  fun `ChallengeCompleted without stream-session experiment uses polling`() =
    runTest(testDispatcher) {
      coEvery { repository.pollSession("auth-key-1", "tok-1", any()) } returns
        Response.success(PollResponse(null, null, null, null))
      injectSession(experiments = null)

      viewModel.dispatch(ActionIntent.ChallengeCompleted(forceStart = false))
      runCurrent()

      assertEquals(0, streamSource.openCount)
      assertEquals(
        SessionUpdateSummary(SessionUpdateSummary.Mode.POLL),
        viewModel.sessionUpdateSummary,
      )
      coVerify(exactly = 1) { repository.pollSession("auth-key-1", "tok-1", any()) }

      viewModel.wipeAllSensitiveData()
      runCurrent()
    }
}
