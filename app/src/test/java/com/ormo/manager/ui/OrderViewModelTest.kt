package com.ormo.manager.ui

import com.google.gson.JsonObject
import com.ormo.manager.data.ActionResult
import com.ormo.manager.data.InMemoryMenuRepository
import com.ormo.manager.data.InMemoryOrderRepository
import com.ormo.manager.data.MenuEdit
import com.ormo.manager.data.MenuGateway
import com.ormo.manager.data.MenuLoad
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
import com.ormo.manager.domain.AUTO_CANCEL_MILLIS
import com.ormo.manager.domain.MenuCategory
import com.ormo.manager.domain.MenuItem
import com.ormo.manager.domain.MenuOption
import com.ormo.manager.domain.NO_SHOW_MILLIS
import com.ormo.manager.domain.OptionGroup
import com.ormo.manager.domain.ServerCategory
import com.ormo.manager.domain.Order
import com.ormo.manager.domain.OrderLine
import com.ormo.manager.domain.OrderStatus
import com.ormo.manager.domain.PauseReason
import com.ormo.manager.domain.PickupMethod
import com.ormo.manager.domain.RefundReason
import com.ormo.manager.domain.RejectReason
import com.ormo.manager.domain.StoreStatus
import com.ormo.manager.domain.countUsing
import com.ormo.manager.network.ApiException
import com.ormo.manager.payment.PaymentGateway
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.time.ZoneOffset

@OptIn(ExperimentalCoroutinesApi::class)
class OrderViewModelTest {

    private class RecordingGateway(
        var result: Result<Unit> = Result.success(Unit),
        var gate: CompletableDeferred<Unit>? = null,
    ) : PaymentGateway {
        data class Call(val orderId: String, val reason: String, val amount: Int)

        val calls = mutableListOf<Call>()

        override suspend fun cancel(orderId: String, reason: String, amount: Int): Result<Unit> {
            calls += Call(orderId, reason, amount)
            gate?.await()
            return result
        }
    }

    private companion object {
        const val START = 100_000_000L
        const val PICKUP_NO = 31
    }

    private var now = START
    private val gateway = RecordingGateway()

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun order(
        no: String,
        status: OrderStatus = OrderStatus.REQUESTED,
        createdAt: Long = START,
        total: Int = 10_500,
        readyAt: Long? = null,
    ) = Order(
        orderNo = no,
        pickupNo = PICKUP_NO,
        pickupMethod = PickupMethod.TAKEOUT,
        customerNickname = "닉네임",
        lines = listOf(OrderLine("아메리카노", total, 1, listOf("ICE"))),
        totalPrice = total,
        status = status,
        createdAt = createdAt,
        updatedAt = createdAt,
        readyAt = readyAt,
    )

    private fun viewModel(vararg orders: Order): OrderViewModel {
        val repository = InMemoryOrderRepository(orders.toList()) { now }
        return OrderViewModel(repository, gateway, { now })
    }

    private fun TestScope.collectEvents(vm: OrderViewModel): List<OrderEvent> {
        val events = mutableListOf<OrderEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.events.collect { events += it } }
        return events
    }

    private fun OrderViewModel.status(no: String): OrderStatus =
        with(uiState.value) { pending + preparing + ready + history }.first { it.orderNo == no }.status

    // ---- 영업 상태: 서버 ----

    private class RecordingStore(var remote: RemoteStoreStatus = RemoteStoreStatus.OPEN) : StoreGateway {
        val changes = mutableListOf<RemoteStoreStatus>()
        var fetches = 0
        var failure: Throwable? = null

        /** 서버가 중지의 시각 · 사유를 관리하는지(B14) */
        var tracksPause = false
        var pauseUntil: Long? = null
        var pauseReason: PauseReason? = null
        val pauseRequests = mutableListOf<Pair<Int?, PauseReason?>>()

        /** 있으면 답을 미룬다. */
        var gate: CompletableDeferred<Unit>? = null

        private fun current() = if (tracksPause && remote == RemoteStoreStatus.PAUSED) {
            RemoteStore(remote, pauseUntil, pauseReason, tracksPause = true)
        } else {
            RemoteStore(remote, tracksPause = tracksPause)
        }

        override suspend fun fetchStatus(): Result<RemoteStore> {
            fetches += 1
            val answer = failure?.let { Result.failure(it) } ?: Result.success(current())
            gate?.await()
            return answer
        }

        override suspend fun changeStatus(
            to: RemoteStoreStatus,
            pauseMinutes: Int?,
            pauseReason: PauseReason?,
        ): Result<RemoteStore> {
            changes += to
            if (to == RemoteStoreStatus.PAUSED) pauseRequests += pauseMinutes to pauseReason
            gate?.await()
            failure?.let { return Result.failure(it) }
            remote = to
            this.pauseReason = pauseReason
            return Result.success(current())
        }
    }

    @Test
    fun serverPause_isSent_andRestoredFromTheServer() = runTest {
        val server = RecordingStore().apply { tracksPause = true }
        val vm = serverViewModel(server)
        server.pauseUntil = START + 20 * 60_000L

        vm.onPauseClick()
        vm.onPauseConfirm(20, PauseReason.PREPARING)

        assertEquals(listOf<Pair<Int?, PauseReason?>>(20 to PauseReason.PREPARING), server.pauseRequests)
        val paused = StoreStatus.Paused(START + 20 * 60_000L, PauseReason.PREPARING)
        assertEquals(paused, vm.uiState.value.storeStatus)

        // 앱을 다시 켜도 시각과 사유가 남는다.
        val restarted = serverViewModel(server)
        restarted.reload()
        assertEquals(paused, restarted.uiState.value.storeStatus)
    }

    @Test
    fun serverPause_extendedElsewhere_isNotReopened() = runTest {
        val server = RecordingStore().apply { tracksPause = true }
        val vm = serverViewModel(server)
        server.pauseUntil = START + 10 * 60_000L
        vm.onPauseClick()
        vm.onPauseConfirm(10, PauseReason.BUSY)
        server.pauseUntil = START + 40 * 60_000L
        now = START + 10 * 60_000L

        vm.onTick()

        assertEquals(listOf(RemoteStoreStatus.PAUSED), server.changes)
        assertEquals(StoreStatus.Paused(START + 40 * 60_000L, PauseReason.BUSY), vm.uiState.value.storeStatus)
    }

    @Test
    fun serverPause_endedByTheServer_isAnnouncedWithoutAnotherRequest() = runTest {
        val server = RecordingStore().apply { tracksPause = true }
        val vm = serverViewModel(server)
        val events = collectEvents(vm)
        server.pauseUntil = START + 10 * 60_000L
        vm.onPauseClick()
        vm.onPauseConfirm(10, PauseReason.BUSY)
        server.remote = RemoteStoreStatus.OPEN
        now = START + 10 * 60_000L

        vm.onTick()

        assertEquals(StoreStatus.Open, vm.uiState.value.storeStatus)
        assertEquals(listOf(RemoteStoreStatus.PAUSED), server.changes)
        assertEquals(listOf<OrderEvent>(OrderEvent.StoreResumed(automatic = true)), events)
    }

    private fun serverViewModel(server: RecordingStore, vararg orders: Order) = OrderViewModel(
        repository = InMemoryOrderRepository(orders.toList()) { now },
        paymentGateway = gateway,
        clock = { now },
        storeGateway = server,
    )

    private fun serverRejects(message: String) =
        ApiException.Rejected(429, "C005", message, null, emptyList())

    @Test
    fun serverStore_isReadOnLoad_withoutPauseDetails() = runTest {
        val server = RecordingStore(RemoteStoreStatus.PAUSED)
        val vm = serverViewModel(server)

        vm.reload()

        assertEquals(StoreStatus.Paused(null, null), vm.uiState.value.storeStatus)
        assertEquals(BoardLoad.DONE, vm.uiState.value.load)
        assertTrue(server.changes.isEmpty())
    }

    @Test
    fun serverStore_boardWaitsUntilStatusArrives() = runTest {
        val server = RecordingStore(RemoteStoreStatus.CLOSED).apply { failure = IOException() }
        val vm = serverViewModel(server)

        vm.reload()
        assertEquals(BoardLoad.WAITING, vm.uiState.value.load)
        advanceTimeBy(10_001)
        assertEquals(BoardLoad.SLOW, vm.uiState.value.load)

        server.failure = null
        advanceTimeBy(OrderViewModel.LOAD_RETRY_MILLIS)

        assertEquals(BoardLoad.DONE, vm.uiState.value.load)
        assertEquals(StoreStatus.Closed, vm.uiState.value.storeStatus)
    }

    @Test
    fun serverStore_changesApplyOnlyAfterTheServerAccepts() = runTest {
        val server = RecordingStore()
        val vm = serverViewModel(server)
        val events = collectEvents(vm)
        server.gate = CompletableDeferred()

        vm.onPauseClick()
        vm.onPauseConfirm(20, PauseReason.BUSY)
        assertNull("창은 바로 닫는다", vm.uiState.value.storeDialog)
        assertEquals(StoreStatus.Open, vm.uiState.value.storeStatus)
        vm.onCloseClick()
        vm.onCloseConfirm()
        assertEquals("답을 기다리는 동안은 더 보내지 않는다", listOf(RemoteStoreStatus.PAUSED), server.changes)

        server.gate!!.complete(Unit)

        assertEquals(StoreStatus.Paused(START + 20 * 60_000L, PauseReason.BUSY), vm.uiState.value.storeStatus)
        vm.onOpenStore()
        assertEquals(StoreStatus.Open, vm.uiState.value.storeStatus)
        assertEquals(listOf<OrderEvent>(OrderEvent.StoreResumed(automatic = false)), events)
    }

    @Test
    fun serverStore_failureKeepsStatus_andCanBeRetried() = runTest {
        val server = RecordingStore()
        val vm = serverViewModel(server)
        val events = collectEvents(vm)
        server.failure = serverRejects("잠시 후 다시 시도해 주세요.")

        vm.onCloseClick()
        vm.onCloseConfirm()

        assertEquals(StoreStatus.Open, vm.uiState.value.storeStatus)
        assertEquals(listOf<OrderEvent>(OrderEvent.StoreChangeFailed("잠시 후 다시 시도해 주세요.")), events)

        server.failure = null
        vm.retry(OrderViewModel.STORE_RETRY_KEY)
        assertEquals(StoreStatus.Closed, vm.uiState.value.storeStatus)
    }

    @Test
    fun serverStore_oldRetryDoesNothingAfterALaterChange() = runTest {
        val server = RecordingStore()
        val vm = serverViewModel(server)
        server.failure = IOException()
        vm.onCloseClick()
        vm.onCloseConfirm()
        server.failure = null
        vm.onPauseClick()
        vm.onPauseConfirm(null, PauseReason.BUSY)

        vm.retry(OrderViewModel.STORE_RETRY_KEY)

        assertTrue(vm.uiState.value.storeStatus is StoreStatus.Paused)
        assertEquals(listOf(RemoteStoreStatus.CLOSED, RemoteStoreStatus.PAUSED), server.changes)
    }

    @Test
    fun serverStore_closingCancelsPendingFirst() = runTest {
        val server = RecordingStore()
        val vm = serverViewModel(server, order("a"))

        vm.onCloseClick()
        vm.onCloseConfirm()
        assertTrue(server.changes.isEmpty())
        vm.onCancelPendingAndClose()

        assertEquals(OrderStatus.REJECTED, vm.status("a"))
        assertEquals(listOf(RemoteStoreStatus.CLOSED), server.changes)
        assertEquals(StoreStatus.Closed, vm.uiState.value.storeStatus)
    }

    @Test
    fun serverStore_autoReopenRetries_butReportsFailureOnce() = runTest {
        val server = RecordingStore()
        val vm = serverViewModel(server)
        val events = collectEvents(vm)
        vm.onPauseClick()
        vm.onPauseConfirm(10, PauseReason.BUSY)
        server.failure = IOException()
        now = START + 10 * 60_000L

        vm.onTick()
        vm.onTick()
        now += OrderViewModel.AUTO_REOPEN_RETRY_MILLIS
        vm.onTick()

        assertEquals(2, server.changes.count { it == RemoteStoreStatus.OPEN })
        assertEquals(listOf<OrderEvent>(OrderEvent.StoreChangeFailed(null)), events)
        assertTrue(vm.uiState.value.storeStatus is StoreStatus.Paused)

        server.failure = null
        now += OrderViewModel.AUTO_REOPEN_RETRY_MILLIS
        vm.onTick()
        assertEquals(StoreStatus.Open, vm.uiState.value.storeStatus)
        assertEquals(OrderEvent.StoreResumed(automatic = true), events.last())
    }

    @Test
    fun serverStore_followsChangesMadeElsewhere_everyThirtySeconds() = runTest {
        val server = RecordingStore()
        val vm = serverViewModel(server)
        vm.onTick()
        server.remote = RemoteStoreStatus.CLOSED
        now += OrderViewModel.STORE_SYNC_MILLIS - 1
        vm.onTick()
        assertEquals(StoreStatus.Open, vm.uiState.value.storeStatus)

        now += 1
        vm.onTick()

        assertEquals(StoreStatus.Closed, vm.uiState.value.storeStatus)
        assertEquals(2, server.fetches)
    }

    @Test
    fun serverStore_lateAnswerDoesNotUndoALocalChange() = runTest {
        val server = RecordingStore()
        val vm = serverViewModel(server)
        val gate = CompletableDeferred<Unit>()
        server.gate = gate
        vm.onTick() // "영업 중"이라는 답이 늦게 온다.
        server.gate = null
        vm.onCloseClick()
        vm.onCloseConfirm()

        gate.complete(Unit)

        assertEquals(StoreStatus.Closed, vm.uiState.value.storeStatus)
    }

    // ---- 서버 주문 ----

    private class RemoteOrders(var server: List<Order> = emptyList()) : OrderRepository {
        private val state = MutableStateFlow<List<Order>>(emptyList())
        var reachable = true
        var refreshes = 0

        val sent = mutableListOf<String>()

        /** 다음 처리의 답. 비어 있으면 성공 */
        val answers = ArrayDeque<ActionResult>()

        /** 있으면 답을 미룬다. */
        var gate: CompletableDeferred<Unit>? = null

        var amount: Int? = null
        var refundCheck: RefundCheck = RefundCheck.Allowed(4_000)
        val refundAnswers = ArrayDeque<RefundResult>()
        val refunds = mutableListOf<RefundRequest>()

        override suspend fun checkRefund(orderNo: String): RefundCheck {
            gate?.await()
            return refundCheck
        }

        override suspend fun refund(orderNo: String, request: RefundRequest): RefundResult {
            refunds += request
            return refundAnswers.removeFirstOrNull() ?: RefundResult.Processing
        }
        var historyLoads = 0
        val details = mutableListOf<String>()

        /** 날짜별 내역. 없는 날은 빈 내역이다. */
        val days = mutableMapOf<java.time.LocalDate, List<Order>>()
        val dayLoads = mutableListOf<java.time.LocalDate>()
        var dayReachable = true

        override suspend fun loadDay(date: java.time.LocalDate): List<String>? {
            dayLoads += date
            gate?.await()
            if (!dayReachable) return null
            val ended = days[date].orEmpty()
            state.value = state.value.filter { old -> ended.none { it.orderNo == old.orderNo } } + ended
            return ended.map { it.orderNo }
        }

        override suspend fun refreshHistory(): Boolean {
            historyLoads += 1
            return true
        }

        override suspend fun loadDetail(orderNo: String) {
            details += orderNo
        }

        override suspend fun loadAmount(orderNo: String) {
            gate?.await()
            val value = amount ?: return
            server = server.map { if (it.orderNo == orderNo) it.copy(totalPrice = value) else it }
            state.value = server
        }

        override val isRemote = true
        override val orders: StateFlow<List<Order>> = state

        override suspend fun send(orderNo: String, action: OrderAction): ActionResult {
            sent += "$orderNo $action"
            gate?.await()
            val answer = answers.removeFirstOrNull() ?: ActionResult.Done
            val to = when {
                answer == ActionResult.AutoCanceled -> OrderStatus.AUTO_CANCELED
                answer == ActionResult.CanceledByCustomer -> OrderStatus.CUSTOMER_CANCELED
                answer == ActionResult.RejectedByStore -> OrderStatus.REJECTED
                answer != ActionResult.Done -> return answer
                action == OrderAction.Accept -> OrderStatus.ACCEPTED
                action == OrderAction.Ready -> OrderStatus.READY
                action is OrderAction.Reject -> OrderStatus.REJECTED
                action == OrderAction.Cleanup -> OrderStatus.NO_SHOW
                else -> OrderStatus.COMPLETED
            }
            server = server.map { if (it.orderNo == orderNo) it.copy(status = to) else it }
            state.value = server
            return answer
        }
        override fun get(orderNo: String) = state.value.firstOrNull { it.orderNo == orderNo }

        override suspend fun refresh(): Boolean {
            refreshes += 1
            if (reachable) state.value = server
            return reachable
        }

        override fun add(order: Order) = Unit

        override fun transition(
            orderNo: String,
            to: OrderStatus,
            rejectReason: RejectReason?,
            soldOutMenus: List<String>,
        ) = TransitionResult.NOT_ALLOWED
    }

    private fun remoteViewModel(orders: RemoteOrders) =
        OrderViewModel(repository = orders, paymentGateway = gateway, clock = { now })

    @Test
    fun serverOrders_existingOnesAreQuiet_laterOnesAlert() = runTest {
        val orders = RemoteOrders(listOf(order("a")))
        val vm = remoteViewModel(orders)

        vm.reload()
        assertEquals(1, vm.uiState.value.pending.size)
        assertEquals(0, vm.uiState.value.newOrderCount)

        orders.server = listOf(order("a"), order("b"))
        now += OrderViewModel.BOARD_POLL_MILLIS - 1
        vm.onTick()
        assertEquals("3초가 되기 전에는 다시 묻지 않는다", 1, orders.refreshes)
        now += 1
        vm.onTick()

        assertEquals(2, vm.uiState.value.pending.size)
        assertEquals(1, vm.uiState.value.newOrderCount)
    }

    @Test
    fun serverOrders_customerCancelIsAnnounced() = runTest {
        val orders = RemoteOrders(listOf(order("a")))
        val vm = remoteViewModel(orders)
        val events = collectEvents(vm)
        vm.reload()

        orders.server = listOf(order("a", status = OrderStatus.CUSTOMER_CANCELED))
        now += OrderViewModel.BOARD_POLL_MILLIS
        vm.onTick()

        assertEquals(listOf<OrderEvent>(OrderEvent.CustomerCanceled(PICKUP_NO)), events)
        vm.onAccept("a")
        assertTrue(vm.uiState.value.dialog is OrderDialog.CustomerCanceled)
    }

    @Test
    fun serverTestButtons_doNothing() = runTest {
        val orders = RemoteOrders(
            listOf(
                order("a"),
                order("b", status = OrderStatus.ACCEPTED),
                order("c", status = OrderStatus.READY),
                order("d", status = OrderStatus.COMPLETED),
            ),
        )
        val vm = remoteViewModel(orders)
        val events = collectEvents(vm)
        vm.reload()

        vm.addTestOrder()
        vm.cancelByCustomerForTest()

        assertTrue(events.isEmpty())
        assertEquals(1, vm.uiState.value.pending.size)
        assertTrue(orders.sent.isEmpty())
    }

    private fun completed() = order("d", status = OrderStatus.COMPLETED)

    @Test
    fun serverRefund_asksFirst_thenSendsTheRemainingAmountOnce() = runTest {
        val orders = RemoteOrders(listOf(completed()))
        val vm = remoteViewModel(orders)
        val events = collectEvents(vm)
        vm.reload()
        orders.gate = CompletableDeferred()

        vm.onRefundClick("d")
        vm.onRefundClick("d")
        assertNull("답이 오기 전에는 창을 열지 않는다", vm.uiState.value.dialog)
        orders.gate!!.complete(Unit)
        assertEquals(4_000, (vm.uiState.value.dialog as OrderDialog.Refund).order.totalPrice)
        vm.onRefundConfirm(RefundReason.OTHER, "컵이 깨졌어요")

        val sent = orders.refunds.single()
        assertEquals(4_000, sent.amount)
        assertEquals("컵이 깨졌어요", sent.memo)
        assertTrue(sent.key.length in 1..64)
        assertEquals(listOf<OrderEvent>(OrderEvent.RefundProcessing(PICKUP_NO, 4_000)), events)
        assertTrue("서버 주문의 결제 취소는 앱이 부르지 않는다", gateway.calls.isEmpty())
    }

    @Test
    fun serverRefund_retryKeepsTheSameKey() = runTest {
        val orders = RemoteOrders(listOf(completed()))
        val vm = remoteViewModel(orders)
        val events = collectEvents(vm)
        vm.reload()
        orders.refundAnswers += RefundResult.Failed()
        orders.refundAnswers += RefundResult.Succeeded
        vm.onRefundClick("d")
        vm.onRefundConfirm(RefundReason.HYGIENE)

        vm.retry("d")

        assertEquals(2, orders.refunds.size)
        assertEquals(orders.refunds[0], orders.refunds[1])
        assertEquals(OrderEvent.Refunded(PICKUP_NO, 4_000), events.last())
    }

    @Test
    fun serverRefund_finalFailureHasNoRetry_andBlockedSaysWhy() = runTest {
        val orders = RemoteOrders(listOf(completed()))
        val vm = remoteViewModel(orders)
        val events = collectEvents(vm)
        vm.reload()
        orders.refundAnswers += RefundResult.Failed("기간이 지났어요.", retryable = false)
        vm.onRefundClick("d")
        vm.onRefundConfirm(RefundReason.HYGIENE)
        vm.retry("d")
        assertEquals(1, orders.refunds.size)
        assertEquals(
            listOf<OrderEvent>(OrderEvent.OrderActionFailed("d", PICKUP_NO, "기간이 지났어요.", retryable = false)),
            events,
        )

        orders.refundCheck = RefundCheck.Blocked(RefundBlock.EXPIRED)
        vm.onRefundClick("d")

        assertNull(vm.uiState.value.dialog)
        assertEquals(OrderEvent.RefundBlocked(RefundBlock.EXPIRED), events.last())
    }

    @Test
    fun serverNoShow_isSentAfterTwentyMinutes() = runTest {
        val orders = RemoteOrders(listOf(order("c", status = OrderStatus.READY, readyAt = START)))
        val vm = remoteViewModel(orders)
        val events = collectEvents(vm)
        vm.reload()
        vm.onNoShowClick("c")
        assertNull(vm.uiState.value.dialog)

        now = START + NO_SHOW_MILLIS
        vm.onNoShowClick("c")
        vm.onNoShowConfirm()

        assertEquals(listOf("c Cleanup"), orders.sent)
        assertEquals(listOf<OrderEvent>(OrderEvent.NoShowed(PICKUP_NO)), events)
    }

    @Test
    fun serverAccept_movesTheCardOnlyAfterTheAnswer_andIsSentOnce() = runTest {
        val orders = RemoteOrders(listOf(order("a", createdAt = START - AUTO_CANCEL_MILLIS + 1)))
        val vm = remoteViewModel(orders)
        val events = collectEvents(vm)
        vm.reload()
        orders.gate = CompletableDeferred()

        vm.onAccept("a")
        vm.onAccept("a")
        assertEquals(1, vm.uiState.value.pending.size)
        assertEquals(listOf("a Accept"), orders.sent)
        orders.gate!!.complete(Unit)

        assertEquals(1, vm.uiState.value.preparing.size)
        assertEquals(listOf<OrderEvent>(OrderEvent.Accepted(PICKUP_NO)), events)
        assertNull(vm.uiState.value.dialog)
    }

    @Test
    fun serverRequest_atThreeMinutesBlocksBothActionsUntilServerChangesState() = runTest {
        val orders = RemoteOrders(listOf(order("a"), order("b")))
        val vm = remoteViewModel(orders)
        vm.reload()
        now = START + 179_999L
        vm.onRejectClick("b")
        assertTrue(vm.uiState.value.dialog is OrderDialog.Reject)

        now += 1
        vm.onRejectConfirm(RejectReason.OVERLOAD)
        vm.onAccept("a")
        assertTrue(orders.sent.isEmpty())
        assertTrue(gateway.calls.isEmpty())
        assertEquals(OrderStatus.REQUESTED, vm.status("a"))
        assertEquals(OrderStatus.REQUESTED, vm.status("b"))

        val before = orders.refreshes
        vm.onTick()
        now += OrderViewModel.BOARD_POLL_MILLIS
        vm.onTick()
        assertEquals(before + 2, orders.refreshes)
        assertEquals(OrderStatus.REQUESTED, vm.status("a"))

        orders.server = listOf(order("a", status = OrderStatus.AUTO_CANCELED), order("b"))
        now += OrderViewModel.BOARD_POLL_MILLIS
        vm.onTick()
        assertEquals(OrderStatus.AUTO_CANCELED, vm.status("a"))
    }

    @Test
    fun serverAlreadyRejected_doesNotTreatOurActionAsSuccessful() = runTest {
        val orders = RemoteOrders(listOf(order("a")))
        val vm = remoteViewModel(orders)
        val events = collectEvents(vm)
        vm.reload()
        orders.answers += ActionResult.RejectedByStore
        vm.onAccept("a")
        advanceTimeBy(OrderViewModel.UNDO_SECONDS * 1_000L + 1)

        assertEquals(OrderStatus.REJECTED, vm.status("a"))
        assertEquals(listOf<OrderEvent>(OrderEvent.RejectedElsewhere(PICKUP_NO)), events)
    }

    @Test
    fun serverCleanup_usesTheOrderDeadlineInsteadOfTheDefaultDuration() = runTest {
        val ready = order("a", status = OrderStatus.READY, readyAt = START)
            .copy(cleanupAvailableAt = START + 5 * 60_000L)
        val orders = RemoteOrders(listOf(ready))
        val vm = remoteViewModel(orders)
        vm.reload()

        now = START + 299_999L
        vm.onNoShowClick("a")
        assertNull(vm.uiState.value.dialog)

        now += 1
        vm.onNoShowClick("a")
        vm.onNoShowConfirm()
        assertEquals(listOf("a Cleanup"), orders.sent)
    }

    @Test
    fun serverCooked_isSentAfterTheUndoTime_andStaysReadyWhileSending() = runTest {
        val orders = RemoteOrders(listOf(order("a", status = OrderStatus.ACCEPTED)))
        val vm = remoteViewModel(orders)
        vm.reload()

        vm.onCooked("a")
        vm.onUndo()
        advanceTimeBy(OrderViewModel.UNDO_SECONDS * 1_000L + 1)
        assertTrue("되돌리면 보내지 않는다", orders.sent.isEmpty())

        orders.gate = CompletableDeferred()
        vm.onCooked("a")
        assertTrue(orders.sent.isEmpty())
        advanceTimeBy(OrderViewModel.UNDO_SECONDS * 1_000L + 1)
        assertEquals(listOf("a Ready"), orders.sent)
        assertEquals(1, vm.uiState.value.ready.size)
        orders.gate!!.complete(Unit)

        assertEquals(1, vm.uiState.value.ready.size)
        assertNull(vm.uiState.value.undo)
    }

    @Test
    fun serverPickUpDuringUndo_sendsReadyThenComplete() = runTest {
        val orders = RemoteOrders(listOf(order("a", status = OrderStatus.ACCEPTED)))
        val vm = remoteViewModel(orders)
        val events = collectEvents(vm)
        vm.reload()
        vm.onCooked("a")

        vm.onPickedUp("a")

        assertEquals(listOf("a Ready", "a Complete"), orders.sent)
        assertEquals(listOf<OrderEvent>(OrderEvent.PickedUp(PICKUP_NO)), events)
        assertTrue(vm.uiState.value.ready.isEmpty())
    }

    @Test
    fun serverFailure_putsTheCardBack_andRetrySendsWhatIsLeft() = runTest {
        val orders = RemoteOrders(listOf(order("a", status = OrderStatus.ACCEPTED)))
        val vm = remoteViewModel(orders)
        val events = collectEvents(vm)
        vm.reload()
        orders.answers += ActionResult.Done
        orders.answers += ActionResult.Failed("잠시 후 다시")
        vm.onCooked("a")
        vm.onPickedUp("a")
        assertEquals(listOf<OrderEvent>(OrderEvent.OrderActionFailed("a", PICKUP_NO, "잠시 후 다시")), events)
        assertEquals("조리 완료는 됐다", 1, vm.uiState.value.ready.size)

        vm.retry("a")

        assertEquals(listOf("a Ready", "a Complete", "a Complete"), orders.sent)
        assertEquals(OrderEvent.PickedUp(PICKUP_NO), events.last())

        orders.server = listOf(order("b", status = OrderStatus.ACCEPTED))
        now += OrderViewModel.BOARD_POLL_MILLIS
        vm.onTick()
        orders.answers += ActionResult.Failed()
        vm.onCooked("b")
        advanceTimeBy(OrderViewModel.UNDO_SECONDS * 1_000L + 1)
        assertEquals("실패하면 제조중으로 돌아온다", 1, vm.uiState.value.preparing.size)
    }

    @Test
    fun serverAccept_ofACanceledOrder_showsTheDialogOnly() = runTest {
        val orders = RemoteOrders(listOf(order("a")))
        val vm = remoteViewModel(orders)
        val events = collectEvents(vm)
        vm.reload()
        orders.answers += ActionResult.CanceledByCustomer

        vm.onAccept("a")
        advanceTimeBy(OrderViewModel.UNDO_SECONDS * 1_000L + 1)

        assertTrue(vm.uiState.value.dialog is OrderDialog.CustomerCanceled)
        assertTrue("창이 있으므로 알림은 띄우지 않는다", events.isEmpty())
        assertTrue(vm.uiState.value.pending.isEmpty())
    }

    @Test
    fun serverOrders_areNeverAutoCanceledByTheApp() = runTest {
        val orders = RemoteOrders(listOf(order("a", createdAt = START - AUTO_CANCEL_MILLIS)))
        val vm = remoteViewModel(orders)
        vm.reload()

        vm.onTick()

        assertEquals(OrderStatus.REQUESTED, vm.status("a"))
        assertTrue(gateway.calls.isEmpty())
    }

    private fun OrderViewModel.closeCancelingPending() {
        onCloseClick()
        onCloseConfirm()
        onCancelPendingAndClose()
    }

    private fun remoteViewModel(orders: RemoteOrders, menus: InMemoryMenuRepository) = OrderViewModel(
        repository = orders,
        paymentGateway = gateway,
        clock = { now },
        menuRepository = menus,
    )

    @Test
    fun serverClose_rejectsEveryPendingOrderFirst() = runTest {
        val orders = RemoteOrders(listOf(order("a"), order("b")))
        val vm = remoteViewModel(orders)
        val events = collectEvents(vm)
        vm.reload()

        vm.closeCancelingPending()

        val reject = OrderAction.Reject(RejectReason.CLOSING_SOON)
        assertEquals(listOf("a $reject", "b $reject"), orders.sent)
        assertEquals(StoreStatus.Closed, vm.uiState.value.storeStatus)
        assertTrue("건마다 알리지 않는다", events.isEmpty())
        assertTrue("서버 주문의 환불은 앱이 부르지 않는다", gateway.calls.isEmpty())
    }

    @Test
    fun serverClose_staysOpenWhenARejectFails() = runTest {
        val orders = RemoteOrders(listOf(order("a"), order("b")))
        val vm = remoteViewModel(orders)
        val events = collectEvents(vm)
        vm.reload()
        orders.answers += ActionResult.Failed()

        vm.closeCancelingPending()

        assertEquals(StoreStatus.Open, vm.uiState.value.storeStatus)
        assertEquals(listOf<OrderEvent>(OrderEvent.OrderActionFailed("a", PICKUP_NO, null)), events)
        assertEquals("나머지는 계속 거절한다", 2, orders.sent.size)
    }

    @Test
    fun serverClose_asksAgainWhenAnotherOrderArrivedMeanwhile() = runTest {
        val orders = RemoteOrders(listOf(order("a")))
        val vm = remoteViewModel(orders)
        vm.reload()
        orders.gate = CompletableDeferred()
        vm.closeCancelingPending()
        orders.server = orders.server + order("late")

        orders.gate!!.complete(Unit)

        assertEquals(StoreStatus.Open, vm.uiState.value.storeStatus)
        assertEquals(StoreDialog.CloseWithPending(1), vm.uiState.value.storeDialog)
    }

    @Test
    fun serverHistory_isLoadedAfterTheBoard_onOpen_andEveryMinute() = runTest {
        val orders = RemoteOrders()
        val vm = remoteViewModel(orders)
        vm.reload()
        assertEquals(1, orders.historyLoads)
        vm.onHistoryOpened()
        assertEquals(2, orders.historyLoads)

        now += OrderViewModel.HISTORY_POLL_MILLIS - 1
        vm.onTick()
        assertEquals(2, orders.historyLoads)
        now += 1
        vm.onTick()
        assertEquals(3, orders.historyLoads)
    }

    private fun yesterday() = com.ormo.manager.domain.businessDateOf(now, java.time.ZoneId.systemDefault()).minusDays(1)

    @Test
    fun pastDay_isLoadedForThatDate_andKeptOutOfTodaysHistory() = runTest {
        val orders = RemoteOrders(listOf(order("today", status = OrderStatus.COMPLETED)))
        orders.days[yesterday()] = listOf(
            order("old1", status = OrderStatus.COMPLETED, createdAt = START - 1_000),
            order("old2", status = OrderStatus.REJECTED, createdAt = START - 2_000),
        )
        val vm = remoteViewModel(orders)
        vm.reload()

        vm.onHistoryDayChosen(yesterday())

        assertEquals(listOf(yesterday()), orders.dayLoads)
        val past = vm.uiState.value.pastDay as PastDay.Loaded
        assertEquals(yesterday(), past.date)
        assertEquals(listOf("old1", "old2"), past.orders.map { it.orderNo })
        assertEquals(listOf("today"), vm.uiState.value.history.map { it.orderNo })
    }

    @Test
    fun pastDay_comingBackToToday_dropsIt_andReloadsTodaysHistory() = runTest {
        val orders = RemoteOrders()
        orders.days[yesterday()] = listOf(order("old", status = OrderStatus.COMPLETED))
        val vm = remoteViewModel(orders)
        vm.reload()
        vm.onHistoryDayChosen(yesterday())
        val before = orders.historyLoads

        vm.onHistoryDayChosen(com.ormo.manager.domain.businessDateOf(now, java.time.ZoneId.systemDefault()))

        assertNull(vm.uiState.value.pastDay)
        assertEquals(before + 1, orders.historyLoads)
        assertEquals("다른 날의 주문은 오늘 내역에 섞이지 않는다", emptyList<String>(), vm.uiState.value.history.map { it.orderNo })
    }

    @Test
    fun pastDay_failure_isShownAsFailed_andRetryLoads() = runTest {
        val orders = RemoteOrders()
        orders.days[yesterday()] = listOf(order("old", status = OrderStatus.COMPLETED))
        orders.dayReachable = false
        val vm = remoteViewModel(orders)
        vm.reload()

        vm.onHistoryDayChosen(yesterday())
        assertEquals(PastDay.Failed(yesterday()), vm.uiState.value.pastDay)

        orders.dayReachable = true
        vm.onHistoryDayChosen(yesterday())
        assertEquals(listOf("old"), (vm.uiState.value.pastDay as PastDay.Loaded).orders.map { it.orderNo })
    }

    @Test
    fun pastDay_isLoadingUntilTheAnswerArrives() = runTest {
        val orders = RemoteOrders()
        orders.days[yesterday()] = listOf(order("old", status = OrderStatus.COMPLETED))
        val vm = remoteViewModel(orders)
        vm.reload()
        orders.gate = CompletableDeferred()

        vm.onHistoryDayChosen(yesterday())
        assertEquals(PastDay.Loading(yesterday()), vm.uiState.value.pastDay)

        orders.gate!!.complete(Unit)
        assertTrue(vm.uiState.value.pastDay is PastDay.Loaded)
    }

    @Test
    fun pastDay_selectingAnOrderPastTheRefundPeriod_blocksTheButton() = runTest {
        val old = order("old", status = OrderStatus.COMPLETED, createdAt = now - 3 * 24 * 60 * 60_000L)
        val recent = order("recent", status = OrderStatus.COMPLETED, createdAt = now - 24 * 60 * 60_000L)
        val orders = RemoteOrders(listOf(old, recent))
        orders.refundCheck = RefundCheck.Blocked(RefundBlock.EXPIRED)
        val vm = remoteViewModel(orders)
        vm.reload()

        vm.onHistorySelected("old")

        assertEquals(setOf("old"), vm.uiState.value.refundExpired)
        orders.refundCheck = RefundCheck.Allowed(4_000)
        vm.onHistorySelected("recent")
        assertEquals("기간 안이면 막지 않는다", setOf("old"), vm.uiState.value.refundExpired)
    }

    @Test
    fun todaysOrder_isNeverCheckedForTheRefundPeriod() = runTest {
        val orders = RemoteOrders(listOf(order("today", status = OrderStatus.COMPLETED, createdAt = now)))
        orders.refundCheck = RefundCheck.Blocked(RefundBlock.EXPIRED)
        val vm = remoteViewModel(orders)
        vm.reload()

        vm.onHistorySelected("today")

        assertEquals(emptySet<String>(), vm.uiState.value.refundExpired)
    }

    @Test
    fun serverHistory_selectionChecksOnlyUnconfirmedRefunds() = runTest {
        val orders = RemoteOrders(
            listOf(
                order("a", status = OrderStatus.REJECTED).copy(refundPending = true),
                order("b", status = OrderStatus.COMPLETED),
            ),
        )
        val vm = remoteViewModel(orders)
        vm.reload()

        vm.onHistorySelected("a")
        vm.onHistorySelected("b")

        assertEquals(listOf("a"), orders.details)
    }

    @Test
    fun serverAutoCancel_isAnnounced_andExplainsAnOpenDialog() = runTest {
        val orders = RemoteOrders(listOf(order("a")))
        val vm = remoteViewModel(orders)
        val events = collectEvents(vm)
        vm.reload()
        vm.onRejectClick("a")

        orders.server = listOf(order("a", status = OrderStatus.AUTO_CANCELED))
        now += OrderViewModel.BOARD_POLL_MILLIS
        vm.onTick()

        assertTrue(vm.uiState.value.dialog is OrderDialog.Expired)
        assertEquals(listOf<OrderEvent>(OrderEvent.AutoCanceled(PICKUP_NO)), events)
        assertTrue(gateway.calls.isEmpty())
    }

    @Test
    fun serverAccept_ofAnAutoCanceledOrder_showsTheDialogOnly() = runTest {
        val orders = RemoteOrders(listOf(order("a")))
        val vm = remoteViewModel(orders)
        val events = collectEvents(vm)
        vm.reload()
        orders.answers += ActionResult.AutoCanceled

        vm.onAccept("a")
        advanceTimeBy(OrderViewModel.UNDO_SECONDS * 1_000L + 1)

        assertTrue(vm.uiState.value.dialog is OrderDialog.Expired)
        assertTrue(events.isEmpty())
    }

    // ---- 서버 메뉴 ----

    private class RecordingMenu : MenuGateway {
        val sent = mutableListOf<String>()
        var loads = 0
        var failing = false

        override val menus = MutableStateFlow(
            listOf(MenuItem("아메리카노", 0, MenuCategory.COFFEE, serverId = 7)),
        )
        override val optionGroups = MutableStateFlow(emptyList<OptionGroup>())
        override val state = MutableStateFlow(MenuLoad.LOADED)
        override val editable = MutableStateFlow(false)
        override val categories = MutableStateFlow(emptyList<ServerCategory>())
        var answer: MenuEdit = MenuEdit.Done

        override suspend fun load(): Boolean {
            loads += 1
            return true
        }

        override suspend fun setMenuSoldOut(menuId: String, soldOut: Boolean, todayOnly: Boolean) =
            record("menu $menuId $soldOut" + if (todayOnly) " today" else "")

        override suspend fun saveMenu(menuId: String?, item: MenuItem) = edit("save $menuId ${item.name}")

        override suspend fun deleteMenu(menuId: String) = edit("delete $menuId")

        override suspend fun restoreMenu(menuId: String) = edit("restore $menuId")

        override suspend fun addOptionGroup(group: OptionGroup, menuIds: List<String>) =
            edit("group ${group.name} $menuIds")

        override suspend fun uploadPhoto(jpeg: ByteArray) = Result.success("photo")

        private fun edit(line: String): MenuEdit {
            sent += line
            return answer
        }

        override suspend fun setOptionSoldOut(optionId: String, menuName: String?, soldOut: Boolean) =
            record("option $optionId $menuName $soldOut")

        private fun record(line: String): Result<Unit> {
            sent += line
            return if (failing) Result.failure(IOException()) else Result.success(Unit)
        }
    }

    private fun menuServerViewModel(orders: RemoteOrders, menu: RecordingMenu) = OrderViewModel(
        repository = orders,
        paymentGateway = gateway,
        clock = { now },
        serverMenu = menu,
    )

    @Test
    fun serverMenu_isShown_loadedWithTheBoard_andOnOpen() = runTest {
        val menu = RecordingMenu()
        val vm = menuServerViewModel(RemoteOrders(), menu)

        vm.reload()
        assertEquals(1, menu.loads)
        vm.onMenuOpened()
        assertEquals(2, menu.loads)
        assertEquals(listOf("7"), vm.menus.value.map { it.id })
    }

    @Test
    fun serverSoldOut_isSent_warnsPendingOrders_andCanBeRetried() = runTest {
        val menu = RecordingMenu()
        val orders = RemoteOrders(listOf(order("a")))
        val vm = menuServerViewModel(orders, menu)
        val events = collectEvents(vm)
        vm.reload()

        vm.onSoldOutChange("7", true)
        vm.onOptionSoldOutChange("사이즈/L", true)
        vm.onOptionMenuSoldOutChange("사이즈/L", "아메리카노", false)

        assertEquals(
            listOf("menu 7 true", "option 사이즈/L null true", "option 사이즈/L 아메리카노 false"),
            menu.sent,
        )
        assertEquals(listOf<OrderEvent>(OrderEvent.SoldOutInPendingOrders(1)), events)

        menu.failing = true
        vm.onSoldOutChange("7", false)
        assertEquals(OrderEvent.SoldOutFailed("menu:7"), events.last())
        menu.failing = false
        vm.retry("menu:7")
        assertEquals(listOf("menu 7 false", "menu 7 false"), menu.sent.takeLast(2))
    }

    @Test
    fun serverReject_soldOutIsSentOnlyAfterTheRejectSucceeds() = runTest {
        val menu = RecordingMenu()
        val orders = RemoteOrders(listOf(order("a"), order("b")))
        val vm = menuServerViewModel(orders, menu)
        vm.reload()
        orders.answers += ActionResult.Failed()

        vm.onRejectClick("a")
        vm.onRejectConfirm(RejectReason.OUT_OF_STOCK, listOf("아메리카노"))
        assertTrue(menu.sent.isEmpty())

        vm.onRejectClick("b")
        vm.onRejectConfirm(RejectReason.OUT_OF_STOCK, listOf("아메리카노"))
        assertEquals(listOf("menu 7 true"), menu.sent)
    }

    @Test
    fun serverReject_soldOutIsForToday_whenTheServerSupportsIt() = runTest {
        val menu = RecordingMenu().apply { editable.value = true }
        val vm = menuServerViewModel(RemoteOrders(listOf(order("a"))), menu)
        vm.reload()

        vm.onRejectClick("a")
        vm.onRejectConfirm(RejectReason.OUT_OF_STOCK, listOf("아메리카노"))

        assertEquals(listOf("menu 7 true today"), menu.sent)
    }

    @Test
    fun serverMenuEdit_isSentOnlyWhenClosed_andReportsWhy() = runTest {
        val menu = RecordingMenu().apply { editable.value = true }
        val vm = menuServerViewModel(RemoteOrders(), menu)
        val events = collectEvents(vm)
        vm.reload()
        val edited = MenuItem("아메리카노", 4_200, MenuCategory.COFFEE)

        assertEquals("영업 중에는 보내지 않는다", false, vm.saveMenu("아메리카노", edited))
        assertTrue(menu.sent.isEmpty())

        vm.closeStore()
        val before = events.size
        assertTrue(vm.saveMenu("아메리카노", edited))
        menu.answer = MenuEdit.PinRequired
        assertEquals(false, vm.saveMenu(null, edited.copy(name = "모카")))
        menu.answer = MenuEdit.Rejected("같은 이름의 메뉴가 있어요.")
        assertEquals(false, vm.saveMenu("아메리카노", edited))
        vm.onDeleteMenu("아메리카노")

        assertEquals(
            listOf("save 7 아메리카노", "save null 모카", "save 7 아메리카노", "delete 7"),
            menu.sent,
        )
        assertEquals(
            listOf(
                OrderEvent.MenuPinRequired,
                OrderEvent.MenuChangeFailed("같은 이름의 메뉴가 있어요."),
                OrderEvent.MenuChangeFailed("같은 이름의 메뉴가 있어요."),
            ),
            events.drop(before),
        )
    }

    @Test
    fun serverMenuDelete_canBeUndone() = runTest {
        val menu = RecordingMenu().apply { editable.value = true }
        val vm = menuServerViewModel(RemoteOrders(), menu)
        val events = collectEvents(vm)
        vm.reload()
        vm.closeStore()
        val before = events.size

        vm.onDeleteMenu("아메리카노")
        val deleted = events.drop(before).single() as OrderEvent.MenuDeleted
        vm.onRestoreMenu(deleted.removed)

        assertEquals(listOf("delete 7", "restore 7"), menu.sent)
    }

    private fun unpriced(no: String) = order(no, total = 0)

    @Test
    fun serverReject_opensAtOnce_fillsTheAmount_andIsSentWithoutPaymentCancel() = runTest {
        val orders = RemoteOrders(listOf(unpriced("a"))).apply { amount = 9_000 }
        val menus = InMemoryMenuRepository(listOf(MenuItem("아메리카노", 4_000, MenuCategory.COFFEE)))
        val vm = remoteViewModel(orders, menus)
        val events = collectEvents(vm)
        vm.reload()
        orders.gate = CompletableDeferred()

        vm.onRejectClick("a")
        assertEquals(0, (vm.uiState.value.dialog as OrderDialog.Reject).order.totalPrice)
        orders.gate!!.complete(Unit)
        assertEquals(9_000, (vm.uiState.value.dialog as OrderDialog.Reject).order.totalPrice)

        vm.onRejectConfirm(RejectReason.OUT_OF_STOCK, listOf("아메리카노"))

        assertEquals(listOf("a ${OrderAction.Reject(RejectReason.OUT_OF_STOCK)}"), orders.sent)
        assertEquals(listOf<OrderEvent>(OrderEvent.Rejected(PICKUP_NO)), events)
        assertTrue(vm.uiState.value.pending.isEmpty())
        assertTrue(gateway.calls.isEmpty())
        assertTrue("품절은 아직 서버에 보내지 못하므로 앱에서만 바꾸지 않는다", vm.menus.value.none { it.soldOut })
    }

    @Test
    fun serverReject_lateAmountDoesNotReopenAClosedDialog() = runTest {
        val orders = RemoteOrders(listOf(unpriced("a"))).apply { amount = 9_000 }
        val vm = remoteViewModel(orders)
        vm.reload()
        orders.gate = CompletableDeferred()
        vm.onRejectClick("a")
        vm.onDialogDismiss()

        orders.gate!!.complete(Unit)

        assertNull(vm.uiState.value.dialog)
    }

    @Test
    fun serverOrders_staleBoardIsShownAsDisconnected() = runTest {
        val orders = RemoteOrders(listOf(order("a")))
        val vm = remoteViewModel(orders)
        val events = collectEvents(vm)
        vm.reload()
        orders.reachable = false

        now += OrderViewModel.BOARD_POLL_MILLIS
        vm.onTick()
        assertFalse("잠깐의 실패는 알리지 않는다", vm.uiState.value.offline)
        now = START + OrderViewModel.BOARD_STALE_MILLIS
        vm.onTick()
        assertTrue(vm.uiState.value.offline)
        assertEquals("받아 둔 주문은 남긴다", 1, vm.uiState.value.pending.size)

        orders.reachable = true
        now += OrderViewModel.BOARD_POLL_MILLIS
        vm.onTick()
        assertFalse(vm.uiState.value.offline)
        assertEquals(OrderEvent.Reconnected, events.last())
    }

    // ---- 접수 대기 ----

    @Test
    fun accept_movesToPreparingAtOnce_andCanBeUndoneForTenSeconds() = runTest {
        val vm = viewModel(order("A"))
        val events = collectEvents(vm)

        vm.onAccept("A")
        vm.onAccept("A")

        assertEquals(listOf("A"), vm.uiState.value.preparing.map { it.orderNo })
        assertEquals(UndoKind.ACCEPTED, vm.uiState.value.undo?.kind)
        assertEquals(OrderViewModel.UNDO_SECONDS, vm.uiState.value.undo?.secondsLeft)

        vm.onUndo()
        advanceTimeBy(OrderViewModel.UNDO_SECONDS * 1_000L + 1)
        assertEquals(listOf("A"), vm.uiState.value.pending.map { it.orderNo })

        vm.onAccept("A")
        advanceTimeBy(OrderViewModel.UNDO_SECONDS * 1_000L + 1)
        assertEquals(listOf("A"), vm.uiState.value.preparing.map { it.orderNo })
        assertNull(vm.uiState.value.undo)
        assertTrue("되돌리기 알림이 수락을 이미 알렸다", events.isEmpty())
        assertEquals("수락은 결제 취소를 호출하지 않는다", 0, gateway.calls.size)
    }

    @Test
    fun serverAccept_isSentOnlyAfterTheUndoTime() = runTest {
        val orders = RemoteOrders(listOf(order("a"), order("b")))
        val vm = remoteViewModel(orders)
        vm.reload()

        vm.onAccept("a")
        advanceTimeBy(OrderViewModel.UNDO_SECONDS * 1_000L - 1)
        assertTrue(orders.sent.isEmpty())
        vm.onUndo()
        advanceTimeBy(2)
        assertTrue("되돌리면 보내지 않는다", orders.sent.isEmpty())

        vm.onAccept("a")
        vm.onAccept("b")
        assertEquals("다른 카드를 처리하면 앞 건은 바로 보낸다", listOf("a Accept"), orders.sent)
        advanceTimeBy(OrderViewModel.UNDO_SECONDS * 1_000L + 1)
        assertEquals(listOf("a Accept", "b Accept"), orders.sent)
        assertEquals(2, vm.uiState.value.preparing.size)
    }

    @Test
    fun serverAccept_isDroppedWhenTheCustomerCancelsOrTheConnectionDrops() = runTest {
        val orders = RemoteOrders(listOf(order("a"), order("b")))
        val vm = remoteViewModel(orders)
        vm.reload()

        vm.onAccept("a")
        orders.server = listOf(order("a", status = OrderStatus.CUSTOMER_CANCELED), order("b"))
        now += OrderViewModel.BOARD_POLL_MILLIS
        vm.onTick()
        assertNull(vm.uiState.value.undo)

        vm.onAccept("b")
        vm.onConnectionChange(false)
        advanceTimeBy(OrderViewModel.UNDO_SECONDS * 1_000L + 1)

        assertTrue(orders.sent.isEmpty())
        assertEquals(OrderStatus.REQUESTED, vm.status("b"))
    }

    @Test
    fun cookedRightAfterAccept_sendsTheAcceptFirst() = runTest {
        val orders = RemoteOrders(listOf(order("a")))
        val vm = remoteViewModel(orders)
        vm.reload()

        vm.onAccept("a")
        vm.onCooked("a")
        assertEquals(listOf("a Accept"), orders.sent)
        assertEquals(1, vm.uiState.value.ready.size)

        advanceTimeBy(OrderViewModel.UNDO_SECONDS * 1_000L + 1)
        assertEquals(listOf("a Accept", "a Ready"), orders.sent)
    }

    @Test
    fun reject_withReason_cancelsFullAmount_andKeepsSoldOutMenus() = runTest {
        val vm = viewModel(order("A", total = 9_800))

        vm.onRejectClick("A")
        assertEquals("창만 열고 상태는 그대로", OrderStatus.REQUESTED, vm.status("A"))
        vm.onRejectConfirm(RejectReason.OUT_OF_STOCK, listOf("아메리카노"))

        val rejected = vm.uiState.value.history.single()
        assertEquals(OrderStatus.REJECTED, rejected.status)
        assertEquals(RejectReason.OUT_OF_STOCK, rejected.rejectReason)
        assertEquals(listOf("아메리카노"), rejected.soldOutMenus)
        assertEquals(listOf(RecordingGateway.Call("A", "OUT_OF_STOCK", 9_800)), gateway.calls)
    }

    @Test
    fun reject_otherReason_ignoresSoldOut_andDismissChangesNothing() = runTest {
        val vm = viewModel(order("A"), order("B"))
        vm.onRejectClick("A")
        vm.onDialogDismiss()
        assertEquals(OrderStatus.REQUESTED, vm.status("A"))
        assertEquals(0, gateway.calls.size)

        vm.onRejectClick("B")
        vm.onRejectConfirm(RejectReason.OVERLOAD, listOf("아메리카노"))
        assertEquals(emptyList<String>(), vm.uiState.value.history.single().soldOutMenus)
    }

    // ---- 자동 취소 ----

    @Test
    fun tick_autoCancelsOnlyAfterThreeMinutes_withFullRefund() = runTest {
        val vm = viewModel(order("A", total = 4_000))
        val events = collectEvents(vm)

        now = START + AUTO_CANCEL_MILLIS - 1
        vm.onTick()
        assertEquals(OrderStatus.REQUESTED, vm.status("A"))

        now = START + AUTO_CANCEL_MILLIS
        vm.onTick()
        vm.onTick()

        assertEquals(OrderStatus.AUTO_CANCELED, vm.status("A"))
        assertEquals(listOf(RecordingGateway.Call("A", "AUTO_CANCEL_TIMEOUT", 4_000)), gateway.calls)
        assertEquals(
            listOf(OrderEvent.AutoCancelSoon(PICKUP_NO), OrderEvent.AutoCanceled(PICKUP_NO)),
            events,
        )
    }

    @Test
    fun accept_afterDeadline_showsExpiredDialog() = runTest {
        val vm = viewModel(order("A"))
        now = START + AUTO_CANCEL_MILLIS

        vm.onAccept("A")

        assertTrue(vm.uiState.value.dialog is OrderDialog.Expired)
        assertEquals(OrderStatus.AUTO_CANCELED, vm.status("A"))
    }

    @Test
    fun tick_doesNotRetryFailedAutoCancelEverySecond() = runTest {
        gateway.result = Result.failure(RuntimeException("network"))
        val vm = viewModel(order("A"))
        now = START + AUTO_CANCEL_MILLIS

        vm.onTick()
        vm.onTick()

        assertEquals(1, gateway.calls.size)
        assertEquals(OrderStatus.REQUESTED, vm.status("A"))
    }

    // ---- 조리 완료 · 되돌리기 ----

    @Test
    fun cooked_movesImmediately_andUndoRestores() = runTest {
        val vm = viewModel(order("A", OrderStatus.ACCEPTED))

        vm.onCooked("A")
        assertEquals(OrderStatus.READY, vm.status("A"))
        assertEquals(10, vm.uiState.value.undo?.secondsLeft)

        advanceTimeBy(3_000)
        runCurrent()
        assertEquals(7, vm.uiState.value.undo?.secondsLeft)

        vm.onUndo()
        advanceTimeBy(20_000)
        runCurrent()
        assertEquals(OrderStatus.ACCEPTED, vm.status("A"))
        assertNull(vm.uiState.value.undo)
    }

    @Test
    fun cooked_isCommittedAfterTenSeconds() = runTest {
        val vm = viewModel(order("A", OrderStatus.ACCEPTED))
        vm.onCooked("A")

        advanceTimeBy(10_000)
        runCurrent()

        assertNull(vm.uiState.value.undo)
        assertEquals(OrderStatus.READY, vm.status("A"))
        vm.onUndo()
        assertEquals("확정 뒤에는 되돌릴 수 없다", OrderStatus.READY, vm.status("A"))
    }

    @Test
    fun cooked_anotherCard_commitsPreviousOne() = runTest {
        val vm = viewModel(order("A", OrderStatus.ACCEPTED), order("B", OrderStatus.ACCEPTED))
        vm.onCooked("A")
        vm.onCooked("B")

        assertEquals("B", vm.uiState.value.undo?.orderNo)
        vm.onUndo()
        assertEquals(OrderStatus.READY, vm.status("A"))
        assertEquals(OrderStatus.ACCEPTED, vm.status("B"))
    }

    // ---- 픽업 대기 ----

    @Test
    fun pickedUp_movesToHistory() = runTest {
        val vm = viewModel(order("A", OrderStatus.ACCEPTED))
        vm.onCooked("A")
        vm.onPickedUp("A")

        assertEquals(OrderStatus.COMPLETED, vm.status("A"))
        assertNull(vm.uiState.value.undo)
    }

    @Test
    fun noShow_onlyAfterTwentyMinutes_withoutRefund() = runTest {
        val vm = viewModel(order("A", OrderStatus.READY, readyAt = START))

        now = START + NO_SHOW_MILLIS - 1
        vm.onNoShowClick("A")
        assertNull(vm.uiState.value.dialog)

        now = START + NO_SHOW_MILLIS
        vm.onNoShowClick("A")
        vm.onNoShowConfirm()

        assertEquals(OrderStatus.NO_SHOW, vm.status("A"))
        assertEquals(0, gateway.calls.size)
    }

    // ---- 환불 ----

    @Test
    fun refund_completedAndNoShow_fullAmount() = runTest {
        val vm = viewModel(
            order("C", OrderStatus.COMPLETED, total = 15_000),
            order("N", OrderStatus.NO_SHOW, total = 3_000),
        )
        val events = collectEvents(vm)

        vm.onRefundClick("C")
        vm.onRefundConfirm(RefundReason.WRONG_DRINK)
        vm.onRefundClick("N")
        vm.onRefundConfirm(RefundReason.OTHER)

        assertEquals(OrderStatus.REFUNDED, vm.status("C"))
        assertEquals(OrderStatus.REFUNDED, vm.status("N"))
        assertEquals(
            listOf(
                RecordingGateway.Call("C", "REFUND_BY_OWNER:WRONG_DRINK", 15_000),
                RecordingGateway.Call("N", "REFUND_BY_OWNER:OTHER", 3_000),
            ),
            gateway.calls,
        )
        assertEquals(OrderEvent.Refunded(PICKUP_NO, 15_000), events.first())
    }

    @Test
    fun refund_isNotAllowedForBoardOrCanceledOrders() = runTest {
        val statuses = listOf(
            OrderStatus.REQUESTED, OrderStatus.ACCEPTED, OrderStatus.READY, OrderStatus.REJECTED,
            OrderStatus.AUTO_CANCELED, OrderStatus.CUSTOMER_CANCELED, OrderStatus.REFUNDED,
        )
        val vm = viewModel(*statuses.map { order(it.name, it) }.toTypedArray())

        statuses.forEach {
            vm.onRefundClick(it.name)
            assertNull("$it", vm.uiState.value.dialog)
        }
        assertEquals(0, gateway.calls.size)
    }

    @Test
    fun refund_doubleTapWhilePaymentIsInFlight_callsGatewayOnce() = runTest {
        gateway.gate = CompletableDeferred()
        val vm = viewModel(order("A", OrderStatus.COMPLETED))

        vm.onRefundClick("A")
        vm.onRefundConfirm(RefundReason.HYGIENE) // 결제 취소 응답 대기 중
        vm.onRefundClick("A")
        vm.onRefundConfirm(RefundReason.HYGIENE) // inFlight 가드로 무시되어야 한다

        assertEquals(1, gateway.calls.size)
        gateway.gate!!.complete(Unit)
        assertEquals(OrderStatus.REFUNDED, vm.status("A"))
    }

    @Test
    fun paymentCancelFailure_keepsStatus_andEmitsFailureEvent() = runTest {
        gateway.result = Result.failure(RuntimeException("network"))
        val vm = viewModel(order("A", OrderStatus.COMPLETED))
        val events = collectEvents(vm)

        vm.onRefundClick("A")
        vm.onRefundConfirm(RefundReason.WRONG_DRINK)

        assertEquals(OrderStatus.COMPLETED, vm.status("A"))
        assertEquals(listOf<OrderEvent>(OrderEvent.PaymentCancelFailed("A", PICKUP_NO)), events)
    }

    // ---- 새 주문 알림 ----

    @Test
    fun newOrders_areCounted_butExistingOnesAreNot() = runTest {
        val vm = viewModel(order("A"))
        assertEquals("앱을 열 때 있던 주문은 알리지 않는다", 0, vm.uiState.value.newOrderCount)

        vm.addTestOrder()
        vm.addTestOrder()
        assertEquals(2, vm.uiState.value.newOrderCount)
        assertEquals(2, vm.uiState.value.newOrderSeq)

        // 수락/거절을 누른 주문은 알림에서 빠진다.
        val (first, second) = vm.uiState.value.pending.filter { it.orderNo != "A" }
        vm.onAccept(first.orderNo)
        assertEquals(1, vm.uiState.value.newOrderCount)
        vm.onRejectClick(second.orderNo)
        assertEquals(0, vm.uiState.value.newOrderCount)
    }

    @Test
    fun newOrderAlert_canBeDismissed_andComesBackForTheNextOrder() = runTest {
        val vm = viewModel()
        vm.addTestOrder()
        vm.onNewOrdersSeen()
        assertEquals(0, vm.uiState.value.newOrderCount)
        assertEquals("주문은 접수 대기에 그대로", 1, vm.uiState.value.pending.size)

        vm.addTestOrder()
        assertEquals(1, vm.uiState.value.newOrderCount)
    }

    @Test
    fun tick_warnsOnceAtTwoMinutes_andAgainAtOneMinute() = runTest {
        val vm = viewModel(order("A"))
        val events = collectEvents(vm)
        val warning = OrderEvent.AutoCancelSoon(PICKUP_NO)

        now = START + AUTO_CANCEL_MILLIS - 2 * 60_000L - 1
        vm.onTick()
        assertEquals(emptyList<OrderEvent>(), events)

        now += 1
        vm.onTick()
        vm.onTick()
        assertEquals(listOf<OrderEvent>(warning), events)

        now = START + AUTO_CANCEL_MILLIS - 60_000L - 1
        vm.onTick()
        assertEquals(listOf<OrderEvent>(warning), events)

        now += 1
        vm.onTick()
        vm.onTick()
        assertEquals(listOf<OrderEvent>(warning, warning), events)
    }

    @Test
    fun tick_warnsOnlyOnce_whenBothTimesAlreadyPassed() = runTest {
        val vm = viewModel(order("A"))
        val events = collectEvents(vm)

        now = START + AUTO_CANCEL_MILLIS - 30_000L
        vm.onTick()
        vm.onTick()

        assertEquals(listOf<OrderEvent>(OrderEvent.AutoCancelSoon(PICKUP_NO)), events)
    }

    @Test
    fun retry_afterPaymentFailure_processesTheOrder() = runTest {
        gateway.result = Result.failure(RuntimeException("network"))
        val vm = viewModel(order("A"))
        vm.onRejectClick("A")
        vm.onRejectConfirm(RejectReason.OVERLOAD)
        assertEquals(OrderStatus.REQUESTED, vm.status("A"))

        gateway.result = Result.success(Unit)
        vm.retry("A")

        assertEquals(OrderStatus.REJECTED, vm.status("A"))
        assertEquals(2, gateway.calls.size)
        vm.retry("A")
        assertEquals("한 번 성공한 요청은 다시 보내지 않는다", 2, gateway.calls.size)
    }

    // ---- 메뉴 품절 ----

    private fun menuViewModel(menus: InMemoryMenuRepository, vararg orders: Order) = OrderViewModel(
        InMemoryOrderRepository(orders.toList()) { now },
        gateway,
        { now },
        menus,
    )

    private fun menuRepository(vararg names: String) =
        InMemoryMenuRepository(names.map { MenuItem(it, 4_000, MenuCategory.COFFEE) })

    @Test
    fun soldOut_warnsWhenPendingOrdersContainTheMenu() = runTest {
        val menus = menuRepository("아메리카노", "카페라떼")
        val vm = menuViewModel(menus, order("A"), order("B"), order("C", OrderStatus.ACCEPTED))
        val events = collectEvents(vm)

        vm.onSoldOutChange("카페라떼", true)
        vm.onSoldOutChange("아메리카노", true)
        vm.onSoldOutChange("아메리카노", false)

        assertEquals(listOf<OrderEvent>(OrderEvent.SoldOutInPendingOrders(2)), events)
        assertEquals(listOf("카페라떼"), vm.menus.value.filter { it.soldOut }.map { it.name })
    }

    @Test
    fun rejectWithSoldOutChecked_marksTheMenuSoldOut() = runTest {
        val menus = menuRepository("아메리카노")
        val vm = menuViewModel(menus, order("A"))

        vm.onRejectClick("A")
        vm.onRejectConfirm(RejectReason.OUT_OF_STOCK, listOf("아메리카노"))

        assertEquals(setOf("아메리카노"), menus.soldOutNames())
    }

    @Test
    fun testOrder_leavesOutSoldOutMenus() = runTest {
        val menus = menuRepository("아메리카노", "바닐라라떼")
        val vm = menuViewModel(menus)
        vm.onSoldOutChange("바닐라라떼", true)

        vm.addTestOrder()

        val added = vm.uiState.value.pending.single()
        assertEquals(listOf("아메리카노"), added.lines.map { it.name })
        assertEquals(added.lines.sumOf { it.amount }, added.totalPrice)
    }

    @Test
    fun soldOutOption_isReflected_andLeftOutOfTestOrders() = runTest {
        val menus = InMemoryMenuRepository(
            initialOptions = listOf(
                OptionGroup(
                    "샷", required = false,
                    options = listOf(MenuOption("1샷 추가", 900), MenuOption("ICE", 0)),
                ),
            ),
        )
        val vm = menuViewModel(menus)

        vm.onOptionSoldOutChange("1샷 추가", true)
        assertEquals(setOf("1샷 추가"), menus.soldOutOptionNames())
        assertEquals(true, vm.optionGroups.value.single().options.first().soldOut)

        // 첫 예시 주문의 둘째 줄(바닐라라떼 ICE · 1샷 추가)은 빠진다.
        vm.addTestOrder()
        assertEquals(listOf("아메리카노"), vm.uiState.value.pending.single().lines.map { it.name })

        vm.onOptionSoldOutChange("1샷 추가", false)
        assertEquals(emptySet<String>(), menus.soldOutOptionNames())
    }

    // ---- 메뉴·옵션 추가 · 수정 · 삭제 ----

    private fun OrderViewModel.closeStore() {
        onCloseClick()
        onCloseConfirm()
    }

    private fun item(name: String, price: Int = 4_000) = MenuItem(name, price, MenuCategory.COFFEE)

    @Test
    fun menuEditing_isRejectedUnlessClosed() = runTest {
        val menus = menuRepository("아메리카노")
        val vm = menuViewModel(menus)

        assertEquals(false, vm.saveMenu(null, item("라떼")))
        vm.onDeleteMenu("아메리카노")
        val group = OptionGroup("우유", required = true, options = listOf(MenuOption("오트", 500)))
        assertEquals(false, vm.addOptionGroup(group, emptySet()))

        assertEquals(listOf("아메리카노"), vm.menus.value.map { it.name })
        assertTrue(vm.optionGroups.value.isEmpty())
    }

    @Test
    fun saveMenu_needsNameAndPrice_andRejectsDuplicates_keepingSoldOut() = runTest {
        val menus = menuRepository("아메리카노", "카페라떼")
        val vm = menuViewModel(menus)
        vm.onSoldOutChange("카페라떼", true)
        vm.closeStore()

        assertEquals(false, vm.saveMenu(null, item(" ")))
        assertEquals(false, vm.saveMenu(null, item("모카", price = 0)))
        assertEquals(false, vm.saveMenu("카페라떼", item("아메리카노")))
        assertTrue(vm.saveMenu("카페라떼", item("오트라떼", 5_000)))
        assertTrue(vm.saveMenu(null, item("모카")))

        assertEquals(listOf("아메리카노", "오트라떼", "모카"), vm.menus.value.map { it.name })
        assertEquals(setOf("오트라떼"), menus.soldOutNames())
        assertTrue("바뀌기 전 이름은 주문할 수 없다", "카페라떼" in menus.unavailableNames())
    }

    @Test
    fun deletedMenu_canBeRestoredToItsPlace() = runTest {
        val menus = menuRepository("아메리카노", "카페라떼", "모카")
        val vm = menuViewModel(menus)
        val events = collectEvents(vm)
        vm.closeStore()

        vm.onDeleteMenu("카페라떼")
        assertEquals(listOf("아메리카노", "모카"), vm.menus.value.map { it.name })
        assertTrue("카페라떼" in menus.unavailableNames())

        vm.onRestoreMenu((events.last() as OrderEvent.MenuDeleted).removed)

        assertEquals(listOf("아메리카노", "카페라떼", "모카"), vm.menus.value.map { it.name })
        assertEquals(emptySet<String>(), menus.unavailableNames())
    }

    @Test
    fun hiddenMenu_isLeftOutOfTestOrders() = runTest {
        val menus = menuRepository("아메리카노", "바닐라라떼")
        val vm = menuViewModel(menus)
        vm.closeStore()
        vm.saveMenu("바닐라라떼", item("바닐라라떼").copy(hidden = true))
        vm.onOpenStore()

        vm.addTestOrder()

        assertEquals(listOf("아메리카노"), vm.uiState.value.pending.single().lines.map { it.name })
    }

    @Test
    fun newOptionGroup_isLinkedToChosenMenus_andNamesMustBeUnique() = runTest {
        val menus = menuRepository("아메리카노", "카페라떼")
        val vm = menuViewModel(menus)
        vm.closeStore()
        val milk = OptionGroup(
            "우유", required = true,
            options = listOf(MenuOption("일반 우유", 0), MenuOption("오트 우유", 500)),
        )

        assertTrue(vm.addOptionGroup(milk, setOf("카페라떼")))
        assertEquals(false, vm.addOptionGroup(milk, emptySet()))
        assertEquals(
            "다른 그룹의 항목 이름도 겹치면 안 된다",
            false,
            vm.addOptionGroup(milk.copy(name = "두유", options = listOf(MenuOption("오트 우유", 0))), emptySet()),
        )

        assertEquals(listOf(emptyList(), listOf("우유")), vm.menus.value.map { it.optionGroups })
        assertEquals(1, vm.menus.value.countUsing("우유"))
    }

    // ---- 영업 상태 ----

    @Test
    fun pause_blocksNewOrders_andReopensWhenTimeIsUp() = runTest {
        val vm = viewModel()
        val events = collectEvents(vm)
        vm.onPauseClick()
        vm.onPauseConfirm(20, PauseReason.BUSY)
        assertEquals(StoreStatus.Paused(START + 20 * 60_000L, PauseReason.BUSY), vm.uiState.value.storeStatus)

        vm.addTestOrder()
        assertEquals(0, vm.uiState.value.pending.size)

        now = START + 20 * 60_000L - 1
        vm.onTick()
        assertTrue(vm.uiState.value.storeStatus is StoreStatus.Paused)
        now += 1
        vm.onTick()

        assertEquals(StoreStatus.Open, vm.uiState.value.storeStatus)
        assertEquals(
            listOf(OrderEvent.OrdersNotAccepted, OrderEvent.StoreResumed(automatic = true)),
            events,
        )
    }

    @Test
    fun pauseWithoutDuration_staysUntilReopened() = runTest {
        val vm = viewModel()
        val events = collectEvents(vm)
        vm.onPauseClick()
        vm.onPauseConfirm(null, PauseReason.PREPARING)
        now = START + 24 * 60 * 60_000L
        vm.onTick()
        assertTrue(vm.uiState.value.storeStatus is StoreStatus.Paused)

        vm.onOpenStore()
        vm.onOpenStore()
        assertEquals(listOf<OrderEvent>(OrderEvent.StoreResumed(automatic = false)), events)
    }

    /** 시간대를 고정해 날짜가 바뀌는 때를 정한다. [START]는 UTC 1970-01-02 03:46이다. */
    private fun viewModelInUtc(vararg orders: Order) = OrderViewModel(
        InMemoryOrderRepository(orders.toList()) { now },
        gateway,
        { now },
        zone = ZoneOffset.UTC,
    )

    private fun OrderViewModel.historyNos() = uiState.value.history.map { it.orderNo }.toSet()

    @Test
    fun startingTheStore_onTheSameDay_keepsTodaysHistory() = runTest {
        val vm = viewModelInUtc(order("A", OrderStatus.COMPLETED))
        vm.closeStore()
        now = START + 60 * 60_000L
        vm.onOpenStore()
        assertEquals(setOf("A"), vm.historyNos())
    }

    @Test
    fun startingTheStore_onANewDay_emptiesEarlierHistory_butNotUnfinishedOrders() = runTest {
        val repository = InMemoryOrderRepository(listOf(order("A", OrderStatus.COMPLETED))) { now }
        val vm = OrderViewModel(repository, gateway, { now }, zone = ZoneOffset.UTC)
        vm.closeStore()
        // 앱에서는 처리 중인 주문을 남긴 채 마감할 수 없지만, 다른 곳에서 마감했으면 남아 있을 수 있다.
        repository.add(order("B", OrderStatus.ACCEPTED))
        now = START + 24 * 60 * 60_000L
        assertEquals("영업을 시작하기 전에는 남아 있다", setOf("A"), vm.historyNos())

        vm.onOpenStore()
        assertEquals(emptySet<String>(), vm.historyNos())
        assertEquals(listOf("B"), vm.uiState.value.preparing.map { it.orderNo })

        // 전날 받은 주문도 오늘 끝나면 오늘 내역에 쌓인다.
        vm.onCooked("B")
        vm.onPickedUp("B")
        assertEquals(setOf("B"), vm.historyNos())
    }

    @Test
    fun resumingFromPause_onANewDay_doesNotEmptyHistory() = runTest {
        val vm = viewModelInUtc(order("A", OrderStatus.COMPLETED))
        vm.onPauseClick()
        vm.onPauseConfirm(null, PauseReason.PREPARING)
        now = START + 24 * 60 * 60_000L
        vm.onOpenStore()
        assertEquals(setOf("A"), vm.historyNos())
    }

    @Test
    fun close_withoutPendingOrders_closesAfterOneConfirm() = runTest {
        val vm = viewModel(order("A", OrderStatus.COMPLETED))
        val events = collectEvents(vm)
        vm.onCloseClick()
        assertEquals(StoreStatus.Open, vm.uiState.value.storeStatus)
        vm.onCloseConfirm()
        assertEquals(StoreStatus.Closed, vm.uiState.value.storeStatus)

        vm.onOpenStore()
        assertEquals(listOf<OrderEvent>(OrderEvent.StoreStarted), events)
    }

    @Test
    fun close_isBlockedWhileAnyOrderIsPreparingOrReady() = runTest {
        for (status in listOf(OrderStatus.ACCEPTED, OrderStatus.READY)) {
            val vm = viewModel(order("p"), order("A", status, readyAt = START))

            vm.onCloseClick()

            assertEquals(StoreDialog.CloseBlocked(1), vm.uiState.value.storeDialog)
            vm.onCloseConfirm()
            vm.onCancelPendingAndClose()
            assertEquals(StoreStatus.Open, vm.uiState.value.storeStatus)
            assertEquals("마감하지 못하면 접수 대기를 취소하지 않는다", OrderStatus.REQUESTED, vm.status("p"))
            assertTrue(gateway.calls.isEmpty())
        }
    }

    @Test
    fun close_isPossibleOnceEverythingIsHandled() = runTest {
        val vm = viewModel(order("A", OrderStatus.ACCEPTED))
        vm.onCooked("A")
        vm.onCloseClick()
        assertEquals("되돌리기 시간 안의 픽업 대기도 남은 주문이다", StoreDialog.CloseBlocked(1), vm.uiState.value.storeDialog)
        vm.onStoreDialogDismiss()

        vm.onPickedUp("A")
        vm.onCloseClick()
        vm.onCloseConfirm()

        assertEquals(StoreStatus.Closed, vm.uiState.value.storeStatus)
    }

    @Test
    fun close_checksAgain_whenAnOrderWasAcceptedWhileADialogWasOpen() = runTest {
        val vm = viewModel(order("p"))
        vm.onCloseClick()
        vm.onAccept("p")
        vm.onCloseConfirm()
        assertEquals(StoreDialog.CloseBlocked(1), vm.uiState.value.storeDialog)

        val other = viewModel(order("p"), order("q"))
        other.onCloseClick()
        other.onCloseConfirm()
        other.onAccept("p")
        other.onCancelPendingAndClose()

        assertEquals(StoreDialog.CloseBlocked(1), other.uiState.value.storeDialog)
        assertEquals(OrderStatus.REQUESTED, other.status("q"))
        assertEquals(StoreStatus.Open, other.uiState.value.storeStatus)
    }

    private fun serverRefusesClose(count: Int) = ApiException.Rejected(
        409,
        "ST002",
        "처리 중인 주문이 있어요. 그래도 마감할까요?",
        JsonObject().apply { addProperty("activeOrderCount", count) },
        emptyList(),
    )

    @Test
    fun serverStore_refusingToClose_explainsWithoutAskingToForce() = runTest {
        val server = RecordingStore()
        val vm = serverViewModel(server)
        val events = collectEvents(vm)
        server.failure = serverRefusesClose(2)

        vm.onCloseClick()
        vm.onCloseConfirm()

        assertEquals(StoreStatus.Open, vm.uiState.value.storeStatus)
        assertEquals(StoreDialog.CloseBlocked(2), vm.uiState.value.storeDialog)
        assertTrue("서버의 '그래도 마감할까요?'를 보여주지 않는다", events.isEmpty())
        server.failure = null
        vm.retry(OrderViewModel.STORE_RETRY_KEY)
        assertEquals("다시 시도할 것이 없다", listOf(RemoteStoreStatus.CLOSED), server.changes)
    }

    @Test
    fun close_withPendingOrders_asksAgain_thenRefundsAllAndCloses() = runTest {
        val vm = viewModel(order("A", total = 1_000), order("B", total = 2_000))
        vm.onCloseClick()
        vm.onCloseConfirm()
        assertEquals(StoreDialog.CloseWithPending(2), vm.uiState.value.storeDialog)
        assertEquals(0, gateway.calls.size)

        vm.onCancelPendingAndClose()

        assertEquals(StoreStatus.Closed, vm.uiState.value.storeStatus)
        assertEquals(
            listOf(
                RecordingGateway.Call("A", "CLOSING_SOON", 1_000),
                RecordingGateway.Call("B", "CLOSING_SOON", 2_000),
            ),
            gateway.calls,
        )
        assertTrue(vm.uiState.value.history.all { it.rejectReason == RejectReason.CLOSING_SOON })
    }

    @Test
    fun close_isNotApplied_whenARefundFails() = runTest {
        gateway.result = Result.failure(RuntimeException("network"))
        val vm = viewModel(order("A"))
        vm.onCloseClick()
        vm.onCloseConfirm()
        vm.onCancelPendingAndClose()

        assertEquals(StoreStatus.Open, vm.uiState.value.storeStatus)
        assertEquals(OrderStatus.REQUESTED, vm.status("A"))
    }

    // ---- 서비스 점검 ----

    @Test
    fun maintenance_closesDialogs_andSendsNothing() = runTest {
        val vm = viewModel(order("A"))
        vm.onRejectClick("A")

        vm.onMaintenanceChange(true)
        assertNull(vm.uiState.value.dialog)
        vm.onAccept("A")
        now = START + AUTO_CANCEL_MILLIS
        vm.onTick()

        assertEquals(OrderStatus.REQUESTED, vm.status("A"))
        assertEquals(0, gateway.calls.size)

        vm.onMaintenanceChange(false)
        vm.onTick()
        assertEquals(OrderStatus.AUTO_CANCELED, vm.status("A"))
    }

    // ---- 불러오기 ----

    private class GatedRepository(
        delegate: InMemoryOrderRepository,
        private val gate: CompletableDeferred<Unit>,
    ) : OrderRepository by delegate {
        override suspend fun load() = gate.await()
    }

    private fun loadingViewModel(gate: CompletableDeferred<Unit>, vararg orders: Order) = OrderViewModel(
        GatedRepository(InMemoryOrderRepository(orders.toList()) { now }, gate),
        gateway,
        { now },
    )

    @Test
    fun reload_thatFinishesAtOnce_neverShowsLoading() = runTest {
        val vm = viewModel(order("A"))
        val events = collectEvents(vm)

        vm.reload()

        assertEquals(BoardLoad.DONE, vm.uiState.value.load)
        assertTrue(events.isEmpty())
    }

    @Test
    fun slowReload_showsSkeletonAfterOneSecond_andConnectionNoticeAfterTen() = runTest {
        val gate = CompletableDeferred<Unit>()
        val vm = loadingViewModel(gate)
        val events = collectEvents(vm)
        vm.reload()
        assertEquals(BoardLoad.WAITING, vm.uiState.value.load)

        advanceTimeBy(1_001)
        assertEquals(BoardLoad.SKELETON, vm.uiState.value.load)
        assertEquals(false, vm.uiState.value.offline)
        advanceTimeBy(9_000)
        assertEquals(BoardLoad.SLOW, vm.uiState.value.load)
        assertTrue(vm.uiState.value.offline)

        gate.complete(Unit)
        runCurrent()

        assertEquals(BoardLoad.DONE, vm.uiState.value.load)
        assertEquals(false, vm.uiState.value.offline)
        assertEquals(listOf<OrderEvent>(OrderEvent.Reconnected), events)
    }

    @Test
    fun whileLoading_ordersAreNotAutoCanceled() = runTest {
        val vm = loadingViewModel(CompletableDeferred(), order("A"))
        vm.reload()
        now = START + AUTO_CANCEL_MILLIS

        vm.onTick()

        assertEquals(0, gateway.calls.size)
    }

    // ---- 고객 취소 ----

    private fun viewModelWith(repository: InMemoryOrderRepository) = OrderViewModel(repository, gateway, { now })

    @Test
    fun customerCancel_keepsTheCardFiveSeconds_withoutRefundingFromTheStore() = runTest {
        val repository = InMemoryOrderRepository(listOf(order("A"), order("B"))) { now }
        val vm = viewModelWith(repository)
        val events = collectEvents(vm)

        repository.transition("A", OrderStatus.CUSTOMER_CANCELED)

        assertEquals(listOf("A", "B"), vm.uiState.value.pending.map { it.orderNo })
        assertEquals(OrderStatus.CUSTOMER_CANCELED, vm.uiState.value.pending.first().status)
        assertEquals(listOf<OrderEvent>(OrderEvent.CustomerCanceled(PICKUP_NO)), events)
        assertEquals(listOf("A"), vm.uiState.value.history.map { it.orderNo })

        advanceTimeBy(4_999)
        runCurrent()
        assertEquals(2, vm.uiState.value.pending.size)
        advanceTimeBy(1)
        runCurrent()

        assertEquals(listOf("B"), vm.uiState.value.pending.map { it.orderNo })
        assertEquals(0, gateway.calls.size)
    }

    @Test
    fun customerCancel_stopsTheNewOrderAlarm() = runTest {
        val repository = InMemoryOrderRepository { now }
        val vm = viewModelWith(repository)
        repository.add(order("A"))
        assertEquals(1, vm.uiState.value.newOrderCount)

        repository.transition("A", OrderStatus.CUSTOMER_CANCELED)

        assertEquals(0, vm.uiState.value.newOrderCount)
    }

    @Test
    fun customerCancelWhileRejecting_replacesTheDialog_andDoesNotRefund() = runTest {
        val repository = InMemoryOrderRepository(listOf(order("A"))) { now }
        val vm = viewModelWith(repository)
        val events = collectEvents(vm)
        vm.onRejectClick("A")

        repository.transition("A", OrderStatus.CUSTOMER_CANCELED)
        assertTrue(vm.uiState.value.dialog is OrderDialog.CustomerCanceled)
        assertTrue("창으로 알리므로 스낵바는 없다", events.isEmpty())
        vm.onRejectConfirm(RejectReason.OVERLOAD)
        vm.onDialogDismiss()

        assertNull(vm.uiState.value.dialog)
        assertTrue(vm.uiState.value.pending.isEmpty())
        assertEquals(0, gateway.calls.size)
    }

    @Test
    fun acceptingAnAlreadyCanceledOrder_explainsInsteadOfAccepting() = runTest {
        val vm = viewModel(order("A", OrderStatus.CUSTOMER_CANCELED))

        vm.onAccept("A")

        assertTrue(vm.uiState.value.dialog is OrderDialog.CustomerCanceled)
        assertEquals(OrderStatus.CUSTOMER_CANCELED, vm.status("A"))
    }

    // ---- 인터넷 끊김 ----

    @Test
    fun offline_blocksEveryOrderAction_withoutSendingLater() = runTest {
        val vm = viewModel(order("A"), order("B", OrderStatus.ACCEPTED))
        val events = collectEvents(vm)

        vm.onConnectionChange(false)
        vm.onAccept("A")
        vm.onRejectClick("A")
        vm.onCooked("B")
        vm.onCloseClick()

        assertTrue(vm.uiState.value.offline)
        assertNull(vm.uiState.value.dialog)
        assertNull(vm.uiState.value.storeDialog)
        assertEquals(List(4) { OrderEvent.BlockedOffline(forOrders = true) }, events)

        vm.onConnectionChange(true)

        assertEquals(listOf<OrderEvent>(OrderEvent.Reconnected), events.drop(4))
        assertEquals(OrderStatus.REQUESTED, vm.status("A"))
        assertEquals(OrderStatus.ACCEPTED, vm.status("B"))
    }

    @Test
    fun offline_closesAnOpenRejectDialog_withoutRefunding() = runTest {
        val vm = viewModel(order("A"))
        vm.onRejectClick("A")

        vm.onConnectionChange(false)
        vm.onRejectConfirm(RejectReason.OVERLOAD)

        assertNull(vm.uiState.value.dialog)
        assertEquals(0, gateway.calls.size)
        assertEquals(OrderStatus.REQUESTED, vm.status("A"))
    }

    @Test
    fun offline_cancelsCookedThatWasStillUndoable() = runTest {
        val vm = viewModel(order("A", OrderStatus.ACCEPTED))
        vm.onCooked("A")

        vm.onConnectionChange(false)
        advanceTimeBy(60_000)
        runCurrent()

        assertNull(vm.uiState.value.undo)
        assertEquals(OrderStatus.ACCEPTED, vm.status("A"))
    }

    @Test
    fun offline_waitsToAutoCancel_untilReconnected() = runTest {
        val vm = viewModel(order("A"))
        vm.onConnectionChange(false)
        now = START + AUTO_CANCEL_MILLIS

        vm.onTick()
        assertEquals(0, gateway.calls.size)
        assertEquals(OrderStatus.REQUESTED, vm.status("A"))

        vm.onConnectionChange(true)
        vm.onTick()
        assertEquals(OrderStatus.AUTO_CANCELED, vm.status("A"))
    }

    // ---- 정렬 · 테스트 주문 ----

    @Test
    fun columns_areOldestFirst_andHistoryNewestFirst() = runTest {
        val vm = viewModel(
            order("N", createdAt = START + 3),
            order("O", createdAt = START + 1),
            order("M", createdAt = START + 2),
            order("H1", OrderStatus.COMPLETED, createdAt = START - 10),
            order("H2", OrderStatus.COMPLETED, createdAt = START - 5),
        )
        assertEquals(listOf("O", "M", "N"), vm.uiState.value.pending.map { it.orderNo })
        assertEquals(listOf("H2", "H1"), vm.uiState.value.history.map { it.orderNo })

        vm.onAccept("N")
        vm.onAccept("O")
        assertEquals(listOf("O", "N"), vm.uiState.value.preparing.map { it.orderNo })
    }

    @Test
    fun addTestOrder_addsRequestedOrders_withUniqueNumbers() = runTest {
        val vm = viewModel()
        vm.addTestOrder()
        vm.addTestOrder()

        val pending = vm.uiState.value.pending
        assertEquals(2, pending.size)
        assertEquals(2, pending.map { it.orderNo }.toSet().size)
        assertEquals(2, pending.map { it.pickupNo }.toSet().size)
    }
}
