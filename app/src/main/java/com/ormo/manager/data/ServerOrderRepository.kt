package com.ormo.manager.data

import com.ormo.manager.domain.Order
import com.ormo.manager.domain.OrderLine
import com.ormo.manager.domain.OrderStatus
import com.ormo.manager.domain.RejectReason
import com.ormo.manager.network.ApiClient
import com.ormo.manager.network.ApiCode
import com.ormo.manager.network.ApiException
import com.ormo.manager.network.HttpMethod
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset

/** MS-20 응답 */
private data class BoardResponse(val serverTime: OffsetDateTime?, val orders: List<BoardItem?>?)

private data class BoardItem(
    val orderId: Long?,
    val pickupNo: Int?,
    val status: String?,
    val placedAt: OffsetDateTime?,
    val items: List<BoardLine?>?,
)

private data class BoardLine(val menuName: String?, val options: List<String?>?, val quantity: Int?)

/** MS-21 응답 */
private data class HistoryResponse(val orders: List<HistoryItem?>?)

private data class HistoryItem(
    val orderId: Long?,
    val status: String?,
    val totalAmount: Int?,
    val completedAt: OffsetDateTime?,
)

/** MS-22 · 23 · 24 · 25 · 26 응답. 요청마다 해당하는 항목만 온다. */
private data class ActionResponse(
    val acceptedAt: OffsetDateTime?,
    val readyAt: OffsetDateTime?,
    val completedAt: OffsetDateTime?,
    val rejectedAt: OffsetDateTime?,
    /** SUCCEEDED · REQUESTED · FAILED */
    val refundStatus: String?,
    val refundAmount: Int?,
)

/** 화면의 거절 사유 → 서버의 사유 코드(F2) */
private fun rejectBody(reason: RejectReason): Map<String, String> = when (reason) {
    RejectReason.OUT_OF_STOCK -> mapOf("reasonCode" to "SOLD_OUT")
    RejectReason.OVERLOAD -> mapOf("reasonCode" to "STORE_BUSY")
    RejectReason.CLOSING_SOON -> mapOf("reasonCode" to "STORE_CLOSING")
    RejectReason.STORE_ISSUE -> mapOf("reasonCode" to "OTHER", "reasonDetail" to "가게 사정")
}

/** 서버의 영업일 기준 */
private val BUSINESS_ZONE = ZoneOffset.ofHours(9)

/**
 * 서버의 주문(MS-20 · MS-21)을 [refresh]할 때마다 받아 오고, 수락 · 거절 · 조리 완료 · 픽업 완료(MS-22 ~ MS-26)를
 * 보낸다. 미수령 · 환불은 아직 보내지 않는다.
 *
 * 서버가 아직 주지 않는 값은 비워 둔다: 고객 이름(B1), 수령 방법(B2), 줄 단가(B8). 진행 중 목록에는 금액이 없어
 * (B6) 필요할 때 [loadAmount]로 내역에서 받는다.
 * 수락 · 조리 완료 시각은 목록에 없어(B6) 이 앱에서 처리한 주문만 응답의 값으로 채운다. 시각은 서버 시각과의 차이를 더해 태블릿 시계 기준으로 바꾼다(F8).
 *
 * 메인 스레드에서만 부른다.
 *
 * @param storeId 로그인한 매장. 로그인하지 않았으면 null
 */
class ServerOrderRepository(
    private val api: ApiClient,
    private val storeId: () -> Long?,
    private val clock: () -> Long = System::currentTimeMillis,
) : OrderRepository {

    private val state = MutableStateFlow<List<Order>>(emptyList())
    private var loadedStore: Long? = null

    /** 태블릿 시계 - 서버 시계 */
    private var offset = 0L

    /** 처리에 성공한 횟수. 그 전에 물어본 목록은 늦게 와도 버린다. */
    private var applied = 0

    override val isRemote = true

    override val orders: StateFlow<List<Order>> = state.asStateFlow()

    override fun get(orderNo: String): Order? = state.value.firstOrNull { it.orderNo == orderNo }

    /** 다른 매장으로 로그인했으면 앞 매장의 주문을 버린다. */
    override suspend fun load() {
        val id = storeId()
        if (id != loadedStore) {
            loadedStore = id
            state.value = emptyList()
        }
    }

    override suspend fun refresh(): Boolean {
        val id = storeId() ?: return false
        if (id != loadedStore) return false
        val appliedBefore = applied
        val board = api.send<BoardResponse>(
            method = HttpMethod.GET,
            path = "/api/v1/staff/stores/$id/orders/active",
            type = BoardResponse::class.java,
        ).getOrNull()?.data ?: return false
        val serverNow = board.serverTime?.toInstant()?.toEpochMilli() ?: return false
        val items = board.orders ?: return false
        offset = clock() - serverNow

        val previous = state.value.associateBy { it.orderNo }
        val active = items.mapNotNull { it?.toOrder(previous[it.orderId.toString()], offset) }
        val activeNos = active.map { it.orderNo }.toSet()
        val gone = state.value.filter { it.status.isOnBoard && it.orderNo !in activeNos }
        val settled = settle(id, gone, offset)
        // 묻는 동안 다른 매장으로 다시 로그인했으면 버린다.
        if (id != loadedStore) return false
        // 묻는 동안 처리한 것이 있으면 처리 전 목록일 수 있다. 다음 차례에 다시 받는다.
        if (appliedBefore != applied) return true

        val closed = state.value.filter { !it.status.isOnBoard && it.orderNo !in activeNos }
        state.value = closed + settled + active
        return true
    }

    private fun BoardItem.toOrder(known: Order?, offset: Long): Order? {
        val number = orderId?.toString() ?: return null
        // 수락했지만 제조 시작이 안 된 것(ACCEPTED)도 화면에서는 제조중이다.
        val appStatus = when (status) {
            "REQUESTED" -> OrderStatus.REQUESTED
            "ACCEPTED", "MAKING" -> OrderStatus.ACCEPTED
            "READY" -> OrderStatus.READY
            else -> return null
        }
        // 접수 시각은 처음 받은 값을 지켜 남은 시간이 통신 지연만큼 흔들리지 않게 한다.
        val createdAt = known?.createdAt
            ?: placedAt?.let { it.toInstant().toEpochMilli() + offset }
            ?: clock()
        return Order(
            orderNo = number,
            pickupNo = pickupNo ?: 0,
            pickupMethod = null,
            customerNickname = "",
            lines = items.orEmpty().filterNotNull().map {
                OrderLine(it.menuName.orEmpty(), price = 0, qty = it.quantity ?: 1, options = it.options.orEmpty().filterNotNull())
            },
            totalPrice = known?.totalPrice ?: 0,
            status = appStatus,
            acceptedAt = known?.acceptedAt,
            readyAt = known?.readyAt,
            createdAt = createdAt,
            updatedAt = known?.takeIf { it.status == appStatus }?.updatedAt ?: clock(),
        )
    }

    /**
     * 보드에서 사라진 주문이 어떻게 끝났는지 그 영업일의 내역에서 찾는다(F6).
     * 내역을 못 받으면 그대로 두고 다음에 다시 묻는다. 내역에도 없으면 뺀다.
     */
    private suspend fun settle(id: Long, gone: List<Order>, offset: Long): List<Order> =
        gone.groupBy { businessDate(it, offset) }
            .flatMap { (date, orders) ->
                val history = history(id, date) ?: return@flatMap orders
                orders.mapNotNull { order -> history[order.orderNo]?.let { order.endedAs(it, offset) } }
            }

    private fun businessDate(order: Order, offset: Long): LocalDate =
        Instant.ofEpochMilli(order.createdAt - offset).atOffset(BUSINESS_ZONE).toLocalDate()

    /** 그 영업일의 내역(주문번호 → 항목). 못 받으면 null */
    private suspend fun history(id: Long, date: LocalDate): Map<String, HistoryItem>? =
        api.send<HistoryResponse>(
            method = HttpMethod.GET,
            path = "/api/v1/staff/stores/$id/orders",
            type = HistoryResponse::class.java,
            query = mapOf("date" to date.toString()),
        ).getOrNull()?.data?.orders?.filterNotNull()?.associateBy { it.orderId.toString() }

    override suspend fun loadAmount(orderNo: String) {
        val id = loadedStore ?: return
        val order = get(orderNo) ?: return
        val amount = history(id, businessDate(order, offset))?.get(orderNo)?.totalAmount ?: return
        if (id != loadedStore) return
        applied += 1
        state.value = state.value.map { if (it.orderNo == orderNo) it.copy(totalPrice = amount) else it }
    }

    private fun Order.endedAs(item: HistoryItem, offset: Long): Order? {
        val end = when (item.status) {
            // 지금 서버에서 CANCELED는 고객 취소뿐이다(B3 · B9가 생기면 나눠야 한다).
            "CANCELED" -> OrderStatus.CUSTOMER_CANCELED
            "COMPLETED" -> OrderStatus.COMPLETED
            "REJECTED" -> OrderStatus.REJECTED
            // 두 목록 사이에 바뀌는 중이면 그대로 둔다.
            "REQUESTED", "ACCEPTED", "MAKING", "READY" -> return this
            else -> return null
        }
        val closedAt = item.completedAt?.let { it.toInstant().toEpochMilli() + offset } ?: clock()
        return copy(
            status = end,
            totalPrice = item.totalAmount ?: totalPrice,
            updatedAt = clock(),
            closedAt = closedAt,
            closedAs = end,
            // 내역에는 환불 상태가 없다.
            refundPending = end != OrderStatus.COMPLETED,
        )
    }

    // ---- 처리 ----------------------------------------------------------------------------

    override suspend fun send(orderNo: String, action: OrderAction): ActionResult {
        val id = orderNo.toLongOrNull() ?: return ActionResult.Failed()
        val store = loadedStore
        val result = when (action) {
            OrderAction.Accept -> accept(id)
            OrderAction.Ready -> ready(id)
            OrderAction.Complete -> post(id, "complete")
            is OrderAction.Reject -> post(id, "reject", rejectBody(action.reason))
        }
        val error = result.exceptionOrNull()
        // 묻는 동안 다른 매장으로 다시 로그인했으면 반영하지 않는다.
        if (store != loadedStore) return ActionResult.Failed()
        if (error == null) {
            applyDone(orderNo, action, result.getOrNull())
            return ActionResult.Done
        }
        val rejected = error as? ApiException.Rejected
        if (rejected?.currentStatus() == "CANCELED") {
            applyCanceled(orderNo)
            return ActionResult.CanceledByCustomer
        }
        // 요청 과다 · 동시 수정은 서버 문구가 할 일을 알려준다(F10).
        val told = rejected?.takeIf { it.code == ApiCode.TOO_MANY_REQUESTS || it.code == ApiCode.CONFLICT }
        return ActionResult.Failed(told?.serverMessage?.takeIf { it.isNotBlank() })
    }

    /** 화면의 [수락]은 수락과 제조 시작이다(F1). */
    private suspend fun accept(id: Long): Result<ActionResponse?> {
        val accepted = post(id, "accept")
        val error = accepted.exceptionOrNull()
        // 다른 곳에서 이미 제조를 시작했으면 된 것이다.
        if ((error as? ApiException.Rejected)?.currentStatus() == "MAKING") return Result.success(null)
        if (error != null) return accepted
        // 수락은 됐으므로 제조 시작이 실패해도 성공이다. 조리 완료 때 다시 시작한다.
        post(id, "start")
        return accepted
    }

    private suspend fun ready(id: Long): Result<ActionResponse?> {
        val first = post(id, "ready")
        // 제조 시작 없이 수락만 된 주문
        if ((first.exceptionOrNull() as? ApiException.Rejected)?.currentStatus() != "ACCEPTED") return first
        val started = post(id, "start")
        return if (started.isSuccess) post(id, "ready") else started
    }

    private suspend fun post(id: Long, action: String, body: Any? = null): Result<ActionResponse?> =
        api.send<ActionResponse>(
            method = HttpMethod.POST,
            path = "/api/v1/staff/orders/$id/$action",
            type = ActionResponse::class.java,
            body = body,
        ).map { it.data }

    private fun ApiException.Rejected.currentStatus(): String? =
        if (code != ApiCode.INVALID_TRANSITION) {
            null
        } else {
            data?.get("currentStatus")?.takeIf { it.isJsonPrimitive }?.asString
        }

    private fun applyDone(orderNo: String, action: OrderAction, response: ActionResponse?) {
        fun local(time: OffsetDateTime?) = time?.let { it.toInstant().toEpochMilli() + offset } ?: clock()
        change(orderNo) { order ->
            when (action) {
                OrderAction.Accept -> order.copy(
                    status = OrderStatus.ACCEPTED,
                    acceptedAt = local(response?.acceptedAt),
                )
                OrderAction.Ready -> order.copy(status = OrderStatus.READY, readyAt = local(response?.readyAt))
                OrderAction.Complete -> {
                    val at = local(response?.completedAt)
                    order.copy(status = OrderStatus.COMPLETED, closedAt = at, closedAs = OrderStatus.COMPLETED)
                }
                is OrderAction.Reject -> order.copy(
                    status = OrderStatus.REJECTED,
                    rejectReason = action.reason,
                    totalPrice = response?.refundAmount ?: order.totalPrice,
                    closedAt = local(response?.rejectedAt),
                    closedAs = OrderStatus.REJECTED,
                    refundPending = response?.refundStatus != "SUCCEEDED",
                )
            }
        }
    }

    private fun applyCanceled(orderNo: String) = change(orderNo) {
        it.copy(
            status = OrderStatus.CUSTOMER_CANCELED,
            closedAt = clock(),
            closedAs = OrderStatus.CUSTOMER_CANCELED,
            refundPending = true,
        )
    }

    private fun change(orderNo: String, change: (Order) -> Order) {
        applied += 1
        state.value = state.value.map {
            if (it.orderNo == orderNo) change(it).copy(updatedAt = clock()) else it
        }
    }

    /** 서버의 주문은 앱이 만들지 않는다. */
    override fun add(order: Order) = Unit

    /** 앱 안에서만 바꾸지 않는다. 처리는 [send]로 보낸다. */
    override fun transition(
        orderNo: String,
        to: OrderStatus,
        rejectReason: RejectReason?,
        soldOutMenus: List<String>,
    ): TransitionResult = TransitionResult.NOT_ALLOWED
}
