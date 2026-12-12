package com.ormo.manager.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.Companion.APPLICATION_KEY
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.ormo.manager.OrmoApplication
import com.ormo.manager.data.ActionResult
import com.ormo.manager.data.InMemoryMenuRepository
import com.ormo.manager.data.MenuEdit
import com.ormo.manager.data.MenuGateway
import com.ormo.manager.data.MenuLoad
import com.ormo.manager.data.InMemoryOrderRepository
import com.ormo.manager.data.MockMenus
import com.ormo.manager.data.MockOptions
import com.ormo.manager.data.RemovedMenu
import com.ormo.manager.data.MockOrders
import com.ormo.manager.data.OrderAction
import com.ormo.manager.data.OrderRepository
import com.ormo.manager.data.RefundBlock
import com.ormo.manager.data.RefundCheck
import com.ormo.manager.data.RefundRequest
import com.ormo.manager.data.RefundResult
import com.ormo.manager.data.RemoteStore
import com.ormo.manager.data.RemoteStoreStatus
import com.ormo.manager.data.StoreGateway
import com.ormo.manager.data.TransitionResult
import com.ormo.manager.domain.businessDateOf
import com.ormo.manager.domain.businessDayStartOf
import com.ormo.manager.domain.MenuItem
import com.ormo.manager.domain.OptionGroup
import com.ormo.manager.domain.ServerCategory
import com.ormo.manager.domain.canAdd
import com.ormo.manager.domain.isPickupOverdue
import com.ormo.manager.domain.Order
import com.ormo.manager.domain.OrderStatus
import com.ormo.manager.domain.OrderTransitions
import com.ormo.manager.domain.PauseReason
import com.ormo.manager.domain.RefundReason
import com.ormo.manager.domain.RejectReason
import com.ormo.manager.domain.StoreStatus
import com.ormo.manager.network.ApiCode
import com.ormo.manager.network.ApiException
import com.ormo.manager.payment.FakePaymentGateway
import com.ormo.manager.payment.PaymentGateway
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

/** 열려 있는 확인창 */
sealed interface OrderDialog {
    val order: Order

    data class Reject(override val order: Order) : OrderDialog
    data class Refund(override val order: Order) : OrderDialog
    data class NoShow(override val order: Order) : OrderDialog

    /** 수락/거절하려는데 이미 자동 취소된 주문. [확인]을 눌러야 닫힌다. */
    data class Expired(override val order: Order) : OrderDialog

    /** 처리하려는데 고객이 먼저 취소한 주문(Figma 1.3.5). [확인]을 눌러야 닫힌다. */
    data class CustomerCanceled(override val order: Order) : OrderDialog
}

/** 영업 상태를 바꿀 때 뜨는 확인창 */
sealed interface StoreDialog {
    data object PauseSetup : StoreDialog
    data object CloseConfirm : StoreDialog

    /** 마감하려는데 접수 대기가 남아 있을 때 */
    data class CloseWithPending(val count: Int) : StoreDialog

    /** 제조 중 · 픽업 대기 주문이 남아 마감할 수 없을 때 */
    data class CloseBlocked(val count: Int) : StoreDialog
}

private data class StoreState(
    val status: StoreStatus = StoreStatus.Open,
    val dialog: StoreDialog? = null,
)

/** "조리 완료" 뒤 되돌릴 수 있는 시간. 이 동안은 아직 확정(저장)하지 않는다. */
/** 10초 동안 되돌릴 수 있는 처리 */
enum class UndoKind { ACCEPTED, COOKED }

data class UndoState(
    val orderNo: String,
    val pickupNo: Int,
    val secondsLeft: Int,
    val movedAt: Long,
    val kind: UndoKind,
)

/** 로그인 직후 주문을 불러오는 단계(Figma 1.1.6) */
enum class BoardLoad {
    DONE,

    /** 1초 안에 끝나면 아무 표시 없이 바로 보드로 간다. */
    WAITING,

    SKELETON,

    /** 10초가 지나도 못 불러왔다. 연결 끊김 안내를 띄운다. */
    SLOW,
}

/** `주문 내역`에서 오늘이 아닌 날을 골랐을 때 그 날의 내역 */
sealed interface PastDay {
    val date: LocalDate

    /** 불러오는 중 */
    data class Loading(override val date: LocalDate) : PastDay

    /** 불러오지 못했다. 이전 날의 내역을 대신 보여주지 않는다. */
    data class Failed(override val date: LocalDate) : PastDay

    /** 최근 주문이 위 */
    data class Loaded(override val date: LocalDate, val orders: List<Order>) : PastDay
}

data class OrderUiState(
    /** 접수 대기. 열 안은 모두 접수 시각 순(먼저 온 주문이 위) */
    val pending: List<Order> = emptyList(),
    /** 제조중 */
    val preparing: List<Order> = emptyList(),
    /** 픽업 대기 */
    val ready: List<Order> = emptyList(),
    /** 오늘 내역(영업일 기준). 최근 주문이 위 */
    val history: List<Order> = emptyList(),
    /** 오늘이 아닌 날의 주문 내역. 오늘을 보고 있으면 null */
    val pastDay: PastDay? = null,
    /** 환불할 수 있는 기간이 지난 것으로 확인한 주문 */
    val refundExpired: Set<String> = emptySet(),
    val dialog: OrderDialog? = null,
    val undo: UndoState? = null,
    /** 아직 확인하지 않은 새 주문 수. 0보다 크면 알림음을 반복한다. */
    val newOrderCount: Int = 0,
    /** 새 주문이 도착할 때마다 늘어난다. 알림음을 바로 다시 울리는 데 쓴다. */
    val newOrderSeq: Int = 0,
    val storeStatus: StoreStatus = StoreStatus.Open,
    val storeDialog: StoreDialog? = null,
    /** 인터넷이 끊겼다. 이 동안은 아무것도 바꾸지 않는다. */
    val offline: Boolean = false,
    val load: BoardLoad = BoardLoad.DONE,
)

/** 스낵바로 보여줄 일회성 이벤트. 문구는 화면(strings.xml)에서 만든다. */
sealed interface OrderEvent {
    data class Accepted(val pickupNo: Int) : OrderEvent
    data class MenuDeleted(val removed: RemovedMenu) : OrderEvent
    data class Rejected(val pickupNo: Int) : OrderEvent
    data class PickedUp(val pickupNo: Int) : OrderEvent
    data class NoShowed(val pickupNo: Int) : OrderEvent
    data class AutoCanceled(val pickupNo: Int) : OrderEvent
    data class Refunded(val pickupNo: Int, val amount: Int) : OrderEvent
    /** 자동 취소 2분 전과 1분 전. 그때마다 알림음을 한 번 울린다. */
    data class AutoCancelSoon(val pickupNo: Int) : OrderEvent

    /** 마감에서 영업 시작 */
    data object StoreStarted : OrderEvent

    /** 잠시 중지에서 다시 영업. [automatic]이면 시간이 끝나 자동으로 열렸다(알림음 한 번). */
    data class StoreResumed(val automatic: Boolean) : OrderEvent

    /** 잠시 중지·마감 중이라 새 주문을 받지 않았다. */
    data object OrdersNotAccepted : OrderEvent

    /** 방금 품절로 바꾼 메뉴가 접수 대기 주문에 [count]건 들어 있다. */
    data class SoldOutInPendingOrders(val count: Int) : OrderEvent

    /** 인터넷이 끊겨서 처리를 막았다. [forOrders]가 아니면 메뉴·설정 변경이다. */
    data class BlockedOffline(val forOrders: Boolean) : OrderEvent

    data object Reconnected : OrderEvent

    /** 접수 대기를 고객이 취소했다. 환불은 서버가 하므로 매장에서 할 일은 없다. */
    data class CustomerCanceled(val pickupNo: Int) : OrderEvent

    data class RejectedElsewhere(val pickupNo: Int) : OrderEvent

    data class RequestDeadlinePassed(val pickupNo: Int) : OrderEvent

    /** 환불을 요청했고 아직 끝나지 않았다. */
    data class RefundProcessing(val pickupNo: Int, val amount: Int) : OrderEvent

    data class RefundNeedsAttention(val pickupNo: Int) : OrderEvent

    /** 서버가 지금은 환불할 수 없다고 답했다. */
    data class RefundBlocked(val why: RefundBlock) : OrderEvent

    /** 서버에 보낸 처리가 실패했다. [OrderViewModel.retry]로 다시 보낼 수 있다. */
    data class OrderActionFailed(
        val orderNo: String,
        val pickupNo: Int,
        val serverMessage: String?,
        val retryable: Boolean = true,
    ) : OrderEvent

    /** 서버가 영업 상태를 바꾸지 않았다. [OrderViewModel.STORE_RETRY_KEY]로 다시 시도할 수 있다. */
    data class StoreChangeFailed(val serverMessage: String?) : OrderEvent

    /** 서버가 품절을 바꾸지 않았다. [orderNo]로 [OrderViewModel.retry]를 부른다. */
    data class SoldOutFailed(val retryKey: String) : OrderEvent

    /** 메뉴를 바꾸려면 2차 비밀번호를 다시 확인해야 한다. */
    data object MenuPinRequired : OrderEvent

    /** 서버가 메뉴를 바꾸지 않았다. [serverMessage]가 있으면 그 이유다. */
    data class MenuChangeFailed(val serverMessage: String?) : OrderEvent

    /** [OrderViewModel.retry]로 다시 시도할 수 있다. */
    data class PaymentCancelFailed(val orderNo: String, val pickupNo: Int) : OrderEvent
}

class OrderViewModel(
    private val repository: OrderRepository,
    private val paymentGateway: PaymentGateway,
    private val clock: () -> Long = System::currentTimeMillis,
    private val menuRepository: InMemoryMenuRepository = InMemoryMenuRepository(),
    private val zone: ZoneId = ZoneId.systemDefault(),
    /** null이면 영업 상태를 앱 안에서만 바꾼다(서버를 쓰지 않을 때). */
    private val storeGateway: StoreGateway? = null,
    /** 있으면 메뉴 · 옵션 · 품절을 서버에서 다룬다. */
    private val serverMenu: MenuGateway? = null,
) : ViewModel() {

    /** 매출 계산에 쓰는 전체 주문 */
    val allOrders: StateFlow<List<Order>> = repository.orders
    val menus: StateFlow<List<MenuItem>> = serverMenu?.menus ?: menuRepository.menus
    val optionGroups: StateFlow<List<OptionGroup>> = serverMenu?.optionGroups ?: menuRepository.optionGroups

    /** 서버 메뉴를 받았는지. 서버를 쓰지 않으면 null */
    val menuLoad: StateFlow<MenuLoad>? = serverMenu?.state

    /** 서버가 메뉴 추가 · 수정을 지원하는지. 서버를 쓰지 않으면 null */
    val menuEditable: StateFlow<Boolean>? = serverMenu?.editable

    /** 서버의 메뉴 분류. 서버를 쓰지 않으면 null */
    val menuCategories: StateFlow<List<ServerCategory>>? = serverMenu?.categories

    private val dialog = MutableStateFlow<OrderDialog?>(null)
    private val undo = MutableStateFlow<UndoState?>(null)
    private val store = MutableStateFlow(StoreState())

    /** 서버에 영업 상태 변경을 보내고 답을 기다리는 중 */
    private var changingStore = false

    /** 여기서 바꾼 횟수. 그 전에 물어본 상태는 늦게 와도 버린다. */
    private var storeChanges = 0
    private var nextStoreSync = 0L
    private var syncingStore = false
    private var nextAutoReopen = 0L
    private var autoReopenFailed = false

    /** 처음 받아 오는 중에는 이미 있던 주문을 새 주문으로 알리지 않는다. */
    private var firstLoad = false
    private var nextBoardPoll = 0L
    private var pollingBoard = false
    private var lastBoardSuccess = 0L
    private var nextHistoryPoll = 0L
    private var nextMenuLoad = 0L
    private var loadingMenu = false

    /** 품절 변경을 보내고 답을 기다리는 것 */
    private val savingSoldOut = mutableSetOf<String>()
    private var loadingHistory = false

    /** 서버가 한동안 주문 목록을 주지 않았다. 화면의 주문이 지금 것이 아닐 수 있다. */
    private val boardStale = MutableStateFlow(false)

    /** 이보다 먼저 끝난 주문은 오늘 내역에 보이지 않는다. 영업을 시작할 때 그날의 시작으로 옮긴다. */
    private val historyFrom = MutableStateFlow(0L)

    /** 오늘이 아닌 날을 골랐다. [DayLoad.nos]가 null이면 불러오는 중이다. */
    private data class DayLoad(val date: LocalDate, val nos: List<String>?, val failed: Boolean = false)

    private val dayLoad = MutableStateFlow<DayLoad?>(null)

    /** 다른 날의 내역으로 받은 주문. 오늘 내역에 섞이지 않게 거른다. */
    private val otherDayNos = MutableStateFlow<Set<String>>(emptySet())
    private val refundExpired = MutableStateFlow<Set<String>>(emptySet())
    private var dayJob: Job? = null
    private var undoJob: Job? = null
    private val connected = MutableStateFlow(true)
    private val load = MutableStateFlow(BoardLoad.DONE)
    private var loadJob: Job? = null
    private var underMaintenance = false
    private val eventChannel = Channel<OrderEvent>(Channel.BUFFERED)

    /** 처리 중인 주문번호. 더블 탭으로 같은 주문을 두 번 처리하지 않도록 막는다. (메인 스레드에서만 접근) */
    private val inFlight = mutableSetOf<String>()

    /** 자동 취소의 결제 취소가 실패한 주문. 매초 다시 시도하지 않는다. */
    private val failedAutoCancels = mutableSetOf<String>()

    /** 처음 보는 접수 대기 주문 중 아직 확인하지 않은 것 */
    private val unseen = MutableStateFlow<Set<String>>(emptySet())

    /** 앱을 열 때 이미 있던 주문은 새 주문으로 알리지 않는다. 같은 주문으로 두 번 울리지 않는다. */
    private val knownOrderNos = repository.orders.value.map { it.orderNo }.toMutableSet()

    private var arrivalSeq = 0

    /** 서버에 처리를 보내고 답을 기다리는 주문 */
    private val sending = mutableSetOf<String>()

    /** 수락을 보내는 중인 주문 → 누른 시각. 답이 올 때까지 제조중에 보여준다. */
    private val sendingAccept = MutableStateFlow<Map<String, Long>>(emptyMap())

    /** 조리 완료를 보내는 중인 주문 → 누른 시각. 답이 올 때까지 픽업 대기에 보여준다. */
    private val sendingReady = MutableStateFlow<Map<String, Long>>(emptyMap())

    /** 고객이 취소해 곧 보드에서 뺄 주문. 그동안은 접수 대기에 취소된 모습으로 남긴다. */
    private val leaving = MutableStateFlow<Set<String>>(emptySet())

    /** 직전에 접수 대기였던 주문. 여기서 "고객 취소"로 바뀐 것을 찾는다. */
    private var waitingOrderNos = requestedNos(repository.orders.value)

    private val warnedAutoCancel = mutableSetOf<Pair<String, Long>>()

    /** 결제 취소에 실패해 다시 시도할 수 있는 요청 */
    private val failedRequests = mutableMapOf<String, () -> Unit>()

    // 개발 빌드의 "테스트 주문 추가" 전용 카운터
    private var testOrderSeq = 0

    val events: Flow<OrderEvent> = eventChannel.receiveAsFlow()

    init {
        viewModelScope.launch {
            repository.orders.collect { orders ->
                val arrived = orders
                    .filter { it.status == OrderStatus.REQUESTED && it.orderNo !in knownOrderNos }
                    .map { it.orderNo }
                knownOrderNos += orders.map { it.orderNo }
                if (arrived.isNotEmpty() && !firstLoad) {
                    arrivalSeq += 1
                    unseen.value = unseen.value + arrived
                }
                // 되돌릴 수 있는 동안 고객이 취소하는 등 접수 대기에서 벗어나면 수락을 보내지 않는다.
                val waiting = undo.value?.takeIf { it.kind == UndoKind.ACCEPTED }
                if (waiting != null && orders.none { it.orderNo == waiting.orderNo && it.status == OrderStatus.REQUESTED }) {
                    onUndo()
                }
                // 처리를 보내는 중인 주문은 답을 받은 곳에서 창으로 알린다.
                val ended = orders.filter { it.orderNo in waitingOrderNos && it.orderNo !in sending }
                waitingOrderNos = requestedNos(orders)
                ended.filter { it.status == OrderStatus.CUSTOMER_CANCELED }.forEach(::onCanceledByCustomer)
                // 앱 안의 자동 취소는 처리한 곳에서 알린다. 서버의 것은 여기서 알린다.
                if (repository.isRemote) {
                    ended.filter { it.status == OrderStatus.AUTO_CANCELED }.forEach(::onAutoCanceledByServer)
                    ended.filter { it.status == OrderStatus.REJECTED }.forEach(::onRejectedElsewhere)
                }
            }
        }
    }

    val uiState: StateFlow<OrderUiState> =
        combine(
            repository.orders, dialog, combine(undo, sendingAccept, sendingReady, ::Triple),
            combine(unseen, leaving, ::Pair), store,
        ) { stored, dialog, (undo, sendingAccept, sendingReady), (unseen, leaving), store ->
            // 되돌릴 수 있는 동안과 보내는 동안에도 카드는 바로 옮긴 칸에 보여준다.
            val orders = stored.map { order ->
                val own = undo?.takeIf { it.orderNo == order.orderNo }
                val acceptedAt = own?.takeIf { it.kind == UndoKind.ACCEPTED }?.movedAt ?: sendingAccept[order.orderNo]
                val accepted = if (acceptedAt != null && order.status == OrderStatus.REQUESTED) {
                    order.copy(status = OrderStatus.ACCEPTED, acceptedAt = acceptedAt)
                } else {
                    order
                }
                val readyAt = own?.takeIf { it.kind == UndoKind.COOKED }?.movedAt ?: sendingReady[order.orderNo]
                if (readyAt != null && accepted.status == OrderStatus.ACCEPTED) {
                    accepted.copy(status = OrderStatus.READY, readyAt = readyAt)
                } else {
                    accepted
                }
            }
            fun column(status: OrderStatus) = orders.filter { it.status == status }.sortedBy { it.createdAt }
            OrderUiState(
                pending = orders
                    .filter {
                        it.status == OrderStatus.REQUESTED ||
                            (it.status == OrderStatus.CUSTOMER_CANCELED && it.orderNo in leaving)
                    }
                    .sortedBy { it.createdAt },
                preparing = column(OrderStatus.ACCEPTED),
                ready = column(OrderStatus.READY),
                history = orders.filter { !it.status.isOnBoard }.sortedByDescending { it.createdAt },
                dialog = dialog,
                undo = undo,
                newOrderCount = orders.count { it.status == OrderStatus.REQUESTED && it.orderNo in unseen },
                newOrderSeq = arrivalSeq,
                storeStatus = store.status,
                storeDialog = store.dialog,
            )
        }.combine(connected) { state, isConnected -> state.copy(offline = !isConnected) }
            .combine(boardStale) { state, stale -> state.copy(offline = state.offline || stale) }
            .combine(load) { state, load -> state.copy(load = load, offline = state.offline || load == BoardLoad.SLOW) }
            .combine(historyFrom) { state, from ->
                state.copy(history = state.history.filter { (it.closedAt ?: it.updatedAt) >= from })
            }
            .combine(otherDayNos) { state, others ->
                if (others.isEmpty()) state else state.copy(history = state.history.filter { it.orderNo !in others })
            }
            .combine(refundExpired) { state, expired -> state.copy(refundExpired = expired) }
            .combine(dayLoad) { state, picked ->
                state.copy(
                    pastDay = when {
                        picked == null -> null
                        picked.failed -> PastDay.Failed(picked.date)
                        picked.nos == null -> PastDay.Loading(picked.date)
                        else -> {
                            val nos = picked.nos.toSet()
                            PastDay.Loaded(
                                picked.date,
                                repository.orders.value.filter { it.orderNo in nos }.sortedByDescending { it.createdAt },
                            )
                        }
                    },
                )
            }
            .stateIn(viewModelScope, SharingStarted.Eagerly, OrderUiState())

    // ---- 서비스 점검 (Figma 5.2.1) --------------------------------------------------------

    /** 점검 중에는 아무것도 보내지 않는다. 열려 있던 창과 알림음도 거둔다. */
    fun onMaintenanceChange(active: Boolean) {
        underMaintenance = active
        if (!active) {
            nextStoreSync = 0
            nextBoardPoll = 0
            return
        }
        dialog.value = null
        store.value = store.value.copy(dialog = null)
        onUndo()
        onNewOrdersSeen()
    }

    // ---- 불러오기 (Figma 1.1.6) -----------------------------------------------------------

    /** 앱을 처음 열거나 다시 로그인했을 때 부른다. [extraDelayMillis]는 개발 빌드의 화면 확인용이다. */
    fun reload(extraDelayMillis: Long = 0) {
        loadJob?.cancel()
        load.value = BoardLoad.WAITING
        loadJob = viewModelScope.launch {
            val slowness = launch {
                delay(SKELETON_AFTER_MILLIS)
                load.value = BoardLoad.SKELETON
                delay(SLOW_AFTER_MILLIS - SKELETON_AFTER_MILLIS)
                load.value = BoardLoad.SLOW
            }
            delay(extraDelayMillis)
            firstLoad = repository.isRemote
            repository.load()
            // 영업 상태와 주문을 받기 전에는 보드를 열지 않는다.
            while (underMaintenance || !fetchStoreStatus() || !repository.refresh()) delay(LOAD_RETRY_MILLIS)
            knownOrderNos += repository.orders.value.map { it.orderNo }
            firstLoad = false
            onBoardReceived()
            slowness.cancel()
            // 내역과 메뉴는 보드를 연 뒤에 받는다.
            refreshHistory()
            loadMenu()
            val wasSlow = load.value == BoardLoad.SLOW
            load.value = BoardLoad.DONE
            if (wasSlow && connected.value) emit(OrderEvent.Reconnected)
        }
    }

    // ---- 인터넷 연결 (Figma 5.1) ----------------------------------------------------------
    // 끊긴 동안 누른 처리는 모아 두었다가 보내지 않는다. 연결된 뒤 다시 눌러야 한다.

    fun onConnectionChange(isConnected: Boolean) {
        if (connected.value == isConnected) return
        connected.value = isConnected
        if (isConnected) {
            nextStoreSync = 0
            nextBoardPoll = 0
            emit(OrderEvent.Reconnected)
        } else {
            // 되돌리기 시간 안의 "수락" · "조리 완료"는 아직 보내지 않았으므로 취소한다.
            onUndo()
        }
    }

    /** 끊겨 있으면 알리고 true */
    private fun blockedOffline(forOrders: Boolean = true): Boolean {
        // 점검 화면이 대신 보이고 있으므로 따로 알리지 않는다.
        if (underMaintenance) return true
        if (connected.value && !boardStale.value && load.value != BoardLoad.SLOW) return false
        emit(OrderEvent.BlockedOffline(forOrders))
        return true
    }

    // ---- 고객 취소 (Figma 1.3.4, 1.3.5) --------------------------------------------------

    private fun requestedNos(orders: List<Order>): Set<String> =
        orders.filter { it.status == OrderStatus.REQUESTED }.map { it.orderNo }.toSet()

    private fun onCanceledByCustomer(order: Order) {
        leaving.value = leaving.value + order.orderNo
        markSeen(order.orderNo)
        // 거절 사유를 고르는 중이었다면 창을 바꿔서 알려준다.
        val open = dialog.value
        if (open is OrderDialog.Reject && open.order.orderNo == order.orderNo) {
            dialog.value = OrderDialog.CustomerCanceled(order)
        } else {
            emit(OrderEvent.CustomerCanceled(order.pickupNo))
        }
        viewModelScope.launch {
            delay(CANCELED_CARD_MILLIS)
            leaving.value = leaving.value - order.orderNo
        }
    }

    private fun onAutoCanceledByServer(order: Order) {
        markSeen(order.orderNo)
        val open = dialog.value
        if (open is OrderDialog.Reject && open.order.orderNo == order.orderNo) {
            dialog.value = OrderDialog.Expired(order)
        }
        emit(OrderEvent.AutoCanceled(order.pickupNo))
    }

    private fun onRejectedElsewhere(order: Order) {
        markSeen(order.orderNo)
        if ((dialog.value as? OrderDialog.Reject)?.order?.orderNo == order.orderNo) dialog.value = null
        emit(OrderEvent.RejectedElsewhere(order.pickupNo))
    }

    // ---- 오늘 내역 (서버) ------------------------------------------------------------------

    /** 오늘 내역 탭을 열었다. */
    fun onHistoryOpened() = refreshHistory()

    /**
     * `주문 내역`에서 날짜를 골랐다(탭을 열 때도 오늘로 부른다). 오늘은 [onHistoryOpened]와 같다.
     * 지난 날은 그 날의 내역을 서버에서 받아 오며, 못 받으면 [PastDay.Failed]로 알린다.
     */
    fun onHistoryDayChosen(date: LocalDate) {
        dayJob?.cancel()
        if (!date.isBefore(businessDateOf(clock(), zone))) {
            dayLoad.value = null
            refreshHistory()
            return
        }
        dayLoad.value = DayLoad(date, null)
        dayJob = viewModelScope.launch {
            val nos = if (underMaintenance) null else repository.loadDay(date)
            if (nos == null) {
                dayLoad.value = DayLoad(date, null, failed = true)
            } else {
                otherDayNos.value = otherDayNos.value + nos
                dayLoad.value = DayLoad(date, nos)
            }
        }
    }

    /** 내역에서 주문을 골랐다. 환불이 끝났는지 모르면 확인한다. */
    fun onHistorySelected(orderNo: String) {
        val order = repository.get(orderNo) ?: return
        checkRefundWindow(order)
        if (!repository.isRemote || order.refundPending != true) return
        viewModelScope.launch { repository.loadDetail(orderNo) }
    }

    /**
     * 지난 날의 주문은 환불할 수 있는 기간이 지났을 수 있다. 서버에 물어 지났으면 버튼을 막는다.
     * 앱 안의 예시 주문은 서버가 없어 [EXAMPLE_REFUND_DAYS]일이 지나면 막는다.
     */
    private fun checkRefundWindow(order: Order) {
        if (order.orderNo in refundExpired.value) return
        if (!OrderTransitions.canTransition(order.status, OrderStatus.REFUNDED)) return
        val day = businessDateOf(order.createdAt, zone)
        val today = businessDateOf(clock(), zone)
        if (!day.isBefore(today)) return
        if (!repository.isRemote) {
            if (!day.isAfter(today.minusDays(EXAMPLE_REFUND_DAYS))) refundExpired.value += order.orderNo
            return
        }
        viewModelScope.launch {
            val check = repository.checkRefund(order.orderNo)
            if ((check as? RefundCheck.Blocked)?.why == RefundBlock.EXPIRED) refundExpired.value += order.orderNo
        }
    }

    private fun refreshHistory() {
        if (!repository.isRemote || loadingHistory || underMaintenance || !connected.value) return
        loadingHistory = true
        nextHistoryPoll = clock() + HISTORY_POLL_MILLIS
        viewModelScope.launch {
            repository.refreshHistory()
            loadingHistory = false
        }
    }

    /** 처리하려는 주문을 고객이 이미 취소했으면 알려주고 true */
    private fun showIfCanceledByCustomer(orderNo: String): Boolean {
        val order = repository.get(orderNo) ?: return false
        if (order.status != OrderStatus.CUSTOMER_CANCELED) return false
        dialog.value = OrderDialog.CustomerCanceled(order)
        return true
    }

    // ---- 새 주문 알림 --------------------------------------------------------------------

    /** 스낵바를 닫거나 [주문 보기]를 누르면 알림음을 멈춘다. 주문은 접수 대기에 그대로다. */
    fun onNewOrdersSeen() {
        unseen.value = emptySet()
    }

    private fun markSeen(orderNo: String) {
        unseen.value = unseen.value - orderNo
    }

    // ---- 메뉴 품절 (Figma 3.2.1) ----------------------------------------------------------

    /** 바로 저장한다. 품절로 바꾼 메뉴가 접수 대기에 있으면 알려준다. */
    fun onSoldOutChange(menuId: String, soldOut: Boolean) {
        if (blockedOffline(forOrders = false)) return
        val server = serverMenu
        if (server == null) {
            // 앱 안의 메뉴는 이름이 곧 식별자다.
            menuRepository.setSoldOut(menuId, soldOut)
            if (soldOut) warnPendingWith(menuId)
            return
        }
        val name = menus.value.firstOrNull { it.id == menuId }?.name ?: return
        sendSoldOut("menu:$menuId", { server.setMenuSoldOut(menuId, soldOut) }) {
            if (soldOut) warnPendingWith(name)
        }
    }

    private fun warnPendingWith(menuName: String) {
        val waiting = repository.orders.value.count { order ->
            order.status == OrderStatus.REQUESTED && order.lines.any { it.name == menuName }
        }
        if (waiting > 0) emit(OrderEvent.SoldOutInPendingOrders(waiting))
    }

    fun onOptionSoldOutChange(optionId: String, soldOut: Boolean) {
        if (blockedOffline(forOrders = false)) return
        val server = serverMenu ?: return menuRepository.setOptionSoldOut(optionId, soldOut)
        sendSoldOut("option:$optionId", { server.setOptionSoldOut(optionId, null, soldOut) })
    }

    fun onOptionMenuSoldOutChange(optionId: String, menuName: String, soldOut: Boolean) {
        if (blockedOffline(forOrders = false)) return
        val server = serverMenu
            ?: return menuRepository.setOptionSoldOutForMenu(optionId, menuName, soldOut)
        sendSoldOut("option:$optionId:$menuName", { server.setOptionSoldOut(optionId, menuName, soldOut) })
    }

    // ---- 서버 메뉴 ------------------------------------------------------------------------

    /** 메뉴 탭을 열었거나 [다시 시도]를 눌렀다. */
    fun onMenuOpened() = loadMenu()

    private fun loadMenu() {
        val server = serverMenu ?: return
        if (loadingMenu || underMaintenance || !connected.value) return
        loadingMenu = true
        nextMenuLoad = clock() + HISTORY_POLL_MILLIS
        viewModelScope.launch {
            server.load()
            loadingMenu = false
        }
    }

    /** 서버가 받아들인 뒤에 목록이 바뀐다. 답이 올 때까지 같은 것은 다시 보내지 않는다. */
    private fun sendSoldOut(key: String, request: suspend () -> Result<Unit>, onDone: () -> Unit = {}) {
        if (!savingSoldOut.add(key)) return
        viewModelScope.launch {
            val result = request()
            savingSoldOut.remove(key)
            if (result.isSuccess) {
                failedRequests.remove(key)
                onDone()
            } else {
                failedRequests[key] = { sendSoldOut(key, request, onDone) }
                emit(OrderEvent.SoldOutFailed(key))
            }
        }
    }

    /** 거절하며 고른 "오늘만 품절로 바꾸기"(F4). 옛 서버는 "오늘만"을 몰라 그냥 품절이다. */
    private fun soldOutAfterReject(menuNames: List<String>) {
        val server = serverMenu ?: return
        val todayOnly = server.editable.value
        menus.value
            .filter { it.name in menuNames && !it.soldOut }
            .forEach { menu ->
                sendSoldOut("menu:${menu.id}", { server.setMenuSoldOut(menu.id, true, todayOnly) })
            }
    }

    // ---- 메뉴·옵션 추가 · 수정 · 삭제 (Figma 3.2) --------------------------------------------
    // 마감했을 때만 할 수 있다. 2차 비밀번호는 화면에서 먼저 묻는다.

    private val canEditMenus get() = store.value.status == StoreStatus.Closed

    /** 반영했으면 true. 서버 메뉴는 서버가 받아들여야 true다. */
    suspend fun saveMenu(original: String?, item: MenuItem): Boolean {
        val server = serverMenu
            ?: return canEditMenus && !blockedOffline(forOrders = false) && menuRepository.saveMenu(original, item)
        if (!canEditMenus || blockedOffline(forOrders = false)) return false
        val menuId = original?.let { name -> menus.value.firstOrNull { it.name == name }?.id ?: return false }
        return sendMenuEdit { server.saveMenu(menuId, item) } == MenuEdit.Done
    }

    fun onDeleteMenu(name: String) {
        if (!canEditMenus || blockedOffline(forOrders = false)) return
        val server = serverMenu
        if (server == null) {
            menuRepository.removeMenu(name)?.let { emit(OrderEvent.MenuDeleted(it)) }
            return
        }
        val index = menus.value.indexOfFirst { it.name == name }
        if (index < 0) return
        val removed = RemovedMenu(menus.value[index], index)
        viewModelScope.launch {
            if (sendMenuEdit { server.deleteMenu(removed.item.id) } == MenuEdit.Done) {
                emit(OrderEvent.MenuDeleted(removed))
            }
        }
    }

    /** 삭제 되돌리기. 앱 안의 메뉴는 그 사이 영업을 시작했어도 되돌릴 수 있고, 서버는 마감 중에만 받는다. */
    fun onRestoreMenu(removed: RemovedMenu) {
        if (blockedOffline(forOrders = false)) return
        val server = serverMenu ?: return menuRepository.restoreMenu(removed)
        viewModelScope.launch { sendMenuEdit { server.restoreMenu(removed.item.id) } }
    }

    suspend fun addOptionGroup(group: OptionGroup, menuNames: Set<String>): Boolean {
        val server = serverMenu
            ?: return canEditMenus && !blockedOffline(forOrders = false) &&
                menuRepository.addOptionGroup(group, menuNames)
        if (!canEditMenus || blockedOffline(forOrders = false) || !optionGroups.value.canAdd(group)) return false
        val menuIds = menus.value.filter { it.name in menuNames }.map { it.id }
        val result = sendMenuEdit { server.addOptionGroup(group, menuIds) }
        return result == MenuEdit.Done || result == MenuEdit.Kept
    }

    /** 서버 메뉴의 사진 올리기 */
    suspend fun uploadMenuPhoto(jpeg: ByteArray): Result<String> =
        serverMenu?.uploadPhoto(jpeg) ?: Result.failure(IllegalStateException("서버를 쓰지 않는다"))

    /** 편집 창을 닫아도 보낸 요청은 끝까지 간다. 실패는 알림으로 알린다. */
    private suspend fun sendMenuEdit(request: suspend () -> MenuEdit): MenuEdit = viewModelScope.async {
        request().also { result ->
            when (result) {
                MenuEdit.PinRequired -> emit(OrderEvent.MenuPinRequired)
                is MenuEdit.Rejected -> emit(OrderEvent.MenuChangeFailed(result.message))
                MenuEdit.Failed -> emit(OrderEvent.MenuChangeFailed(null))
                MenuEdit.Done, MenuEdit.Kept -> Unit
            }
        }
    }.await()

    // ---- 영업 상태 (Figma 3.1) ------------------------------------------------------------

    /** 영업 중으로 바꾼다. 확인창은 없다. */
    fun onOpenStore() {
        val event = when (store.value.status) {
            StoreStatus.Open -> return
            StoreStatus.Closed -> OrderEvent.StoreStarted
            is StoreStatus.Paused -> OrderEvent.StoreResumed(automatic = false)
        }
        if (blockedOffline()) return
        changeStore(RemoteStoreStatus.OPEN, retry = ::onOpenStore) {
            // 마감에서 시작할 때만 비운다. 같은 날 다시 열면 그날 내역은 남아 환불할 수 있다.
            if (event == OrderEvent.StoreStarted) historyFrom.value = businessDayStartOf(clock(), zone)
            store.value = StoreState(StoreStatus.Open)
            emit(event)
        }
    }

    fun onPauseClick() {
        if (blockedOffline()) return
        store.value = store.value.copy(dialog = StoreDialog.PauseSetup)
    }

    fun onPauseConfirm(minutes: Int?, reason: PauseReason) {
        if (store.value.dialog != StoreDialog.PauseSetup) return
        onStoreDialogDismiss()
        if (blockedOffline()) return
        pause(minutes, reason)
    }

    private fun pause(minutes: Int?, reason: PauseReason) {
        changeStore(
            RemoteStoreStatus.PAUSED,
            retry = { pause(minutes, reason) },
            pauseMinutes = minutes,
            pauseReason = reason,
        ) { saved ->
            val until = saved?.pauseUntil ?: minutes?.let { clock() + it * 60_000L }
            store.value = StoreState(StoreStatus.Paused(until, reason))
        }
    }

    fun onCloseClick() {
        if (store.value.status == StoreStatus.Closed || blockedOffline()) return
        // 되돌릴 수 있는 수락을 접수 대기로 세어 취소하지 않도록 먼저 확정한다.
        commitPending()
        if (showIfCloseBlocked()) return
        store.value = store.value.copy(dialog = StoreDialog.CloseConfirm)
    }

    /**
     * 제조 중 · 픽업 대기가 하나라도 남아 있으면 마감할 수 없다. 접수 대기를 취소하기 전에 확인해서,
     * 마감하지 못하는데 주문만 취소되는 일이 없게 한다.
     */
    private fun showIfCloseBlocked(): Boolean {
        val unfinished = unfinishedCount()
        if (unfinished == 0) return false
        store.value = store.value.copy(dialog = StoreDialog.CloseBlocked(unfinished))
        return true
    }

    private fun unfinishedCount(): Int = repository.orders.value.count {
        it.status == OrderStatus.ACCEPTED || it.status == OrderStatus.READY || it.orderNo in sendingAccept.value
    }

    private fun isBeingAccepted(orderNo: String): Boolean =
        orderNo in sendingAccept.value || undo.value?.let { it.orderNo == orderNo && it.kind == UndoKind.ACCEPTED } == true

    /** [마감하기]. 접수 대기가 남아 있으면 한 번 더 묻는다. */
    fun onCloseConfirm() {
        if (store.value.dialog != StoreDialog.CloseConfirm) return
        onStoreDialogDismiss()
        if (blockedOffline()) return
        closeUnlessPending()
    }

    private fun closeUnlessPending() {
        commitPending()
        if (showIfCloseBlocked()) return
        val waiting = repository.orders.value.count {
            it.status == OrderStatus.REQUESTED && it.orderNo !in sendingAccept.value
        }
        if (waiting > 0) {
            store.value = store.value.copy(dialog = StoreDialog.CloseWithPending(waiting))
        } else {
            close()
        }
    }

    private fun close() {
        if (showIfCloseBlocked()) return
        // 다시 시도할 때는 그 사이 접수 대기가 생겼을 수 있으므로 다시 확인한다.
        changeStore(RemoteStoreStatus.CLOSED, retry = ::closeUnlessPending) {
            store.value = StoreState(StoreStatus.Closed)
        }
    }

    /** [모두 취소하기]: 접수 대기를 모두 취소(전액 환불)한 뒤 마감한다. 하나라도 실패하면 마감하지 않는다. */
    fun onCancelPendingAndClose() {
        if (store.value.dialog !is StoreDialog.CloseWithPending) return
        store.value = store.value.copy(dialog = null)
        if (blockedOffline()) return
        commitPending()
        if (showIfCloseBlocked()) return
        val waiting = repository.orders.value.filter {
            it.status == OrderStatus.REQUESTED && it.orderNo !in sendingAccept.value
        }
        if (repository.isRemote) return rejectAllAndClose(waiting)
        viewModelScope.launch {
            var allCanceled = true
            for (order in waiting) {
                val canceled = cancelAndTransition(
                    orderNo = order.orderNo,
                    to = OrderStatus.REJECTED,
                    cancelReason = RejectReason.CLOSING_SOON.name,
                    successEvent = null,
                    rejectReason = RejectReason.CLOSING_SOON,
                )
                allCanceled = allCanceled && canceled
            }
            if (allCanceled) close()
        }
    }

    /** 서버의 접수 대기를 하나씩 거절한 뒤 마감한다(F5). 하나라도 남으면 마감하지 않는다. */
    private fun rejectAllAndClose(waiting: List<Order>) {
        viewModelScope.launch {
            var allGone = true
            for (order in waiting) {
                val gone = sending.add(order.orderNo) &&
                    perform(order, listOf(OrderAction.Reject(RejectReason.CLOSING_SOON)))
                allGone = allGone && gone
            }
            if (!allGone) return@launch
            // 그 사이 새로 들어온 주문이 있으면 다시 묻는다.
            repository.refresh()
            closeUnlessPending()
        }
    }

    fun onStoreDialogDismiss() {
        store.value = store.value.copy(dialog = null)
    }

    private fun reopenWhenPauseEnds() {
        val status = store.value.status as? StoreStatus.Paused ?: return
        val until = status.until ?: return
        if (clock() < until || changingStore || clock() < nextAutoReopen) return
        nextAutoReopen = clock() + AUTO_REOPEN_RETRY_MILLIS
        val gateway = storeGateway ?: return reopenAfterPause()
        val changesBefore = storeChanges
        viewModelScope.launch {
            val remote = gateway.fetchStatus().getOrNull()
            if (changesBefore != storeChanges || changingStore) return@launch
            // 다른 곳에서 마감했거나 중지를 늘렸으면 열지 않고 따라간다.
            if (remote != null && !pauseIsOver(remote)) follow(remote) else reopenAfterPause()
        }
    }

    private fun pauseIsOver(remote: RemoteStore): Boolean = remote.status == RemoteStoreStatus.PAUSED &&
        (!remote.tracksPause || remote.pauseUntil?.let { it <= clock() } == true)

    private fun reopenAfterPause() {
        // 실패하면 계속 다시 보내되, 알림은 한 번만 띄운다.
        changeStore(RemoteStoreStatus.OPEN, retry = ::onOpenStore, announceFailure = !autoReopenFailed) {
            store.value = store.value.copy(status = StoreStatus.Open)
            emit(OrderEvent.StoreResumed(automatic = true))
        }
    }

    /**
     * 서버를 쓰면 받아들여진 뒤에만 [apply]한다. 답을 기다리는 동안의 다른 변경은 무시한다.
     */
    private fun changeStore(
        to: RemoteStoreStatus,
        retry: () -> Unit,
        announceFailure: Boolean = true,
        pauseMinutes: Int? = null,
        pauseReason: PauseReason? = null,
        apply: (RemoteStore?) -> Unit,
    ) {
        val gateway = storeGateway ?: return apply(null)
        if (changingStore) return
        changingStore = true
        storeChanges += 1
        viewModelScope.launch {
            val result = gateway.changeStatus(to, pauseMinutes, pauseReason)
            changingStore = false
            if (result.isSuccess) {
                // 앞서 실패한 변경의 "다시 시도"가 지금 상태를 덮지 않게 한다.
                failedRequests.remove(STORE_RETRY_KEY)
                autoReopenFailed = false
                apply(result.getOrNull())
            } else if (activeOrdersRemain(result.exceptionOrNull())) {
                onServerRefusedClose(result.exceptionOrNull())
            } else {
                autoReopenFailed = true
                if (announceFailure) {
                    // 알림 없는 실패는 화면에 떠 있는 "다시 시도"의 할 일을 바꾸지 않는다.
                    failedRequests[STORE_RETRY_KEY] = retry
                    val message = (result.exceptionOrNull() as? ApiException.Rejected)?.serverMessage
                    emit(OrderEvent.StoreChangeFailed(message?.takeIf { it.isNotBlank() }))
                }
            }
        }
    }

    private fun activeOrdersRemain(error: Throwable?): Boolean =
        (error as? ApiException.Rejected)?.code == ApiCode.ACTIVE_ORDERS_REMAIN

    /** 화면에 아직 없던 주문이 서버에 있다. 최신 주문을 받은 뒤 무엇이 남았는지 알린다. */
    private suspend fun onServerRefusedClose(error: Throwable?) {
        if (repository.refresh()) onBoardReceived()
        if (showIfCloseBlocked()) return
        val waiting = repository.orders.value.count { it.status == OrderStatus.REQUESTED }
        store.value = store.value.copy(
            dialog = if (waiting > 0) {
                StoreDialog.CloseWithPending(waiting)
            } else {
                val remaining = (error as? ApiException.Rejected)?.data?.get("activeOrderCount")?.asInt ?: 1
                StoreDialog.CloseBlocked(remaining)
            },
        )
    }

    /** @return 서버의 상태를 알게 됐거나 서버를 쓰지 않으면 true */
    private suspend fun fetchStoreStatus(): Boolean {
        val gateway = storeGateway ?: return true
        val changesBefore = storeChanges
        val remote = gateway.fetchStatus().getOrNull() ?: return false
        nextStoreSync = clock() + STORE_SYNC_MILLIS
        if (changesBefore != storeChanges || changingStore) return true
        follow(remote)
        return true
    }

    /** 서버가 아는 상태를 화면에 옮긴다. */
    private fun follow(remote: RemoteStore) {
        val current = store.value.status
        val status = when (remote.status) {
            RemoteStoreStatus.OPEN -> StoreStatus.Open
            RemoteStoreStatus.CLOSED -> StoreStatus.Closed
            RemoteStoreStatus.PAUSED -> if (remote.tracksPause) {
                StoreStatus.Paused(remote.pauseUntil, remote.pauseReason)
            } else {
                // 옛 서버는 중지 중인 것만 안다. 여기서 중지한 것이면 시각과 사유를 그대로 둔다.
                current as? StoreStatus.Paused ?: StoreStatus.Paused(null, null)
            }
        }
        if (status == current) return
        // 중지 시간이 다 되어 서버가 연 것이다. 시계 차이는 1분까지 봐준다.
        val until = (current as? StoreStatus.Paused)?.until
        val resumed = status == StoreStatus.Open && until != null && until - clock() <= 60_000L
        // 중지 내용만 바뀌었으면 떠 있는 창을 닫지 않는다.
        store.value = if (status is StoreStatus.Paused && current is StoreStatus.Paused) {
            store.value.copy(status = status)
        } else {
            StoreState(status)
        }
        if (resumed) emit(OrderEvent.StoreResumed(automatic = true))
    }

    /** 다른 곳에서 바꾼 상태를 따라간다. 실패하면 조용히 다음 차례에 다시 묻는다. */
    private fun syncStoreIfDue() {
        if (storeGateway == null || syncingStore || clock() < nextStoreSync) return
        syncingStore = true
        nextStoreSync = clock() + STORE_SYNC_MILLIS
        viewModelScope.launch {
            fetchStoreStatus()
            syncingStore = false
        }
    }

    // ---- 접수 대기 -----------------------------------------------------------------------

    /** 수락: 카드는 바로 옮기고, 10초 뒤에 확정한다. 접수 기한이 얼마 남지 않았으면 바로 확정한다. */
    fun onAccept(orderNo: String) {
        if (blockedOffline() || orderNo in sending) return
        if (undo.value?.orderNo == orderNo) return
        markSeen(orderNo)
        if (showIfCanceledByCustomer(orderNo)) return
        // 10초 안에 다른 카드를 처리하면 앞 건은 바로 확정한다.
        commitPending()
        val order = repository.get(orderNo) ?: return
        if (order.status != OrderStatus.REQUESTED) return
        if (!repository.isRemote && isExpired(order)) {
            dialog.value = OrderDialog.Expired(order)
            autoCancel(order)
            return
        }
        val remaining = order.requestRemainingMillis(clock()) ?: 0L
        val accepted = { emit(OrderEvent.Accepted(order.pickupNo)) }
        if (remaining > UNDO_SECONDS * 1_000L + UNDO_SEND_MARGIN_MILLIS) {
            startUndo(order, UndoKind.ACCEPTED)
        } else if (repository.isRemote) {
            // 기한이 빠듯하면 서버가 받아들인 뒤에 옮긴다.
            send(order, OrderAction.Accept, onDone = accepted)
        } else if (repository.transition(orderNo, OrderStatus.ACCEPTED) == TransitionResult.APPLIED) {
            accepted()
        }
    }

    fun onRejectClick(orderNo: String) {
        if (blockedOffline()) return
        markSeen(orderNo)
        if (showIfCanceledByCustomer(orderNo)) return
        val order = repository.get(orderNo) ?: return
        if (!OrderTransitions.canTransition(order.status, OrderStatus.REJECTED)) return
        if (repository.isRemote && !canRespondToRequest(order)) {
            refreshAfterDeadline(order)
            return
        }
        dialog.value = OrderDialog.Reject(order)
        if (repository.isRemote && order.totalPrice == 0) fillAmount(orderNo)
    }

    /** 창은 바로 열고, 금액은 받는 대로 채운다. */
    private fun fillAmount(orderNo: String) {
        viewModelScope.launch {
            repository.loadAmount(orderNo)
            val open = dialog.value as? OrderDialog.Reject ?: return@launch
            val priced = repository.get(orderNo) ?: return@launch
            if (open.order.orderNo == orderNo && priced.status == OrderStatus.REQUESTED) {
                dialog.value = OrderDialog.Reject(priced)
            }
        }
    }

    fun onRejectConfirm(reason: RejectReason, soldOutMenus: List<String> = emptyList()) {
        val target = dialog.value as? OrderDialog.Reject ?: return
        dialog.value = null
        if (blockedOffline() || showIfCanceledByCustomer(target.order.orderNo)) return
        if (repository.isRemote) {
            // 환불은 서버가 거절과 함께 한다(F3). "오늘만 품절"은 거절이 된 뒤에 보낸다(F4).
            val order = repository.get(target.order.orderNo) ?: return
            val sellOut = if (reason == RejectReason.OUT_OF_STOCK) soldOutMenus else emptyList()
            if (order.status == OrderStatus.REQUESTED) {
                send(order, OrderAction.Reject(reason)) {
                    emit(OrderEvent.Rejected(order.pickupNo))
                    soldOutAfterReject(sellOut)
                }
            }
            return
        }
        cancelPaymentThenTransition(
            orderNo = target.order.orderNo,
            to = OrderStatus.REJECTED,
            cancelReason = reason.name,
            rejectReason = reason,
            soldOutMenus = if (reason == RejectReason.OUT_OF_STOCK) soldOutMenus else emptyList(),
            successEvent = OrderEvent.Rejected(target.order.pickupNo),
        )
    }

    /** 접수 기한 2분 전과 1분 전에 한 번씩 알린다. 데모 주문의 기한이 지나면 앱에서 취소한다. */
    fun onTick() {
        if (underMaintenance) return
        // 끊겨 있으면 자동으로 열거나 취소(환불)하지 않는다. 남은 시간 알림은 그대로 울린다.
        if (connected.value) reopenWhenPauseEnds()
        // 아직 불러오지 못한 주문은 건드리지 않는다.
        if (load.value != BoardLoad.DONE) return

        repository.orders.value
            .filter { it.status == OrderStatus.REQUESTED && !isBeingAccepted(it.orderNo) }
            .forEach(::warnBeforeAutoCancel)

        if (!connected.value) return
        syncStoreIfDue()
        pollBoardIfDue()
        if (clock() >= nextHistoryPoll) refreshHistory()
        if (clock() >= nextMenuLoad) loadMenu()
        // 서버 주문의 자동 취소와 환불은 서버가 한다(B3). 앱에서 취소한 것처럼 바꾸지 않는다.
        if (repository.isRemote) return

        repository.orders.value
            .filter { it.status == OrderStatus.REQUESTED && isExpired(it) && it.orderNo !in failedAutoCancels }
            .forEach { order ->
                // 거절 사유를 고르는 중이었다면 창을 바꿔서 알려준다.
                val open = dialog.value
                if (open is OrderDialog.Reject && open.order.orderNo == order.orderNo) {
                    dialog.value = OrderDialog.Expired(order)
                }
                autoCancel(order)
            }
    }

    /**
     * 두 기준을 한꺼번에 지난 주문(늦게 받은 주문 등)은 한 번만 알린다.
     * 접수 기한을 모르거나 이미 지난 주문은 알리지 않는다.
     */
    private fun warnBeforeAutoCancel(order: Order) {
        val remaining = order.requestRemainingMillis(clock())?.takeIf { it > 0 } ?: return
        val passed = AUTO_CANCEL_WARNINGS_MILLIS
            .map { order.orderNo to it }
            .filter { (_, before) -> remaining <= before }
        if (warnedAutoCancel.containsAll(passed)) return
        warnedAutoCancel += passed
        emit(OrderEvent.AutoCancelSoon(order.pickupNo))
    }

    private fun pollBoardIfDue() {
        if (!repository.isRemote || pollingBoard || clock() < nextBoardPoll) return
        pollingBoard = true
        nextBoardPoll = clock() + BOARD_POLL_MILLIS
        viewModelScope.launch {
            if (repository.refresh()) {
                onBoardReceived()
            } else if (clock() - lastBoardSuccess >= BOARD_STALE_MILLIS) {
                boardStale.value = true
                onUndo()
            }
            pollingBoard = false
        }
    }

    private fun onBoardReceived() {
        lastBoardSuccess = clock()
        nextBoardPoll = clock() + BOARD_POLL_MILLIS
        if (boardStale.value) {
            boardStale.value = false
            if (connected.value) emit(OrderEvent.Reconnected)
        }
    }

    /**
     * 서버에 [actions]를 차례로 보낸다. 서버가 받아들인 뒤에 [onDone]을 부르고,
     * 답이 올 때까지 같은 주문은 다시 보내지 않는다.
     */
    private fun send(order: Order, vararg actions: OrderAction, onDone: () -> Unit = {}) {
        if (!sending.add(order.orderNo)) return
        val requested = actions.toList()
        viewModelScope.launch { perform(order, requested, onDone) }
    }

    /**
     * [sending]에 넣은 주문의 처리를 보낸다.
     *
     * @return 실패하지 않았으면(처리됐거나 고객이 취소했으면) true
     */
    private suspend fun perform(order: Order, actions: List<OrderAction>, onDone: () -> Unit = {}): Boolean {
        val orderNo = order.orderNo
        var result: ActionResult = ActionResult.Done
        var remaining = actions
        while (result == ActionResult.Done && remaining.isNotEmpty()) {
            val action = remaining.first()
            val latest = repository.get(orderNo)
            result = if (
                (action == OrderAction.Accept || action is OrderAction.Reject) &&
                latest?.status == OrderStatus.REQUESTED && !canRespondToRequest(latest)
            ) {
                ActionResult.RequestExpired
            } else {
                repository.send(orderNo, action)
            }
            if (result == ActionResult.Done) remaining = remaining.drop(1)
        }
        val current = repository.get(orderNo)
        val canceled = current?.takeIf { it.status == OrderStatus.CUSTOMER_CANCELED }
        val expired = current?.takeIf { it.status == OrderStatus.AUTO_CANCELED }
        val failed = if (canceled == null && expired == null) result as? ActionResult.Failed else null
        when {
            expired != null -> {
                waitingOrderNos = waitingOrderNos - orderNo
                failedRequests.remove(orderNo)
                dialog.value = OrderDialog.Expired(expired)
            }
            canceled != null -> {
                // 고객이 먼저 취소했다(F9). 알림 대신 창으로 알린다.
                waitingOrderNos = waitingOrderNos - orderNo
                failedRequests.remove(orderNo)
                dialog.value = OrderDialog.CustomerCanceled(canceled)
            }
            result == ActionResult.RejectedByStore -> {
                waitingOrderNos = waitingOrderNos - orderNo
                failedRequests.remove(orderNo)
                onRejectedElsewhere(current ?: order)
                nextBoardPoll = 0
            }
            result == ActionResult.RequestExpired -> {
                failedRequests.remove(orderNo)
                refreshAfterDeadline(order)
            }
            failed != null -> {
                val left = remaining.toTypedArray()
                failedRequests[orderNo] = {
                    repository.get(orderNo)?.let { send(it, *left, onDone = onDone) }
                }
                emit(OrderEvent.OrderActionFailed(orderNo, order.pickupNo, failed.serverMessage))
                // 서버의 지금 상태를 바로 다시 받는다.
                nextBoardPoll = 0
            }
            else -> {
                waitingOrderNos = waitingOrderNos - orderNo
                failedRequests.remove(orderNo)
                onDone()
            }
        }
        sending.remove(orderNo)
        // 수락이 되지 않았으면 그 위에 누른 "조리 완료"도 보내지 않는다.
        if (orderNo in sendingAccept.value && repository.get(orderNo)?.status != OrderStatus.ACCEPTED &&
            undo.value?.orderNo == orderNo
        ) {
            onUndo()
        }
        sendingAccept.value = sendingAccept.value - orderNo
        sendingReady.value = sendingReady.value - orderNo
        return failed == null && result != ActionResult.RequestExpired
    }

    private fun canRespondToRequest(order: Order) = (order.requestRemainingMillis(clock()) ?: 0L) > 0L

    private fun isExpired(order: Order) = order.requestRemainingMillis(clock()) == 0L

    private fun refreshAfterDeadline(order: Order) {
        if (order.requestDeadlineAt != null) emit(OrderEvent.RequestDeadlinePassed(order.pickupNo))
        nextBoardPoll = 0
    }

    private fun autoCancel(order: Order) {
        cancelPaymentThenTransition(
            orderNo = order.orderNo,
            to = OrderStatus.AUTO_CANCELED,
            cancelReason = AUTO_CANCEL_REASON_CODE,
            successEvent = OrderEvent.AutoCanceled(order.pickupNo),
            onFailure = { failedAutoCancels += order.orderNo },
        )
    }

    // ---- 제조중 --------------------------------------------------------------------------

    /** 조리 완료: 카드는 바로 옮기고, 10초 뒤에 확정한다. */
    fun onCooked(orderNo: String) {
        if (blockedOffline() || (orderNo in sending && orderNo !in sendingAccept.value)) return
        // 10초 안에 다른 카드를 처리하면 앞 건은 바로 확정한다.
        commitPending()
        val order = repository.get(orderNo) ?: return
        // 방금 확정해 답을 기다리는 수락은 제조중으로 본다.
        val status = if (orderNo in sendingAccept.value) OrderStatus.ACCEPTED else order.status
        if (!OrderTransitions.canTransition(status, OrderStatus.READY)) return
        startUndo(order, UndoKind.COOKED)
    }

    private fun startUndo(order: Order, kind: UndoKind) {
        undo.value = UndoState(order.orderNo, order.pickupNo, UNDO_SECONDS, clock(), kind)
        undoJob = viewModelScope.launch {
            for (left in UNDO_SECONDS - 1 downTo 1) {
                delay(1_000)
                undo.value = undo.value?.copy(secondsLeft = left)
            }
            delay(1_000)
            commitPending()
        }
    }

    /** [되돌리기]: 아직 확정하지 않은 처리를 취소한다. */
    fun onUndo() {
        undoJob?.cancel()
        undo.value = null
    }

    private fun commitPending() {
        val waiting = undo.value ?: return
        undoJob?.cancel()
        val order = repository.get(waiting.orderNo)
        when (waiting.kind) {
            UndoKind.ACCEPTED -> if (!repository.isRemote) {
                repository.transition(waiting.orderNo, OrderStatus.ACCEPTED)
            } else if (order?.status == OrderStatus.REQUESTED && order.orderNo !in sending) {
                // 답이 올 때까지 제조중에 그대로 보여준다.
                sendingAccept.value = sendingAccept.value + (order.orderNo to waiting.movedAt)
                send(order, OrderAction.Accept)
            }
            UndoKind.COOKED -> if (!repository.isRemote) {
                repository.transition(waiting.orderNo, OrderStatus.READY)
            } else if (order?.status == OrderStatus.ACCEPTED) {
                sendingReady.value = sendingReady.value + (order.orderNo to waiting.movedAt)
                send(order, OrderAction.Ready)
            }
        }
        undo.value = null
    }

    // ---- 픽업 대기 -----------------------------------------------------------------------

    fun onPickedUp(orderNo: String) {
        if (blockedOffline()) return
        if (repository.isRemote) return pickUpRemote(orderNo)
        if (undo.value?.orderNo == orderNo) commitPending()
        val order = repository.get(orderNo) ?: return
        if (repository.transition(orderNo, OrderStatus.COMPLETED) == TransitionResult.APPLIED) {
            emit(OrderEvent.PickedUp(order.pickupNo))
        }
    }

    private fun pickUpRemote(orderNo: String) {
        if (orderNo in sending) return
        val order = repository.get(orderNo) ?: return
        val done: () -> Unit = { emit(OrderEvent.PickedUp(order.pickupNo)) }
        val waiting = undo.value?.takeIf { it.orderNo == orderNo && it.kind == UndoKind.COOKED }
        if (waiting == null) {
            if (order.status == OrderStatus.READY) send(order, OrderAction.Complete, onDone = done)
            return
        }
        // 되돌리기 시간 안이면 조리 완료부터 차례로 보낸다.
        onUndo()
        sendingReady.value = sendingReady.value + (orderNo to waiting.movedAt)
        send(order, OrderAction.Ready, OrderAction.Complete, onDone = done)
    }

    fun onNoShowClick(orderNo: String) {
        if (blockedOffline()) return
        val order = repository.get(orderNo) ?: return
        if (!canMarkNoShow(order)) return
        dialog.value = OrderDialog.NoShow(order)
    }

    /** 미수령 정리는 환불하지 않으므로 결제 취소를 부르지 않는다. */
    fun onNoShowConfirm() {
        val target = dialog.value as? OrderDialog.NoShow ?: return
        dialog.value = null
        if (blockedOffline()) return
        if (repository.isRemote) {
            val order = repository.get(target.order.orderNo) ?: return
            if (canMarkNoShow(order)) {
                send(order, OrderAction.Cleanup) { emit(OrderEvent.NoShowed(order.pickupNo)) }
            }
            return
        }
        if (repository.transition(target.order.orderNo, OrderStatus.NO_SHOW) == TransitionResult.APPLIED) {
            emit(OrderEvent.NoShowed(target.order.pickupNo))
        }
    }

    private fun canMarkNoShow(order: Order): Boolean =
        OrderTransitions.canTransition(order.status, OrderStatus.NO_SHOW) && order.isPickupOverdue(clock())

    // ---- 환불 (픽업 완료 · 미수령, 전액) ----------------------------------------------------

    fun onRefundClick(orderNo: String) {
        if (blockedOffline()) return
        val order = repository.get(orderNo) ?: return
        if (!OrderTransitions.canTransition(order.status, OrderStatus.REFUNDED)) return
        if (repository.isRemote) return askRefund(order)
        dialog.value = OrderDialog.Refund(order)
    }

    /** 환불할 수 있는지와 금액을 서버에 물은 뒤에 창을 연다. */
    private fun askRefund(order: Order) {
        val orderNo = order.orderNo
        if (!sending.add(orderNo)) return
        viewModelScope.launch {
            val check = repository.checkRefund(orderNo)
            sending.remove(orderNo)
            when (check) {
                is RefundCheck.Allowed -> if (dialog.value == null) {
                    dialog.value = OrderDialog.Refund(order.copy(totalPrice = check.amount))
                }
                is RefundCheck.Blocked -> emit(OrderEvent.RefundBlocked(check.why))
                is RefundCheck.Failed -> {
                    failedRequests[orderNo] = { repository.get(orderNo)?.let(::askRefund) }
                    emit(OrderEvent.OrderActionFailed(orderNo, order.pickupNo, check.serverMessage))
                }
            }
        }
    }

    private fun sendRefund(order: Order, request: RefundRequest) {
        val orderNo = order.orderNo
        if (!sending.add(orderNo)) return
        viewModelScope.launch {
            val result = repository.refund(orderNo, request)
            sending.remove(orderNo)
            failedRequests.remove(orderNo)
            when (result) {
                RefundResult.Succeeded -> emit(OrderEvent.Refunded(order.pickupNo, request.amount))
                RefundResult.Processing -> emit(OrderEvent.RefundProcessing(order.pickupNo, request.amount))
                RefundResult.NeedsAttention -> emit(OrderEvent.RefundNeedsAttention(order.pickupNo))
                is RefundResult.Failed -> {
                    // 같은 키로 다시 보내야 답을 못 받은 환불이 두 번 되지 않는다.
                    if (result.retryable) failedRequests[orderNo] = { sendRefund(order, request) }
                    emit(
                        OrderEvent.OrderActionFailed(orderNo, order.pickupNo, result.serverMessage, result.retryable),
                    )
                }
            }
        }
    }

    fun onRefundConfirm(reason: RefundReason, memo: String = "") {
        val target = dialog.value as? OrderDialog.Refund ?: return
        dialog.value = null
        if (blockedOffline()) return
        if (repository.isRemote) {
            sendRefund(
                target.order,
                RefundRequest(target.order.totalPrice, reason, memo, UUID.randomUUID().toString()),
            )
            return
        }
        cancelPaymentThenTransition(
            orderNo = target.order.orderNo,
            to = OrderStatus.REFUNDED,
            cancelReason = "$REFUND_REASON_CODE:${reason.name}",
            successEvent = OrderEvent.Refunded(target.order.pickupNo, target.order.totalPrice),
        )
    }

    fun onDialogDismiss() {
        // 고객 취소를 확인하면 카드를 바로 뺀다.
        (dialog.value as? OrderDialog.CustomerCanceled)?.let { leaving.value = leaving.value - it.order.orderNo }
        dialog.value = null
    }

    /** 처리하지 못한 요청을 다시 보낸다(Figma 1.3.6). */
    fun retry(orderNo: String) {
        if (blockedOffline()) return
        failedRequests.remove(orderNo)?.invoke()
    }

    // ---- 개발 빌드 전용 ----------------------------------------------------------------------

    /** 예시 주문 1건을 접수 대기에 추가한다. 나중에 이 함수와 푸터의 버튼만 지우면 된다. */
    fun addTestOrder() {
        if (repository.isRemote || blockedOffline()) return
        // 잠시 중지·마감 중에는 서버가 새 주문을 막는 것처럼 받지 않는다.
        if (store.value.status != StoreStatus.Open) {
            emit(OrderEvent.OrdersNotAccepted)
            return
        }
        // 고객은 품절·숨김·삭제한 메뉴와 품절 옵션을 주문할 수 없다: 해당 줄을 빼고, 남는 게 없으면 다음 예시를 쓴다.
        val unavailable = menuRepository.unavailableNames()
        repeat(TEST_ORDER_TRIES) {
            val template = MockOrders.testOrder(testOrderSeq++, clock())
            val lines = template.lines.filter { line ->
                line.name !in unavailable &&
                    line.options.none { menuRepository.isOptionSoldOutFor(it, line.name) }
            }
            if (lines.isNotEmpty()) {
                repository.add(template.copy(lines = lines, totalPrice = lines.sumOf { it.amount }))
                return
            }
        }
        emit(OrderEvent.OrdersNotAccepted)
    }

    /** 가장 오래된 접수 대기를 [delayMillis] 뒤에 고객이 취소한 것처럼 바꾼다. */
    fun cancelByCustomerForTest(delayMillis: Long = 0) {
        if (repository.isRemote || blockedOffline()) return
        val target = repository.orders.value
            .filter { it.status == OrderStatus.REQUESTED }
            .minByOrNull { it.createdAt } ?: return
        viewModelScope.launch {
            delay(delayMillis)
            repository.transition(target.orderNo, OrderStatus.CUSTOMER_CANCELED)
        }
    }

    // ---- 내부 ----------------------------------------------------------------------------

    private fun emit(event: OrderEvent) {
        eventChannel.trySend(event)
    }

    private fun cancelPaymentThenTransition(
        orderNo: String,
        to: OrderStatus,
        cancelReason: String,
        successEvent: OrderEvent,
        rejectReason: RejectReason? = null,
        soldOutMenus: List<String> = emptyList(),
        onFailure: () -> Unit = {},
    ) {
        viewModelScope.launch {
            cancelAndTransition(orderNo, to, cancelReason, successEvent, rejectReason, soldOutMenus, onFailure)
        }
    }

    /**
     * 결제 취소가 성공했을 때만 상태를 바꾼다. 실패하면 상태는 그대로 두고 알린다.
     *
     * @return 상태를 바꿨으면 true
     */
    private suspend fun cancelAndTransition(
        orderNo: String,
        to: OrderStatus,
        cancelReason: String,
        successEvent: OrderEvent?,
        rejectReason: RejectReason? = null,
        soldOutMenus: List<String> = emptyList(),
        onFailure: () -> Unit = {},
    ): Boolean {
        if (!inFlight.add(orderNo)) return false
        try {
            val order = repository.get(orderNo)
            if (order == null || !OrderTransitions.canTransition(order.status, to)) return false
            // 결제 취소 금액은 항상 주문 전액 (부분 취소/환불 없음)
            val cancel = paymentGateway.cancel(orderNo, cancelReason, order.totalPrice)
            if (cancel.isFailure) {
                onFailure()
                failedRequests[orderNo] = {
                    cancelPaymentThenTransition(
                        orderNo, to, cancelReason,
                        successEvent ?: OrderEvent.Rejected(order.pickupNo),
                        rejectReason, soldOutMenus, onFailure,
                    )
                }
                emit(OrderEvent.PaymentCancelFailed(orderNo, order.pickupNo))
                return false
            }
            val result = repository.transition(orderNo, to, rejectReason, soldOutMenus)
            if (result != TransitionResult.APPLIED) return false
            // 거절하며 "오늘만 품절로 바꾸기"를 고른 메뉴
            soldOutMenus.forEach { menuRepository.setSoldOut(it, true) }
            successEvent?.let(::emit)
            return true
        } finally {
            inFlight.remove(orderNo)
        }
    }

    companion object {
        const val UNDO_SECONDS = 10

        /** 되돌리기가 끝난 뒤 수락을 보낼 여유. 접수 기한이 이보다 빠듯하면 수락을 바로 확정한다. */
        const val UNDO_SEND_MARGIN_MILLIS = 3_000L
        const val CANCELED_CARD_MILLIS = 5_000L
        const val STORE_RETRY_KEY = "store-status"
        const val STORE_SYNC_MILLIS = 30_000L
        const val LOAD_RETRY_MILLIS = 3_000L
        const val BOARD_POLL_MILLIS = 3_000L
        const val BOARD_STALE_MILLIS = 15_000L
        const val HISTORY_POLL_MILLIS = 60_000L

        /** 예시 주문에서 환불 기간이 지난 것으로 보는 날 수 */
        const val EXAMPLE_REFUND_DAYS = 3L
        const val AUTO_REOPEN_RETRY_MILLIS = 10_000L
        private const val SKELETON_AFTER_MILLIS = 1_000L
        private const val SLOW_AFTER_MILLIS = 10_000L
        private const val TEST_ORDER_TRIES = 3
        private const val REFUND_REASON_CODE = "REFUND_BY_OWNER"
        private const val AUTO_CANCEL_REASON_CODE = "AUTO_CANCEL_TIMEOUT"
        /** 자동 취소까지 남은 시간이 이만큼 될 때마다 알린다. */
        val AUTO_CANCEL_WARNINGS_MILLIS = listOf(2 * 60_000L, 60_000L)

        val Factory = viewModelFactory {
            initializer {
                val now = System.currentTimeMillis()
                OrderViewModel(
                    repository = (this[APPLICATION_KEY] as OrmoApplication).orderRepository
                        ?: InMemoryOrderRepository(MockOrders.initialOrders(now)),
                    // 실제 연동 시 여기서 BE 호출 구현으로 교체한다. (README 참고)
                    paymentGateway = FakePaymentGateway(),
                    menuRepository = InMemoryMenuRepository(MockMenus.initial, MockOptions.initial),
                    storeGateway = (this[APPLICATION_KEY] as OrmoApplication).storeGateway,
                    serverMenu = (this[APPLICATION_KEY] as OrmoApplication).menuGateway,
                )
            }
        }
    }
}
