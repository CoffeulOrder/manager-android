package com.ormo.manager.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.ormo.manager.auth.LocalPinGateway
import com.ormo.manager.auth.PinGateway
import com.ormo.manager.auth.PinSave
import com.ormo.manager.auth.PinVerification
import com.ormo.manager.domain.AttemptLimit
import com.ormo.manager.domain.AttemptStore
import com.ormo.manager.domain.MemoryAttemptStore
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

const val PIN_LENGTH = 4

/** 2차 비밀번호 창(Figma 0.3, 4.1.6) */
sealed interface PinPrompt {
    /** [errors]가 늘면 점이 흔들린다. */
    val errors: Int

    /** 지금 비밀번호를 확인하는 단계. [lockedUntil]까지는 키패드를 끈다. */
    sealed interface Verify : PinPrompt {
        val lockedUntil: Long?
    }

    /** 잠긴 화면에 들어갈 때 */
    data class Enter(override val errors: Int = 0, override val lockedUntil: Long? = null) : Verify

    /** 처음 정하기 */
    data class Create(override val errors: Int = 0) : PinPrompt

    /** 한 번 더 */
    data class Confirm(val first: String, override val errors: Int = 0) : PinPrompt

    /** 바꾸기 ① 지금 2차 비밀번호 */
    data class ChangeCurrent(override val errors: Int = 0, override val lockedUntil: Long? = null) : Verify

    /** 바꾸기 ② 새 2차 비밀번호 */
    data class ChangeNew(override val errors: Int = 0) : PinPrompt

    /** 바꾸기 ③ 한 번 더 */
    data class ChangeConfirm(val first: String, override val errors: Int = 0) : PinPrompt
}

/** 스낵바로 한 번 알릴 일 */
enum class PinNotice {
    CREATED,
    CHANGED,

    /** 직원 계정이고 사장님이 아직 정하지 않았다. */
    NEEDS_OWNER_TO_SET,

    /** 직원 계정은 바꿀 수 없다. */
    ONLY_OWNER_CAN_CHANGE,

    /** 서버에 닿지 않았다. */
    UNAVAILABLE,
}

data class PinUiState(
    val prompt: PinPrompt? = null,
    /** 잠긴 화면(매출)을 열어도 되는지. 화면을 나가면 다시 잠근다. */
    val unlocked: Boolean = false,
    val notice: PinNotice? = null,
    /** 서버의 답을 기다리는 중. 키패드를 막는다. */
    val busy: Boolean = false,
    /** 마지막 확인이 서버에 닿지 못했다. 창 안에 안내를 보이고, 다시 입력하면 지운다. */
    val unavailable: Boolean = false,
)

/**
 * 2차 비밀번호(매장 공용). 번호는 서버가 저장·확인하고 앱은 어디에도 저장하지 않는다.
 * 서버는 틀린 횟수를 세지 않으므로 5번째 실패부터 30초 기다리는 것은 이 앱 안에서만 지킨다.
 */
class PinViewModel(
    private val gateway: PinGateway = LocalPinGateway(),
    attempts: AttemptStore = MemoryAttemptStore(),
    clock: () -> Long = System::currentTimeMillis,
) : ViewModel() {

    private val state = MutableStateFlow(PinUiState())
    val uiState: StateFlow<PinUiState> = state.asStateFlow()

    private val limit = AttemptLimit(attempts, clock)
    private var job: Job? = null

    /** 서버에 이미 정해져 있다고 확인했다. 다시 묻지 않는다. */
    private var knownSet = false

    /** 처음 정한 뒤 바로 잠긴 화면을 열지. 설정에서 정할 때는 열지 않는다. */
    private var unlockAfterCreate = true

    /** 잠긴 화면에 들어가려 할 때. 이미 열려 있으면 아무것도 하지 않는다. */
    fun request() {
        if (state.value.unlocked || state.value.busy) return
        unlockAfterCreate = true
        begin { set -> if (set) PinPrompt.Enter(lockedUntil = activeLock()) else createPrompt() }
    }

    /** 설정의 [2차 비밀번호 바꾸기]. 아직 정한 적이 없으면 처음 정하기를 연다. */
    fun requestChange() {
        if (state.value.busy) return
        unlockAfterCreate = false
        begin { set -> if (set) PinPrompt.ChangeCurrent(lockedUntil = activeLock()) else createPrompt() }
    }

    /** 정해져 있는지 알아낸 뒤 첫 창을 연다. 직원 계정은 정하거나 바꿀 수 없다. */
    private fun begin(first: (set: Boolean) -> PinPrompt?) {
        job = viewModelScope.launch {
            val set = knownSet || run {
                state.value = state.value.copy(busy = true, unavailable = false)
                val answer = gateway.isSet().getOrNull()
                state.value = state.value.copy(busy = false)
                answer ?: return@launch notify(PinNotice.UNAVAILABLE)
            }
            knownSet = set
            if (set && !unlockAfterCreate && !gateway.canSet) return@launch notify(PinNotice.ONLY_OWNER_CAN_CHANGE)
            val prompt = first(set) ?: return@launch notify(PinNotice.NEEDS_OWNER_TO_SET)
            show(prompt)
        }
    }

    /** 정할 수 없는 계정이면 null */
    private fun createPrompt(): PinPrompt? = if (gateway.canSet) PinPrompt.Create() else null

    /** 4자리를 다 누르면 바로 확인한다. */
    fun submit(input: String) {
        if (input.length != PIN_LENGTH || state.value.busy) return
        when (val prompt = state.value.prompt) {
            null -> Unit
            is PinPrompt.Create -> show(PinPrompt.Confirm(input))
            is PinPrompt.Confirm -> if (input == prompt.first) {
                save(input, unlock = unlockAfterCreate, notice = PinNotice.CREATED)
            } else {
                // 처음 넣은 4자리는 두고 확인만 다시 받는다.
                show(prompt.copy(errors = prompt.errors + 1))
            }
            is PinPrompt.Enter -> verify(
                input,
                onMatch = { state.value = PinUiState(unlocked = true) },
                onMiss = { show(PinPrompt.Enter(prompt.errors + 1, activeLock())) },
            )
            is PinPrompt.ChangeCurrent -> verify(
                input,
                onMatch = { show(PinPrompt.ChangeNew()) },
                onMiss = { show(PinPrompt.ChangeCurrent(prompt.errors + 1, activeLock())) },
            )
            is PinPrompt.ChangeNew -> show(PinPrompt.ChangeConfirm(input))
            is PinPrompt.ChangeConfirm -> if (input == prompt.first) {
                save(input, unlock = false, notice = PinNotice.CHANGED)
            } else {
                show(prompt.copy(errors = prompt.errors + 1))
            }
        }
    }

    private fun show(prompt: PinPrompt) {
        state.value = state.value.copy(prompt = prompt, unavailable = false)
    }

    /** 서버 오류는 틀린 번호가 아니다. 입력만 비우고 안내한다. */
    private fun unavailable() {
        state.value = state.value.copy(busy = false, unavailable = true)
    }

    private fun notify(notice: PinNotice) {
        state.value = state.value.copy(prompt = null, notice = notice, busy = false)
    }

    private fun save(pin: String, unlock: Boolean, notice: PinNotice) {
        state.value = state.value.copy(busy = true, unavailable = false)
        job = viewModelScope.launch {
            when (gateway.save(pin).getOrNull()) {
                PinSave.Saved -> {
                    knownSet = true
                    limit.clear()
                    // 처음 정하고 바로 매출을 여는 경우: 서버에서 증명을 받아야 매출을 부를 수 있다.
                    val verified = unlock && gateway.verify(pin).getOrNull() == PinVerification.Verified
                    state.value = PinUiState(unlocked = verified, notice = notice)
                }
                PinSave.NotAllowed -> notify(PinNotice.NEEDS_OWNER_TO_SET)
                null -> unavailable()
            }
        }
    }

    private fun verify(input: String, onMatch: () -> Unit, onMiss: () -> Unit) {
        if (activeLock() != null) return
        state.value = state.value.copy(busy = true, unavailable = false)
        job = viewModelScope.launch {
            when (gateway.verify(input).getOrNull()) {
                PinVerification.Verified -> {
                    limit.clear()
                    state.value = state.value.copy(busy = false)
                    onMatch()
                }
                PinVerification.Wrong -> {
                    // 창을 닫거나 앱을 다시 켜도 횟수는 이어진다.
                    limit.fail()
                    state.value = state.value.copy(busy = false)
                    onMiss()
                }
                PinVerification.NotSet -> {
                    // 그 사이 정해진 것이 사라졌다(다른 기기에서 초기화 등). 처음 정하기부터 다시 한다.
                    knownSet = false
                    state.value = state.value.copy(busy = false)
                    createPrompt()?.let(::show) ?: notify(PinNotice.NEEDS_OWNER_TO_SET)
                }
                null -> unavailable()
            }
        }
    }

    private fun activeLock(): Long? = limit.lockedUntil()

    /** [닫기]: 원래 화면에 그대로 있는다. 정하거나 바꾸던 중이면 버린다. */
    fun close() {
        job?.cancel()
        state.value = state.value.copy(prompt = null, busy = false, unavailable = false)
    }

    /** 잠긴 화면을 나가면 다음에 다시 묻는다. */
    fun lock() {
        if (state.value.unlocked) state.value = state.value.copy(unlocked = false)
    }

    /** 로그아웃: 다른 계정이 이어받지 않게 모두 비운다. */
    fun reset() {
        job?.cancel()
        gateway.clear()
        limit.clear()
        knownSet = false
        state.value = PinUiState()
    }

    fun onNoticeShown() {
        state.value = state.value.copy(notice = null)
    }
}
