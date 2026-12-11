package com.ormo.manager.ui

import com.ormo.manager.auth.LocalPinGateway
import com.ormo.manager.auth.PinGateway
import com.ormo.manager.auth.PinSave
import com.ormo.manager.auth.PinVerification
import com.ormo.manager.domain.MemoryAttemptStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PinViewModelTest {

    private var now = 1_000_000L
    private val vm = PinViewModel(clock = { now })

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private val prompt get() = vm.uiState.value.prompt

    private fun createPin() {
        vm.request()
        vm.submit("2580")
        vm.submit("2580")
        vm.onNoticeShown()
        vm.lock()
    }

    @Test
    fun firstUse_createsPinAfterTypingItTwice() {
        vm.request()
        assertTrue(prompt is PinPrompt.Create)
        vm.submit("2580")
        vm.submit("1111")
        assertEquals("다르면 확인만 다시", PinPrompt.Confirm("2580", errors = 1), prompt)

        vm.submit("2580")

        assertNull(prompt)
        assertTrue(vm.uiState.value.unlocked)
        assertEquals(PinNotice.CREATED, vm.uiState.value.notice)
    }

    @Test
    fun closingWhileCreating_discardsTheDigits() {
        vm.request()
        vm.submit("2580")
        vm.close()
        vm.request()
        assertTrue(prompt is PinPrompt.Create)
    }

    @Test
    fun afterLeaving_asksAgain_andRejectsWrongPin() {
        createPin()
        vm.request()
        vm.submit("0000")
        assertEquals(PinPrompt.Enter(errors = 1), prompt)
        vm.submit("2580")
        assertTrue(vm.uiState.value.unlocked)

        vm.request()
        assertNull("이미 열려 있으면 묻지 않는다", prompt)
    }

    @Test
    fun change_needsCurrentPin_thenNewPinTwice() {
        createPin()
        vm.requestChange()
        vm.submit("0000")
        assertEquals(PinPrompt.ChangeCurrent(errors = 1), prompt)
        vm.submit("2580")
        assertEquals(PinPrompt.ChangeNew(), prompt)
        vm.submit("1357")
        vm.submit("1358")
        assertEquals("다르면 ③만 다시", PinPrompt.ChangeConfirm("1357", errors = 1), prompt)

        vm.submit("1357")

        assertNull(prompt)
        assertEquals(PinNotice.CHANGED, vm.uiState.value.notice)
        assertTrue("바꿔도 매출은 열리지 않는다", !vm.uiState.value.unlocked)
        vm.request()
        vm.submit("2580")
        assertEquals(PinPrompt.Enter(errors = 1), prompt)
        vm.submit("1357")
        assertTrue(vm.uiState.value.unlocked)
    }

    @Test
    fun closingDuringChange_keepsTheOldPin() {
        createPin()
        vm.requestChange()
        vm.submit("2580")
        vm.submit("1357")
        vm.close()

        vm.request()
        vm.submit("2580")

        assertTrue(vm.uiState.value.unlocked)
    }

    @Test
    fun changeBeforeAnyPin_createsOne_withoutUnlocking() {
        vm.requestChange()
        assertTrue(prompt is PinPrompt.Create)
        vm.submit("2580")
        vm.submit("2580")

        assertEquals(PinNotice.CREATED, vm.uiState.value.notice)
        assertTrue(!vm.uiState.value.unlocked)
    }

    @Test
    fun wrongCurrentPin_sharesTheLockWithEntering() {
        createPin()
        vm.requestChange()
        repeat(5) { vm.submit("0000") }
        assertEquals(now + 30_000L, (prompt as PinPrompt.ChangeCurrent).lockedUntil)
        vm.submit("2580")
        assertTrue(prompt is PinPrompt.ChangeCurrent)

        vm.close()
        vm.request()
        assertEquals(now + 30_000L, (prompt as PinPrompt.Enter).lockedUntil)
    }

    @Test
    fun fifthFailure_locksFor30Seconds_evenAfterReopening() {
        createPin()
        vm.request()
        repeat(4) { vm.submit("0000") }
        assertNull((prompt as PinPrompt.Enter).lockedUntil)
        vm.submit("0000")
        assertEquals(now + 30_000L, (prompt as PinPrompt.Enter).lockedUntil)

        vm.close()
        vm.request()
        vm.submit("2580")
        assertTrue("잠금 중에는 맞는 번호도 받지 않는다", !vm.uiState.value.unlocked)

        now += 30_000L
        vm.submit("2580")
        assertTrue(vm.uiState.value.unlocked)
    }

    @Test
    fun lock_survivesRestartingTheApp() {
        val saved = MemoryAttemptStore()
        val gateway = FakeServerPin()
        val first = PinViewModel(gateway, saved) { now }
        first.request()
        repeat(5) { first.submit("0000") }

        val restarted = PinViewModel(gateway, saved) { now }
        restarted.request()
        assertEquals(now + 30_000L, (restarted.uiState.value.prompt as PinPrompt.Enter).lockedUntil)
        restarted.submit("2580")
        assertTrue(!restarted.uiState.value.unlocked)

        // 시계를 뒤로 돌려도 30초보다 길어지지 않는다.
        now -= 3_600_000L
        restarted.close()
        restarted.request()
        assertEquals(now + 30_000L, (restarted.uiState.value.prompt as PinPrompt.Enter).lockedUntil)
        now += 30_000L
        restarted.submit("2580")
        assertTrue(restarted.uiState.value.unlocked)
    }

    /** 서버 같은 답을 시험에서 정한다. 틀린 횟수는 세지 않는다. */
    private class FakeServerPin(var set: Boolean = true, override var canSet: Boolean = true) : PinGateway {
        var pin = "2580"
        var down = false
        var verifyGate: CompletableDeferred<Unit>? = null
        val verified = mutableListOf<String>()
        val saved = mutableListOf<String>()
        var cleared = 0
        var notAllowed = false

        override suspend fun isSet(): Result<Boolean> = if (down) Result.failure(RuntimeException("down")) else Result.success(set)

        override suspend fun verify(pin: String): Result<PinVerification> {
            verifyGate?.await()
            if (down) return Result.failure(RuntimeException("down"))
            verified += pin
            return Result.success(
                when {
                    !set -> PinVerification.NotSet
                    pin == this.pin -> PinVerification.Verified
                    else -> PinVerification.Wrong
                },
            )
        }

        override suspend fun save(pin: String): Result<PinSave> {
            if (down) return Result.failure(RuntimeException("down"))
            if (notAllowed) return Result.success(PinSave.NotAllowed)
            saved += pin
            this.pin = pin
            set = true
            return Result.success(PinSave.Saved)
        }

        override fun clear() {
            cleared += 1
        }
    }

    private fun serverVm(gateway: FakeServerPin) = PinViewModel(gateway) { now }

    @Test
    fun server_existingPin_isCheckedByTheServer() {
        val gateway = FakeServerPin()
        val vm = serverVm(gateway)

        vm.request()
        assertTrue(vm.uiState.value.prompt is PinPrompt.Enter)
        vm.submit("0000")
        assertEquals(PinPrompt.Enter(errors = 1), vm.uiState.value.prompt)
        vm.submit("2580")

        assertTrue(vm.uiState.value.unlocked)
        assertEquals(listOf("0000", "2580"), gateway.verified)
    }

    @Test
    fun server_unreachable_isNotAWrongPin() {
        val gateway = FakeServerPin()
        val vm = serverVm(gateway)

        gateway.down = true
        vm.request()
        assertNull(vm.uiState.value.prompt)
        assertEquals(PinNotice.UNAVAILABLE, vm.uiState.value.notice)

        gateway.down = false
        vm.onNoticeShown()
        vm.request()
        gateway.down = true
        repeat(6) { vm.submit("0000") }
        assertTrue(vm.uiState.value.unavailable)
        assertEquals(PinPrompt.Enter(errors = 0), vm.uiState.value.prompt)
        assertFalse("서버에 닿지 못한 것은 틀린 횟수가 아니다", vm.uiState.value.busy)

        gateway.down = false
        vm.submit("2580")
        assertTrue(vm.uiState.value.unlocked)
        assertFalse(vm.uiState.value.unavailable)
    }

    @Test
    fun server_staffWithoutAPin_isToldToAskTheOwner() {
        val vm = serverVm(FakeServerPin(set = false, canSet = false))

        vm.request()

        assertNull(vm.uiState.value.prompt)
        assertEquals(PinNotice.NEEDS_OWNER_TO_SET, vm.uiState.value.notice)
    }

    @Test
    fun server_staffCannotChangeAnExistingPin_butCanUseIt() {
        val gateway = FakeServerPin(canSet = false)
        val vm = serverVm(gateway)

        vm.requestChange()
        assertNull(vm.uiState.value.prompt)
        assertEquals(PinNotice.ONLY_OWNER_CAN_CHANGE, vm.uiState.value.notice)

        vm.onNoticeShown()
        vm.request()
        vm.submit("2580")
        assertTrue(vm.uiState.value.unlocked)
    }

    @Test
    fun server_ownerCreatesThePin_andGetsAProofRightAway() {
        val gateway = FakeServerPin(set = false)
        val vm = serverVm(gateway)

        vm.request()
        assertTrue(vm.uiState.value.prompt is PinPrompt.Create)
        vm.submit("1357")
        vm.submit("1357")

        assertEquals(listOf("1357"), gateway.saved)
        assertEquals("정하자마자 증명을 받아야 매출을 부를 수 있다", listOf("1357"), gateway.verified)
        assertTrue(vm.uiState.value.unlocked)
        assertEquals(PinNotice.CREATED, vm.uiState.value.notice)
    }

    @Test
    fun server_creatingFails_keepsTheConfirmStep() {
        val gateway = FakeServerPin(set = false)
        val vm = serverVm(gateway)
        vm.request()
        vm.submit("1357")

        gateway.down = true
        vm.submit("1357")

        assertEquals(PinPrompt.Confirm("1357"), vm.uiState.value.prompt)
        assertTrue(vm.uiState.value.unavailable)
        assertTrue(gateway.saved.isEmpty())
        gateway.down = false
        vm.submit("1357")
        assertEquals(listOf("1357"), gateway.saved)
    }

    @Test
    fun server_refusedBecauseNotTheOwner_tellsToAskTheOwner() {
        val gateway = FakeServerPin(set = false)
        gateway.notAllowed = true
        val vm = serverVm(gateway)
        vm.request()
        vm.submit("1357")
        vm.submit("1357")

        assertNull(vm.uiState.value.prompt)
        assertEquals(PinNotice.NEEDS_OWNER_TO_SET, vm.uiState.value.notice)
        assertFalse(vm.uiState.value.unlocked)
    }

    @Test
    fun server_change_verifiesTheCurrentPin_thenSavesTheNewOne() {
        val gateway = FakeServerPin()
        val vm = serverVm(gateway)

        vm.requestChange()
        vm.submit("0000")
        assertEquals(PinPrompt.ChangeCurrent(errors = 1), vm.uiState.value.prompt)
        vm.submit("2580")
        vm.submit("1357")
        vm.submit("1357")

        assertEquals(listOf("1357"), gateway.saved)
        assertEquals(PinNotice.CHANGED, vm.uiState.value.notice)
        assertFalse(vm.uiState.value.unlocked)
    }

    @Test
    fun server_pinResetElsewhere_returnsToCreating() {
        val gateway = FakeServerPin()
        val vm = serverVm(gateway)
        vm.request()
        gateway.set = false

        vm.submit("2580")

        assertTrue(vm.uiState.value.prompt is PinPrompt.Create)
    }

    @Test
    fun server_fifthWrongPin_locksLocally() {
        val gateway = FakeServerPin()
        val vm = serverVm(gateway)
        vm.request()

        repeat(5) { vm.submit("0000") }
        assertEquals(now + 30_000L, (vm.uiState.value.prompt as PinPrompt.Enter).lockedUntil)
        vm.submit("2580")
        assertFalse("잠금 중에는 서버에 묻지도 않는다", vm.uiState.value.unlocked)
        assertEquals(5, gateway.verified.size)
    }

    @Test
    fun server_keypadIsBusyWhileWaiting_andCloseCancels() {
        val gateway = FakeServerPin()
        val vm = serverVm(gateway)
        vm.request()
        gateway.verifyGate = CompletableDeferred()

        vm.submit("2580")
        assertTrue(vm.uiState.value.busy)
        vm.submit("1111")
        vm.close()

        assertFalse(vm.uiState.value.busy)
        gateway.verifyGate?.complete(Unit)
        assertFalse("닫은 뒤에 온 답은 받지 않는다", vm.uiState.value.unlocked)
        assertTrue(gateway.verified.isEmpty())
    }

    @Test
    fun reset_forgetsEverythingAndClearsTheGateway() {
        val gateway = FakeServerPin()
        val vm = serverVm(gateway)
        vm.request()
        repeat(5) { vm.submit("0000") }
        vm.submit("2580")

        vm.reset()

        assertEquals(PinUiState(), vm.uiState.value)
        assertEquals(1, gateway.cleared)
        vm.request()
        assertNull("횟수 잠금도 새 로그인에는 이어지지 않는다", (vm.uiState.value.prompt as PinPrompt.Enter).lockedUntil)
    }

    @Test
    fun localGateway_matchesTheOldBehavior() {
        val local = LocalPinGateway()
        kotlinx.coroutines.runBlocking {
            assertEquals(false, local.isSet().getOrThrow())
            assertEquals(PinVerification.NotSet, local.verify("2580").getOrThrow())
            local.save("2580")
            assertEquals(PinVerification.Verified, local.verify("2580").getOrThrow())
            assertEquals(PinVerification.Wrong, local.verify("0000").getOrThrow())
        }
    }
}
