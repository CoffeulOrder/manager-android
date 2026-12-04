package com.ormo.manager.data

import com.ormo.manager.domain.Order
import com.ormo.manager.domain.OrderLine
import com.ormo.manager.domain.OrderStatus
import com.ormo.manager.domain.PickupMethod
import com.ormo.manager.domain.RefundReason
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

/** [customerName] 아래의 항목은 새 서버에만 있다(B1 · B2 · B6). */
private data class BoardItem(
    val orderId: Long?,
    val pickupNo: Int?,
    val status: String?,
    val placedAt: OffsetDateTime?,
    val items: List<BoardLine?>?,
    val customerName: String?,
    val fulfillmentType: String?,
    val acceptedAt: OffsetDateTime?,
    val readyAt: OffsetDateTime?,
    val totalAmount: Int?,
    val requestDeadlineAt: OffsetDateTime?,
    val cleanupAvailableAt: OffsetDateTime?,
)

private data class BoardLine(val menuName: String?, val options: List<String?>?, val quantity: Int?)

/** MS-21 응답 */
private data class HistoryResponse(val orders: List<HistoryItem?>?)

/** [items] 아래의 항목은 새 서버에만 있다(B7). */
private data class HistoryItem(
    val orderId: Long?,
    val pickupNo: Int?,
    val status: String?,
    val totalAmount: Int?,
    val placedAt: OffsetDateTime?,
    val completedAt: OffsetDateTime?,
    val items: List<HistoryLine?>?,
    val customerName: String?,
    val fulfillmentType: String?,
    val acceptedAt: OffsetDateTime?,
    val readyAt: OffsetDateTime?,
    val processedAt: OffsetDateTime?,
    val refundedAt: OffsetDateTime?,
    val partiallyRefundedAt: OffsetDateTime?,
    val unclaimedAt: OffsetDateTime?,
    val rejectReason: String?,
)

private data class HistoryLine(
    val menuName: String?,
    val options: List<String?>?,
    val unitPrice: Int?,
    val quantity: Int?,
)

/** MS(직원 주문 상세) 응답에서 쓰는 것(B8) */
private data class DetailResponse(
    /** SUCCEEDED · REQUESTED · FAILED */
    val refundStatus: String?,
)

/** 직원 환불 조회 응답(B4) */
private data class RefundSummaryResponse(
    val refundedAmount: Int?,
    val pendingAmount: Int?,
    val remainingAmount: Int?,
    val canRefund: Boolean?,
    val hasFailedRefund: Boolean?,
    val refundableUntil: OffsetDateTime?,
)

/** 직원 환불 요청 응답 */
private data class RefundResponse(
    /** SUCCEEDED · REQUESTED · FAILED */
    val refundStatus: String?,
    val summary: RefundSummaryResponse?,
)

/** 서버는 사유를 문장으로 받는다. "기타"는 적은 메모가 사유다. */
private fun refundReasonText(reason: RefundReason, memo: String): String = when (reason) {
    RefundReason.WRONG_DRINK -> "음료가 잘못 나왔어요"
    RefundReason.HYGIENE -> "위생 문제가 있어요"
    RefundReason.OTHER -> memo
}

/** MS-22 · 23 · 24 · 25 · 26 응답. 요청마다 해당하는 항목만 온다. */
private data class ActionResponse(
    val acceptedAt: OffsetDateTime?,
    val readyAt: OffsetDateTime?,
    val cleanupAvailableAt: OffsetDateTime?,
    val completedAt: OffsetDateTime?,
    val rejectedAt: OffsetDateTime?,
    val unclaimedAt: OffsetDateTime?,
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

/** 내역의 끝난 상태. 진행 중이거나 모르는 값이면 null */
private fun endedStatus(status: String?): OrderStatus? = when (status) {
    "COMPLETED" -> OrderStatus.COMPLETED
    "CANCELED" -> OrderStatus.CUSTOMER_CANCELED
    "REJECTED" -> OrderStatus.REJECTED
    "AUTO_CANCELED" -> OrderStatus.AUTO_CANCELED
    "UNCLAIMED" -> OrderStatus.NO_SHOW
    "REFUNDED" -> OrderStatus.REFUNDED
    else -> null
}

private val ACTIVE_STATUSES = setOf("REQUESTED", "ACCEPTED", "MAKING", "READY")

/** 결제 금액을 돌려줘야 하는 끝 */
private val REFUNDING_STATUSES =
    setOf(OrderStatus.CUSTOMER_CANCELED, OrderStatus.REJECTED, OrderStatus.AUTO_CANCELED)

private fun rejectReason(code: String?): RejectReason? = when (code) {
    "SOLD_OUT", "INGREDIENT_SHORTAGE" -> RejectReason.OUT_OF_STOCK
    "STORE_BUSY" -> RejectReason.OVERLOAD
    "STORE_CLOSING" -> RejectReason.CLOSING_SOON
    "OTHER" -> RejectReason.STORE_ISSUE
    else -> null
}

private fun pickupMethod(type: String?): PickupMethod? = when (type) {
    "DINE_IN" -> PickupMethod.DINE_IN
    "TAKEOUT" -> PickupMethod.TAKEOUT
    else -> null
}

/** 서버의 영업일 기준 */
private val BUSINESS_ZONE = ZoneOffset.ofHours(9)

/**
 * 서버의 주문(MS-20 · MS-21)을 [refresh] · [refreshHistory]로 받아 오고, 수락 · 거절 · 조리 완료 · 픽업 완료
 * (MS-22 ~ MS-26)와 미수령 정리 · 환불(B4 · B5, 새 서버만)을 보낸다.
 *
 * 고객 이름 · 수령 방법 · 처리 시각 · 금액 · 내역의 메뉴(B1 · B2 · B6 · B7)는 새 서버만 준다. 없으면 비워 두고,
 * 금액은 [loadAmount]로 내역에서 받는다. 시각은 서버 시각과의 차이를 더해 태블릿 시계 기준으로 바꾼다(F8).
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
    private var latestBoardTime: Long? = null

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
            offset = 0
            latestBoardTime = null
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
        val lastBoardTime = latestBoardTime
        if (lastBoardTime != null && serverNow < lastBoardTime) return false
        val nextOffset = if (serverNow == lastBoardTime) offset else clock() - serverNow

        val previous = state.value.associateBy { it.orderNo }
        val active = items.mapNotNull { it?.toOrder(previous[it.orderId.toString()], nextOffset) }
        val activeNos = active.map { it.orderNo }.toSet()
        val gone = state.value.filter { it.status.isOnBoard && it.orderNo !in activeNos }
        val settled = settle(id, gone, nextOffset)
        // 묻는 동안 다른 매장으로 다시 로그인했으면 버린다.
        if (id != loadedStore) return false
        // 묻는 동안 처리한 것이 있으면 처리 전 목록일 수 있다. 다음 차례에 다시 받는다.
        if (appliedBefore != applied) return true
        if (latestBoardTime?.let { it > serverNow } == true) return true

        val closed = state.value.filter { !it.status.isOnBoard && it.orderNo !in activeNos }
        offset = nextOffset
        latestBoardTime = serverNow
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
        val serverPlacedAt = placedAt?.local(offset)
        val createdAt = serverPlacedAt ?: known?.createdAt ?: clock()
        val serverDeadline = requestDeadlineAt?.toInstant()?.toEpochMilli() ?: known?.serverRequestDeadlineAt
        return Order(
            orderNo = number,
            pickupNo = pickupNo ?: 0,
            pickupMethod = pickupMethod(fulfillmentType) ?: known?.pickupMethod,
            customerNickname = customerName ?: known?.customerNickname.orEmpty(),
            lines = items.orEmpty().filterNotNull().map {
                OrderLine(it.menuName.orEmpty(), price = 0, qty = it.quantity ?: 1, options = it.options.orEmpty().filterNotNull())
            },
            totalPrice = totalAmount ?: known?.totalPrice ?: 0,
            status = appStatus,
            acceptedAt = acceptedAt?.local(offset) ?: known?.acceptedAt,
            readyAt = readyAt?.local(offset) ?: known?.readyAt,
            createdAt = createdAt,
            updatedAt = known?.takeIf { it.status == appStatus }?.updatedAt ?: clock(),
            requestDeadlineAt = serverDeadline?.plus(offset),
            cleanupAvailableAt = cleanupAvailableAt?.local(offset) ?: known?.cleanupAvailableAt,
            serverRequestDeadlineAt = serverDeadline,
            requestExpiredByServer = known?.requestExpiredByServer == true &&
                known.serverRequestDeadlineAt == serverDeadline,
        )
    }

    private fun OffsetDateTime.local(offset: Long): Long = toInstant().toEpochMilli() + offset

    /** 오늘 끝난 주문을 내역에서 받아 채운다. 보드에 있는 주문은 [refresh]가 다룬다. */
    override suspend fun refreshHistory(): Boolean {
        val id = loadedStore ?: return false
        if (id != storeId()) return false
        val appliedBefore = applied
        val today = Instant.ofEpochMilli(clock() - offset).atOffset(BUSINESS_ZONE).toLocalDate()
        val items = history(id, today) ?: return false
        if (id != loadedStore || appliedBefore != applied) return false

        val known = state.value.associateBy { it.orderNo }
        val ended = items.mapNotNull { (orderNo, item) ->
            val order = known[orderNo]
            when {
                order?.status?.isOnBoard == true -> null
                // 옛 서버는 메뉴를 주지 않아, 앱이 본 적 없는 주문은 보여줄 수 없다.
                order == null && item.items == null -> null
                else -> item.toEnded(orderNo, order)
            }
        }.associateBy { it.orderNo }
        state.value = state.value.map { ended[it.orderNo] ?: it } + ended.values.filter { it.orderNo !in known }
        return true
    }

    /**
     * 보드에서 사라진 주문이 어떻게 끝났는지 그 영업일의 내역에서 찾는다(F6).
     * 내역을 못 받으면 그대로 두고 다음에 다시 묻는다. 내역에도 없으면 뺀다.
     */
    private suspend fun settle(id: Long, gone: List<Order>, offset: Long): List<Order> =
        gone.groupBy { businessDate(it, offset) }
            .flatMap { (date, orders) ->
                val history = history(id, date) ?: return@flatMap orders
                orders.mapNotNull { order ->
                    history[order.orderNo]?.let { item ->
                        // 두 목록 사이에 바뀌는 중이면 그대로 둔다.
                        if (item.status in ACTIVE_STATUSES) order else item.toEnded(order.orderNo, order, offset)
                    }
                }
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

    /** 끝난 주문. [known]은 앱이 알고 있던 모습이며 서버가 주지 않는 값을 여기서 채운다. */
    private fun HistoryItem.toEnded(orderNo: String, known: Order?, offset: Long = this@ServerOrderRepository.offset): Order? {
        val partiallyRefunded = status == "PARTIALLY_REFUNDED"
        val originalEnd = when {
            completedAt != null -> OrderStatus.COMPLETED
            unclaimedAt != null -> OrderStatus.NO_SHOW
            else -> known?.closedAs?.takeIf { it == OrderStatus.COMPLETED || it == OrderStatus.NO_SHOW }
        }
        val end = if (partiallyRefunded) originalEnd ?: OrderStatus.REFUNDED else endedStatus(status) ?: return null
        // 환불을 요청해 둔 주문은 서버에서 끝나기 전까지 원래 상태로 온다.
        if (known?.status == OrderStatus.REFUNDED && known.refundPending &&
            (end == OrderStatus.COMPLETED || end == OrderStatus.NO_SHOW)
        ) {
            return known
        }
        val same = known?.takeIf { it.status == end }
        val originalClosedAt = (completedAt ?: unclaimedAt)?.local(offset) ?: known?.closedAt
        val closedAt = if (partiallyRefunded) originalClosedAt else {
            (processedAt ?: completedAt)?.local(offset) ?: known?.closedAt ?: clock()
        }
        return Order(
            orderNo = orderNo,
            pickupNo = pickupNo ?: known?.pickupNo ?: 0,
            pickupMethod = pickupMethod(fulfillmentType) ?: known?.pickupMethod,
            customerNickname = customerName ?: known?.customerNickname.orEmpty(),
            lines = items?.filterNotNull()?.map {
                OrderLine(
                    it.menuName.orEmpty(),
                    price = it.unitPrice ?: 0,
                    qty = it.quantity ?: 1,
                    options = it.options.orEmpty().filterNotNull(),
                )
            } ?: known?.lines.orEmpty(),
            totalPrice = totalAmount ?: known?.totalPrice ?: 0,
            status = end,
            rejectReason = rejectReason(rejectReason) ?: known?.rejectReason,
            createdAt = known?.createdAt ?: placedAt?.local(offset) ?: clock(),
            updatedAt = same?.updatedAt ?: clock(),
            acceptedAt = known?.acceptedAt ?: acceptedAt?.local(offset),
            readyAt = known?.readyAt ?: readyAt?.local(offset),
            closedAt = closedAt,
            closedAs = if (partiallyRefunded) originalEnd else if (end == OrderStatus.REFUNDED) {
                known?.closedAs ?: if (completedAt != null) OrderStatus.COMPLETED else OrderStatus.NO_SHOW
            } else {
                end
            },
            refundedAt = (if (partiallyRefunded) partiallyRefundedAt else refundedAt)?.local(offset)
                ?: known?.takeIf { it.isPartiallyRefunded == partiallyRefunded }?.refundedAt,
            isPartiallyRefunded = partiallyRefunded,
            // 목록과 내역에는 환불 상태가 없다. 확인하기 전에는 끝났다고 말하지 않는다.
            refundPending = end in REFUNDING_STATUSES && (same?.refundPending ?: true),
            requestDeadlineAt = known?.requestDeadlineAt,
            serverRequestDeadlineAt = known?.serverRequestDeadlineAt,
            requestExpiredByServer = known?.requestExpiredByServer == true,
        )
    }

    /** 환불이 끝났는지 상세에서 확인한다(B8). 옛 서버에는 상세가 없다. */
    override suspend fun loadDetail(orderNo: String) {
        val store = loadedStore ?: return
        val id = orderNo.toLongOrNull() ?: return
        val status = api.send<DetailResponse>(
            method = HttpMethod.GET,
            path = "/api/v1/staff/orders/$id",
            type = DetailResponse::class.java,
        ).getOrNull()?.data?.refundStatus ?: return
        if (store != loadedStore) return
        state.value = state.value.map {
            when {
                it.orderNo != orderNo -> it
                // 요청해 둔 환불이 실패했으면 환불하기 전의 모습으로 돌린다.
                it.status == OrderStatus.REFUNDED && status == "FAILED" -> it.copy(
                    status = it.closedAs ?: OrderStatus.COMPLETED,
                    refundPending = false,
                    refundedAt = null,
                )
                else -> it.copy(refundPending = status != "SUCCEEDED")
            }
        }
    }

    // ---- 환불 ----------------------------------------------------------------------------

    override suspend fun checkRefund(orderNo: String): RefundCheck {
        val store = loadedStore
        val id = orderNo.toLongOrNull() ?: return RefundCheck.Failed()
        val result = api.send<RefundSummaryResponse>(
            method = HttpMethod.GET,
            path = "/api/v1/staff/orders/$id/refund",
            type = RefundSummaryResponse::class.java,
        )
        if (store != loadedStore) return RefundCheck.Failed()
        val summary = result.getOrNull()?.data
            ?: return RefundCheck.Failed(toldByServer(result.exceptionOrNull() as? ApiException.Rejected))
        val remaining = summary.remainingAmount ?: 0
        val deadlinePassed = summary.refundableUntil?.let { it.local(offset) < clock() } == true
        val why = when {
            summary.canRefund == true && remaining > 0 -> return RefundCheck.Allowed(remaining)
            summary.hasFailedRefund == true -> RefundBlock.NEEDS_ATTENTION
            (summary.pendingAmount ?: 0) > 0 -> RefundBlock.PROCESSING
            remaining == 0 && (summary.refundedAmount ?: 0) > 0 -> RefundBlock.ALREADY_REFUNDED
            deadlinePassed -> RefundBlock.EXPIRED
            else -> RefundBlock.UNAVAILABLE
        }
        if (why == RefundBlock.PROCESSING) applyRefund(orderNo, pending = true)
        if (why == RefundBlock.ALREADY_REFUNDED) applyRefund(orderNo, pending = false)
        return RefundCheck.Blocked(why)
    }

    override suspend fun refund(orderNo: String, request: RefundRequest): RefundResult {
        val store = loadedStore
        val id = orderNo.toLongOrNull() ?: return RefundResult.Failed(retryable = false)
        val memo = request.memo.trim()
        val result = api.send<RefundResponse>(
            method = HttpMethod.POST,
            path = "/api/v1/staff/orders/$id/refund",
            type = RefundResponse::class.java,
            body = buildMap {
                put("amount", request.amount)
                put("reason", refundReasonText(request.reason, memo))
                if (memo.isNotEmpty()) put("customerMemo", memo)
            },
            headers = mapOf("Idempotency-Key" to request.key),
        )
        // 답이 늦어 다른 매장으로 다시 로그인했으면 반영하지 않는다.
        if (store != loadedStore) return RefundResult.Failed(retryable = false)
        val response = result.getOrNull()?.data ?: return refundFailure(result.exceptionOrNull())
        return when (response.refundStatus) {
            "SUCCEEDED" -> {
                // 남은 금액이 없고 대기 중인 것도 없어야 "환불"이다.
                val summary = response.summary
                if (summary?.remainingAmount == 0 && summary.pendingAmount == 0) applyRefund(orderNo, pending = false)
                RefundResult.Succeeded
            }
            "FAILED" -> RefundResult.NeedsAttention
            else -> {
                applyRefund(orderNo, pending = true)
                RefundResult.Processing
            }
        }
    }

    private fun refundFailure(error: Throwable?): RefundResult.Failed {
        val rejected = error as? ApiException.Rejected
        // 환불 규칙(PY…)과 상태 때문에 거절된 것은 다시 보내도 같다. 서버 문구가 이유를 알려준다.
        val final = rejected != null &&
            (rejected.code.startsWith("PY") || rejected.code == ApiCode.INVALID_TRANSITION)
        if (final) return RefundResult.Failed(rejected.serverMessage.takeIf { it.isNotBlank() }, retryable = false)
        return RefundResult.Failed(toldByServer(rejected))
    }

    private fun applyRefund(orderNo: String, pending: Boolean) = change(orderNo) {
        it.copy(status = OrderStatus.REFUNDED, refundPending = pending,
            refundedAt = if (it.isPartiallyRefunded && !pending) clock() else it.refundedAt ?: clock(),
            isPartiallyRefunded = pending && it.isPartiallyRefunded)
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
            OrderAction.Cleanup -> post(id, "cleanup")
        }
        val error = result.exceptionOrNull()
        // 묻는 동안 다른 매장으로 다시 로그인했으면 반영하지 않는다.
        if (store != loadedStore) return ActionResult.Failed()
        if (error == null) {
            applyDone(orderNo, action, result.getOrNull())
            return ActionResult.Done
        }
        val rejected = error as? ApiException.Rejected
        when (rejected?.currentStatus()) {
            "CANCELED" -> {
                applyCanceled(orderNo, OrderStatus.CUSTOMER_CANCELED)
                return ActionResult.CanceledByCustomer
            }
            "AUTO_CANCELED" -> {
                applyCanceled(orderNo, OrderStatus.AUTO_CANCELED)
                return ActionResult.AutoCanceled
            }
            "REJECTED" -> {
                applyCanceled(orderNo, OrderStatus.REJECTED)
                return ActionResult.RejectedByStore
            }
            "REQUESTED" -> {
                val deadline = rejected.data?.get("requestDeadlineAt")?.takeIf { it.isJsonPrimitive }
                    ?.asString?.let { runCatching { OffsetDateTime.parse(it).toInstant().toEpochMilli() }.getOrNull() }
                if (deadline != null) {
                    change(orderNo) { order ->
                        order.copy(
                            requestDeadlineAt = deadline + offset,
                            serverRequestDeadlineAt = deadline,
                            requestExpiredByServer = true,
                        )
                    }
                    return ActionResult.RequestExpired
                }
            }
        }
        return ActionResult.Failed(toldByServer(rejected))
    }

    /** 요청 과다 · 동시 수정은 서버 문구가 할 일을 알려준다(F10). */
    private fun toldByServer(rejected: ApiException.Rejected?): String? = rejected
        ?.takeIf { it.code == ApiCode.TOO_MANY_REQUESTS || it.code == ApiCode.CONFLICT }
        ?.serverMessage
        ?.takeIf { it.isNotBlank() }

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
                OrderAction.Ready -> order.copy(
                    status = OrderStatus.READY,
                    readyAt = response?.readyAt?.local(offset),
                    cleanupAvailableAt = response?.cleanupAvailableAt?.local(offset),
                )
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
                OrderAction.Cleanup -> {
                    val at = local(response?.unclaimedAt)
                    order.copy(status = OrderStatus.NO_SHOW, closedAt = at, closedAs = OrderStatus.NO_SHOW)
                }
            }
        }
    }

    private fun applyCanceled(orderNo: String, status: OrderStatus) = change(orderNo) {
        it.copy(status = status, closedAt = clock(), closedAs = status, refundPending = true)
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
