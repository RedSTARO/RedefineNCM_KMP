package com.leejlredstar.redefinencm.kmp.data.auth

import com.leejlredstar.redefinencm.kmp.data.provider.MusicProviderId
import com.leejlredstar.redefinencm.kmp.i18n.I18n
import com.leejlredstar.redefinencm.kmp.i18n.LanguageSetting
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The two shared state machines, driven against scripted methods and a fake host. A presenter is
 * only a view over these, so this is where the login page's behaviour is pinned down.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LoginFlowsTest {
    /** The expected copy below is the Chinese, so the test pins it whatever the machine's language. */
    @BeforeTest
    fun showChinese() {
        I18n.apply(LanguageSetting.ZH)
    }

    @AfterTest
    fun followTheSystemAgain() {
        I18n.apply(LanguageSetting.SYSTEM)
    }

    private class FakeHost(
        override val scope: CoroutineScope,
        private val persistOutcome: suspend (String) -> Result<Unit> = { Result.success(Unit) },
    ) : LoginHost {
        override val provider = MusicProviderId.QQ
        override val storedCredential = MutableStateFlow("")
        override val signedIn = MutableStateFlow(false)
        val persisted = mutableListOf<String>()
        var signedInCalls = 0

        override val attempts = LoginAttempts()

        override suspend fun persist(credential: String, allowed: () -> Boolean): Result<Boolean> {
            if (!allowed()) return Result.success(false)
            val outcome = persistOutcome(credential)
            if (outcome.isSuccess) {
                persisted += credential
                storedCredential.value = credential
                signedIn.value = credential.isNotBlank()
            }
            return outcome.map { true }
        }

        override fun onSignedIn(attempt: LoginAttempt) {
            if (attempt.isCurrent) signedInCalls += 1
        }
    }

    private class ScriptedQr(
        answers: List<QrLoginPoll>,
        private val startFailure: String? = null,
        private val pollFailure: Exception? = null,
        override val lifetimeMillis: Long = 60_000L,
    ) : QrLoginMethod {
        override val id = "test.qr"
        override val provider = MusicProviderId.QQ
        override val displayName = "扫码"
        override val scanHint = "scan me"
        override val pollIntervalMillis = 1_000L
        private val answers = ArrayDeque(answers)
        var polls = 0

        override suspend fun start(): QrLoginSession {
            startFailure?.let { throw LoginMethodException(it) }
            return QrLoginSession("t", byteArrayOf(1, 2, 3))
        }

        override suspend fun poll(session: QrLoginSession): QrLoginPoll {
            polls += 1
            pollFailure?.let { throw it }
            return answers.removeFirstOrNull() ?: QrLoginPoll.Waiting()
        }
    }

    private fun TestScope.qrFlow(method: QrLoginMethod, host: FakeHost = FakeHost(this)) =
        QrLoginFlow(method, host, networkDispatcher = StandardTestDispatcher(testScheduler)) to host

    @Test
    fun qrFlowShowsTheCodeThenPersistsOnConfirmation() = runTest {
        val method = ScriptedQr(
            listOf(QrLoginPoll.Waiting(), QrLoginPoll.Scanned, QrLoginPoll.Confirmed("musicid=1; musickey=k")),
        )
        val (flow, host) = qrFlow(method)

        flow.start()
        runCurrent()
        assertContentEquals(byteArrayOf(1, 2, 3), flow.imagePng.value)
        assertFalse(flow.loading.value)
        assertEquals("scan me", flow.status.value)

        advanceTimeBy(2_100)
        runCurrent()
        assertEquals("请在手机上确认登录", flow.status.value)

        advanceUntilIdle()
        assertEquals(listOf("musicid=1; musickey=k"), host.persisted)
        assertTrue(flow.success.value)
        assertEquals(1, host.signedInCalls)
        assertEquals("登录成功", flow.status.value)
        assertEquals(3, method.polls)
    }

    @Test
    fun qrFlowEndsOnExpiredRefusedAndFailedWithoutPersisting() = runTest {
        val expired = qrFlow(ScriptedQr(listOf(QrLoginPoll.Expired)))
        expired.first.start()
        advanceUntilIdle()
        assertTrue(expired.first.expired.value)
        assertEquals("二维码已过期，请重新生成", expired.first.status.value)

        val refused = qrFlow(ScriptedQr(listOf(QrLoginPoll.Refused)))
        refused.first.start()
        advanceUntilIdle()
        assertTrue(refused.first.expired.value)

        val failed = qrFlow(ScriptedQr(listOf(QrLoginPoll.Failed("boom"))))
        failed.first.start()
        advanceUntilIdle()
        assertEquals("boom", failed.first.error.value)
        assertFalse(failed.first.success.value)
        assertNull(failed.first.imagePng.value)
        assertNull(refused.first.imagePng.value)

        assertTrue(expired.second.persisted.isEmpty())
        assertTrue(refused.second.persisted.isEmpty())
        assertTrue(failed.second.persisted.isEmpty())
    }

    @Test
    fun qrFlowSitsThroughUnansweredPollsUntilARunReachesTheLimit() = runTest {
        // Two unanswered, an answer, then three unanswered: only the second run ends the flow.
        val method = ScriptedQr(
            listOf(
                QrLoginPoll.Unanswered,
                QrLoginPoll.Unanswered,
                QrLoginPoll.Waiting(),
                QrLoginPoll.Unanswered,
                QrLoginPoll.Unanswered,
                QrLoginPoll.Unanswered,
            ),
        )
        val (flow, host) = qrFlow(method)

        flow.start()
        runCurrent()
        advanceTimeBy(2_100)
        runCurrent()
        assertEquals("等待服务器响应…", flow.status.value)
        assertEquals("", flow.error.value)

        advanceUntilIdle()
        assertEquals(6, method.polls)
        assertEquals("QQ音乐服务器无响应", flow.error.value)
        assertFalse(flow.success.value)
        assertTrue(host.persisted.isEmpty())
        assertNull(flow.imagePng.value)
    }

    @Test
    fun qrFlowReportsAMethodThatCannotIssueACode() = runTest {
        val (flow, _) = qrFlow(ScriptedQr(emptyList(), startFailure = "nope"))
        flow.start()
        advanceUntilIdle()
        assertEquals("生成二维码失败", flow.status.value)
        assertEquals("nope", flow.error.value)
        assertFalse(flow.loading.value)
        assertNull(flow.imagePng.value)
    }

    @Test
    fun qrFlowExpiresTheCodeOnItsOwnAfterItsLifetime() = runTest {
        val method = ScriptedQr(emptyList(), lifetimeMillis = 3_500)
        val (flow, host) = qrFlow(method)
        flow.start()
        advanceUntilIdle()
        assertTrue(flow.expired.value)
        assertEquals(3, method.polls)
        assertTrue(host.persisted.isEmpty())
    }

    @Test
    fun anApprovedQrFinishesEvenIfDurableSaveOutlastsTheCode() = runTest {
        val release = CompletableDeferred<Unit>()
        val host = FakeHost(this) { release.await(); Result.success(Unit) }
        val (flow, _) = qrFlow(ScriptedQr(listOf(QrLoginPoll.Confirmed("qr")), lifetimeMillis = 1_250), host)
        flow.start()
        advanceTimeBy(3_000)
        assertFalse(flow.expired.value)
        assertFalse(flow.success.value)
        release.complete(Unit)
        advanceUntilIdle()
        assertEquals(listOf("qr"), host.persisted)
        assertTrue(flow.success.value)
        assertEquals(1, host.signedInCalls)
    }

    @Test
    fun pasteSupersedesLateQrAndSmsAnswersOnTheSamePage() = runTest {
        val host = FakeHost(this)
        val smsAnswer = CompletableDeferred<Unit>()
        val qrAnswer = CompletableDeferred<Unit>()
        val qr = object : QrLoginMethod by ScriptedQr(emptyList()) {
            override suspend fun poll(session: QrLoginSession): QrLoginPoll {
                withContext(NonCancellable) { qrAnswer.await() }
                return QrLoginPoll.Confirmed("qr")
            }
        }
        val (flow, _) = qrFlow(qr, host)
        flow.start()
        advanceTimeBy(1_100)
        val (sms, _) = phoneFlow(ScriptedPhone({ PhoneCodeSend.Sent }) { _, _ ->
            withContext(NonCancellable) { smsAnswer.await() }
            PhoneCodeVerify.Confirmed("sms")
        }, host)
        sms.setPhone("12345")
        sms.sendCode()
        runCurrent()
        sms.setCode("1234")
        sms.verify()
        runCurrent()
        val paste = host.attempts.begin()
        assertTrue(host.persist("paste") { paste.isCurrent }.getOrThrow())
        host.onSignedIn(paste)
        smsAnswer.complete(Unit)
        qrAnswer.complete(Unit)
        advanceUntilIdle()
        assertEquals(listOf("paste"), host.persisted)
        assertEquals(1, host.signedInCalls)
        assertFalse(sms.success.value)
        assertFalse(flow.success.value)
    }

    @Test
    fun qrFlowShowsAPersistFailureAndDoesNotFinishThePage() = runTest {
        val host = FakeHost(this) { Result.failure(IllegalStateException("disk")) }
        val (flow, _) = qrFlow(ScriptedQr(listOf(QrLoginPoll.Confirmed("c"))), host)
        flow.start()
        advanceUntilIdle()
        assertEquals("登录状态保存失败", flow.status.value)
        assertEquals(com.leejlredstar.redefinencm.kmp.i18n.strings.credentialSaveFailed, flow.error.value)
        assertEquals(0, host.signedInCalls)
        assertFalse(flow.success.value)
        assertNull(flow.imagePng.value)
    }

    @Test
    fun qrTransportFailureHidesTheDeadCodeAndDoesNotRevealHeaders() = runTest {
        val (flow, _) = qrFlow(ScriptedQr(emptyList(), pollFailure = IllegalArgumentException("Cookie: MUSIC_U=example-secret")))
        flow.start()
        advanceUntilIdle()
        assertNull(flow.imagePng.value)
        assertFalse("example-secret" in flow.error.value)
        assertFalse(flow.loading.value)
        flow.start()
        runCurrent()
        assertContentEquals(byteArrayOf(1, 2, 3), flow.imagePng.value)
        flow.cancel()
    }

    @Test
    fun qrFlowCancelResetsAndStopsPolling() = runTest {
        val method = ScriptedQr(listOf(QrLoginPoll.Waiting(), QrLoginPoll.Confirmed("c")))
        val (flow, host) = qrFlow(method)
        flow.start()
        advanceTimeBy(1_100)
        runCurrent()
        assertEquals(1, method.polls)

        flow.cancel()
        assertNull(flow.imagePng.value)
        assertEquals("点按生成二维码", flow.status.value)
        assertFalse(flow.loading.value)

        advanceUntilIdle()
        assertEquals(1, method.polls)
        assertTrue(host.persisted.isEmpty())
    }

    @Test
    fun anOldSaveFailureCannotOverwriteARefreshedQrCode() = runTest {
        val release = CompletableDeferred<Unit>()
        val host = FakeHost(this) {
            withContext(NonCancellable) { release.await() }
            Result.failure(IllegalStateException("old save failed"))
        }
        val (flow, _) = qrFlow(ScriptedQr(listOf(QrLoginPoll.Confirmed("old"))), host)
        flow.start()
        advanceTimeBy(1_100)
        runCurrent()
        flow.start()
        runCurrent()
        release.complete(Unit)
        runCurrent()
        assertEquals("scan me", flow.status.value)
        assertEquals("", flow.error.value)
        assertContentEquals(byteArrayOf(1, 2, 3), flow.imagePng.value)
        flow.cancel()
    }

    private class ScriptedPhone(
        private val onSend: suspend (String) -> PhoneCodeSend,
        private val onVerify: suspend (String, String) -> PhoneCodeVerify = { _, _ -> PhoneCodeVerify.Confirmed("cred") },
    ) : PhoneCodeLoginMethod {
        override val id = "test.phone"
        override val provider = MusicProviderId.QQ
        override val displayName = "手机"
        override val phoneHint = "hint"
        override val resendIntervalSeconds = 3
        val sent = mutableListOf<String>()

        override suspend fun sendCode(phone: String): PhoneCodeSend {
            sent += phone
            return onSend(phone)
        }

        override suspend fun verify(phone: String, code: String): PhoneCodeVerify = onVerify(phone, code)
    }

    private fun TestScope.phoneFlow(method: PhoneCodeLoginMethod, host: FakeHost = FakeHost(this)) =
        PhoneCodeLoginFlow(method, host, networkDispatcher = StandardTestDispatcher(testScheduler)) to host

    @Test
    fun phoneFlowRejectsAShortNumberWithoutAskingTheProvider() = runTest {
        val method = ScriptedPhone({ PhoneCodeSend.Sent })
        val (flow, _) = phoneFlow(method)
        flow.setPhone("123")
        flow.sendCode()
        advanceUntilIdle()
        assertEquals("请输入正确的手机号", flow.error.value)
        assertTrue(method.sent.isEmpty())
    }

    @Test
    fun repeatedClicksBeforeDispatchSendOnlyOneSms() = runTest {
        val method = ScriptedPhone({ PhoneCodeSend.Sent })
        val (flow, _) = phoneFlow(method)
        flow.setPhone("13800138000")
        flow.sendCode()
        flow.sendCode()
        runCurrent()
        assertEquals(listOf("13800138000"), method.sent)
        flow.cancel()
    }

    @Test
    fun changingTheNumberRequiresANewCode() = runTest {
        val (flow, host) = phoneFlow(ScriptedPhone({ PhoneCodeSend.Sent }))
        flow.setPhone("13800138000")
        flow.sendCode()
        runCurrent()
        flow.setCode("123456")
        flow.setPhone("13900139000")
        flow.verify()
        assertFalse(flow.codeSent.value)
        assertFalse(flow.canVerify)
        assertTrue(host.persisted.isEmpty())
        flow.cancel()
    }

    @Test
    fun leavingTheSmsMethodIgnoresALateAuthorization() = runTest {
        val answer = CompletableDeferred<Unit>()
        val method = ScriptedPhone({ PhoneCodeSend.Sent }, onVerify = { _, _ ->
            withContext(NonCancellable) { answer.await() }
            PhoneCodeVerify.Confirmed("late-credential")
        })
        val (flow, host) = phoneFlow(method)
        flow.setPhone("13800138000")
        flow.sendCode()
        runCurrent()
        flow.setCode("123456")
        flow.verify()
        runCurrent()
        flow.cancel()
        answer.complete(Unit)
        advanceUntilIdle()
        assertTrue(host.persisted.isEmpty())
        assertEquals(0, host.signedInCalls)
        assertFalse(flow.busy.value)
    }

    @Test
    fun phoneFlowSendsDigitsOnlyThenCountsDownBeforeAllowingAResend() = runTest {
        val method = ScriptedPhone({ PhoneCodeSend.Sent })
        val (flow, _) = phoneFlow(method)
        flow.setPhone("138 0013 8000")
        flow.sendCode()
        runCurrent()
        assertEquals(listOf("13800138000"), method.sent)
        assertTrue(flow.codeSent.value)
        assertTrue(flow.message.value.contains("13800138000"))
        assertEquals(3, flow.resendInSeconds.value)
        assertFalse(flow.canSendCode)

        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(2, flow.resendInSeconds.value)

        advanceUntilIdle()
        assertEquals(0, flow.resendInSeconds.value)
        assertTrue(flow.canSendCode)
    }

    @Test
    fun phoneFlowKeepsTheCodeFieldClosedWhenTheProviderWantsACaptcha() = runTest {
        val (flow, _) = phoneFlow(ScriptedPhone({ PhoneCodeSend.Blocked("captcha first") }))
        flow.setPhone("13800138000")
        flow.sendCode()
        advanceUntilIdle()
        assertFalse(flow.codeSent.value)
        assertEquals("captcha first", flow.message.value)
        assertEquals(0, flow.resendInSeconds.value)
        assertFalse(flow.canVerify)
    }

    @Test
    fun phoneFlowShowsASendFailure() = runTest {
        val (flow, _) = phoneFlow(ScriptedPhone({ PhoneCodeSend.Failed("too many") }))
        flow.setPhone("13800138000")
        flow.sendCode()
        advanceUntilIdle()
        assertEquals("too many", flow.error.value)
        assertFalse(flow.codeSent.value)
    }

    @Test
    fun phoneFlowVerifiesTheTypedCodeAndPersists() = runTest {
        val method = ScriptedPhone(
            onSend = { PhoneCodeSend.Sent },
            onVerify = { phone, code -> if (code == "123456") PhoneCodeVerify.Confirmed("cred:$phone") else PhoneCodeVerify.Failed("wrong") },
        )
        val (flow, host) = phoneFlow(method)
        flow.setPhone("13800138000")
        flow.sendCode()
        runCurrent()

        flow.setCode(" 000000 ")
        flow.verify()
        runCurrent()
        assertEquals("wrong", flow.error.value)
        assertTrue(host.persisted.isEmpty())

        flow.setCode("123456")
        flow.verify()
        advanceUntilIdle()
        assertEquals(listOf("cred:13800138000"), host.persisted)
        assertTrue(flow.success.value)
        assertEquals(1, host.signedInCalls)
        assertFalse(flow.canVerify)
    }
}
