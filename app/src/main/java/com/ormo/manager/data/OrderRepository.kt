package com.ormo.manager.data

import com.ormo.manager.domain.Order
import com.ormo.manager.domain.OrderStatus
import com.ormo.manager.domain.OrderTransitions
import com.ormo.manager.domain.RefundReason
import com.ormo.manager.domain.RejectReason
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class TransitionResult { APPLIED, NOT_FOUND, NOT_ALLOWED, REASON_REQUIRED }

/** 서버에 보내는 주문 처리 */
sealed interface OrderAction {
    data object Accept : OrderAction
    data object Ready : OrderAction
    data object Complete : OrderAction

    /** 거절. 환불은 서버가 한다. */
    data class Reject(val reason: RejectReason) : OrderAction

    /** 미수령 정리. 환불하지 않는다. */
    data object Cleanup : OrderAction
}

/** 환불하기 전에 서버에 물어본 결과 */
sealed interface RefundCheck {
    /** @param amount 지금 환불할 수 있는 금액(남은 전액) */
    data class Allowed(val amount: Int) : RefundCheck

    data class Blocked(val why: RefundBlock) : RefundCheck

    /** 물어보지 못했다. */
    data class Failed(val serverMessage: String? = null) : RefundCheck
}

enum class RefundBlock { PROCESSING, NEEDS_ATTENTION, ALREADY_REFUNDED, EXPIRED, UNAVAILABLE }

/** @param key 같은 환불을 다시 보낼 때는 같은 값이어야 두 번 환불되지 않는다. */
data class RefundRequest(val amount: Int, val reason: RefundReason, val memo: String, val key: String)

sealed interface RefundResult {
    data object Succeeded : RefundResult

    /** 요청은 받아졌고 결제 취소가 아직 끝나지 않았다. */
    data object Processing : RefundResult

    data object NeedsAttention : RefundResult

    /** @param retryable 같은 요청을 다시 보내 볼 수 있다. */
    data class Failed(val serverMessage: String? = null, val retryable: Boolean = true) : RefundResult
}

sealed interface ActionResult {
    data object Done : ActionResult

    /** 그 사이 고객이 취소했다. [OrderRepository.orders]에도 반영돼 있다. */
    data object CanceledByCustomer : ActionResult

    /** 그 사이 서버가 자동으로 취소했다. [OrderRepository.orders]에도 반영돼 있다. */
    data object AutoCanceled : ActionResult

    /** 다른 기기에서 먼저 거절했다. [OrderRepository.orders]에도 반영돼 있다. */
    data object RejectedByStore : ActionResult

    /** 접수 기한이 지났고 서버 자동취소 처리를 기다린다. */
    data object RequestExpired : ActionResult

    /** @param serverMessage 서버가 알려준 이유를 그대로 보여줄 때만 */
    data class Failed(val serverMessage: String? = null) : ActionResult
}

interface OrderRepository {
    val orders: StateFlow<List<Order>>

    /** 서버의 주문이면 true. 주기적으로 [refresh]하고, 처리는 [send]로 보낸다. */
    val isRemote: Boolean get() = false

    /**
     * 로그인해 들어올 때 처음 한 번 부른다. 앱 메모리 저장소는 할 것이 없다.
     */
    suspend fun load() {}

    /** 주문을 다시 받아 온다. 받지 못했으면 false(주문은 그대로 둔다). */
    suspend fun refresh(): Boolean = true

    /** 서버에 처리를 보낸다([isRemote]일 때만). 성공하면 [orders]에 반영한 뒤 돌려준다. */
    suspend fun send(orderNo: String, action: OrderAction): ActionResult = ActionResult.Failed()

    /** 환불할 수 있는지 묻는다([isRemote]일 때만). */
    suspend fun checkRefund(orderNo: String): RefundCheck = RefundCheck.Failed()

    /** 환불을 요청한다([isRemote]일 때만). 받아들여지면 [orders]에 반영한 뒤 돌려준다. */
    suspend fun refund(orderNo: String, request: RefundRequest): RefundResult = RefundResult.Failed()

    /** 끝난 주문(오늘 내역)을 받아 온다. 받지 못했으면 false */
    suspend fun refreshHistory(): Boolean = true

    /**
     * 그 영업일에 끝난 주문을 받아 [orders]에 채우고 주문번호를 돌려준다(주문 내역의 날짜 선택).
     * 받지 못했으면 null. 이 목록에는 진행 중인 주문이 없다.
     */
    suspend fun loadDay(date: LocalDate): List<String>? = emptyList()

    /** 끝난 주문의 환불이 끝났는지 확인해 [orders]에 반영한다. */
    suspend fun loadDetail(orderNo: String) {}

    /** 아직 모르는 주문 금액을 받아 [orders]에 채운다. 못 받으면 그대로 둔다. */
    suspend fun loadAmount(orderNo: String) {}

    fun get(orderNo: String): Order?

    fun add(order: Order)

    /**
     * 주문 상태를 바꾼다. 허용되지 않은 전이는 [TransitionResult.NOT_ALLOWED]로 무시한다.
     * REJECTED로 바꿀 때는 [rejectReason]이 필수다.
     */
    fun transition(
        orderNo: String,
        to: OrderStatus,
        rejectReason: RejectReason? = null,
        soldOutMenus: List<String> = emptyList(),
    ): TransitionResult
}

/** 앱 메모리에만 저장하는 Repository. 상태 전이 검증은 [OrderTransitions]를 따른다. */
class InMemoryOrderRepository(
    initial: List<Order> = emptyList(),
    private val zone: ZoneId = ZoneId.systemDefault(),
    private val clock: () -> Long = System::currentTimeMillis,
) : OrderRepository {

    private val lock = Any()
    private val state = MutableStateFlow(initial)

    // updatedAt이 항상 단조 증가하도록 보장해서, 같은 밀리초에 처리한 주문도 순서가 유지된다.
    private var lastStamp: Long = initial.maxOfOrNull { it.updatedAt } ?: Long.MIN_VALUE

    override val orders: StateFlow<List<Order>> = state.asStateFlow()

    override fun get(orderNo: String): Order? = state.value.firstOrNull { it.orderNo == orderNo }

    /**
     * 앱 안에는 이 앱이 만든 주문뿐이라, 오늘이 아닌 날은 예시 주문을 채워 보여 준다.
     * 오늘은 앱 안의 끝난 주문이다.
     */
    override suspend fun loadDay(date: LocalDate): List<String> = synchronized(lock) {
        val today = Instant.ofEpochMilli(clock()).atZone(zone).toLocalDate()
        if (date.isBefore(today)) MockOrders.endedOn(date, zone).forEach(::add)
        state.value
            .filter { !it.status.isOnBoard && Instant.ofEpochMilli(it.createdAt).atZone(zone).toLocalDate() == date }
            .map { it.orderNo }
    }

    override fun add(order: Order) = synchronized(lock) {
        if (state.value.none { it.orderNo == order.orderNo }) {
            state.value = state.value + order
        }
    }

    override fun transition(
        orderNo: String,
        to: OrderStatus,
        rejectReason: RejectReason?,
        soldOutMenus: List<String>,
    ): TransitionResult = synchronized(lock) {
        val current = state.value.firstOrNull { it.orderNo == orderNo }
            ?: return@synchronized TransitionResult.NOT_FOUND
        if (!OrderTransitions.canTransition(current.status, to)) {
            return@synchronized TransitionResult.NOT_ALLOWED
        }
        if (to == OrderStatus.REJECTED && rejectReason == null) {
            return@synchronized TransitionResult.REASON_REQUIRED
        }
        val stamp = maxOf(clock(), lastStamp + 1)
        lastStamp = stamp
        val closes = !to.isOnBoard && to != OrderStatus.REFUNDED
        val updated = current.copy(
            status = to,
            updatedAt = stamp,
            rejectReason = if (to == OrderStatus.REJECTED) rejectReason else current.rejectReason,
            soldOutMenus = if (to == OrderStatus.REJECTED) soldOutMenus else current.soldOutMenus,
            acceptedAt = if (to == OrderStatus.ACCEPTED) stamp else current.acceptedAt,
            readyAt = if (to == OrderStatus.READY) stamp else current.readyAt,
            closedAt = if (closes) stamp else current.closedAt,
            closedAs = if (closes) to else current.closedAs,
            refundedAt = if (to == OrderStatus.REFUNDED) stamp else current.refundedAt,
        )
        state.value = state.value.map { if (it.orderNo == orderNo) updated else it }
        TransitionResult.APPLIED
    }
}
