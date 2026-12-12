package com.ormo.manager.data

import com.ormo.manager.domain.OrderStatus
import com.ormo.manager.domain.PickupMethod
import com.ormo.manager.domain.RefundReason
import com.ormo.manager.domain.RejectReason
import com.ormo.manager.domain.formatCountdown
import com.ormo.manager.network.ApiClient
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.OffsetDateTime
import java.util.concurrent.TimeUnit

/** 응답 모양은 백엔드 코드를 따른 시험용 값이다. */
class ServerOrderRepositoryTest {

    private val server = MockWebServer()
    private var storeId: Long? = 3L

    /** 태블릿 시계가 서버보다 2분 빠르다. */
    private var now = millis("2026-11-29T12:02:00+09:00")
    private lateinit var repository: ServerOrderRepository

    @Before
    fun setUp() {
        server.start()
        repository = ServerOrderRepository(ApiClient(server.url("/")), storeId = { storeId }, clock = { now })
        runBlocking { repository.load() }
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun millis(text: String) = OffsetDateTime.parse(text).toInstant().toEpochMilli()

    private fun respond(data: String, status: Int = 200, code: String = "SUCCESS") {
        server.enqueue(MockResponse().setResponseCode(status).setBody("""{"code":"$code","data":$data}"""))
    }

    private fun item(id: Int, status: String, pickupNo: Int = id) =
        """{"orderId":$id,"orderCode":"C-$id","pickupNo":$pickupNo,"status":"$status",
           "placedAt":"2026-11-29T11:55:00+09:00","elapsedSeconds":300,
           "items":[{"menuName":"아메리카노","options":["ICE","샷 추가"],"quantity":2}],"requestMemo":null}"""

    private fun board(vararg items: String) =
        boardAt("2026-11-29T12:00:00+09:00", *items)

    private fun boardAt(serverTime: String, vararg items: String) =
        respond("""{"serverTime":"$serverTime","orders":[${items.joinToString(",")}]}""")

    private fun history(vararg items: String) =
        respond("""{"businessDate":"2026-11-29","summary":{},"orders":[${items.joinToString(",")}]}""")

    private fun refresh() = runBlocking { repository.refresh() }

    private fun statusOf(no: String) = repository.get(no)?.status

    @Test
    fun board_isMappedAndUnknownValuesStayEmpty() {
        board(item(1, "REQUESTED"), item(2, "ACCEPTED"), item(3, "MAKING"), item(4, "READY"), item(5, "SOMETHING"))

        assertTrue(refresh())

        assertEquals("/api/v1/staff/stores/3/orders/active", server.takeRequest().path)
        assertEquals(
            listOf(OrderStatus.REQUESTED, OrderStatus.ACCEPTED, OrderStatus.ACCEPTED, OrderStatus.READY),
            repository.orders.value.map { it.status },
        )
        val order = repository.get("1")!!
        assertEquals(1, order.pickupNo)
        assertNull(order.pickupMethod)
        assertEquals("", order.customerNickname)
        assertNull(order.acceptedAt)
        assertNull(order.readyAt)
        assertEquals(listOf("ICE", "샷 추가"), order.lines.single().options)
        assertEquals(2, order.lines.single().qty)
        // 서버 기준 5분 전에 접수 = 태블릿 시계로도 5분 전
        assertEquals(now - 5 * 60_000L, order.createdAt)
        assertNull("접수 시각으로 서버의 기한을 만들지 않는다", order.requestDeadlineAt)
    }

    @Test
    fun createdAt_doesNotMoveOnLaterRefreshes() {
        board(item(1, "REQUESTED"))
        refresh()
        val first = repository.get("1")!!.createdAt
        now += 3_500
        board(item(1, "REQUESTED"))

        refresh()

        assertEquals(first, repository.get("1")!!.createdAt)
    }

    @Test
    fun reconnect_appliesAuthoritativeDeadlineWithoutThreeMinuteCap() {
        board("""{"orderId":1,"status":"REQUESTED"}""", """{"orderId":2,"status":"READY"}""")
        assertTrue(refresh())
        assertNull(repository.get("1")!!.requestDeadlineAt)
        assertNull(repository.get("2")!!.readyAt)
        respond("null", status = 500, code = "C006")
        assertFalse(refresh())

        now = millis("2026-11-29T12:14:00+09:00")
        boardAt(
            "2026-11-29T12:10:00+09:00",
            """{"orderId":1,"status":"REQUESTED","placedAt":"2026-11-29T12:07:00+09:00",
               "requestDeadlineAt":"2026-11-29T12:17:00+09:00"}""",
            """{"orderId":2,"status":"READY","placedAt":"2026-11-29T11:46:00+09:00",
               "readyAt":"2026-11-29T11:50:00+09:00","cleanupAvailableAt":"2026-11-29T12:05:00+09:00"}""",
        )
        assertTrue(refresh())
        assertEquals(now - 180_000L, repository.get("1")!!.createdAt)
        val requested = repository.get("1")!!
        val sevenMinutes = 7 * 60_000L
        assertEquals(now + sevenMinutes, requested.requestDeadlineAt)
        assertEquals(sevenMinutes, requested.requestRemainingMillis(now))
        assertEquals("7:00", formatCountdown(requested.requestRemainingMillis(now)!!))
        assertEquals(now - 1_200_000L, repository.get("2")!!.readyAt)
        assertEquals(now - 300_000L, repository.get("2")!!.cleanupAvailableAt)
    }

    @Test
    fun partialBoard_keepsServerDeadlineWhenClockOffsetChangesAndRejectsOlderSnapshot() {
        boardAt(
            "2026-11-29T12:00:00+09:00",
            """{"orderId":1,"status":"REQUESTED","requestDeadlineAt":"2026-11-29T12:09:00+09:00"}""",
        )
        assertTrue(refresh())
        assertEquals(millis("2026-11-29T12:11:00+09:00"), repository.get("1")!!.requestDeadlineAt)

        now = millis("2026-11-29T12:04:00+09:00")
        boardAt(
            "2026-11-29T12:01:00+09:00",
            """{"orderId":1,"status":"REQUESTED","placedAt":"2026-11-29T11:59:00+09:00"}""",
        )
        assertTrue(refresh())
        val deadline = millis("2026-11-29T12:12:00+09:00")
        assertEquals(deadline, repository.get("1")!!.requestDeadlineAt)

        boardAt(
            "2026-11-29T12:00:30+09:00",
            """{"orderId":1,"status":"REQUESTED","requestDeadlineAt":"2026-11-29T12:05:00+09:00"}""",
        )
        assertFalse(refresh())
        assertEquals(deadline, repository.get("1")!!.requestDeadlineAt)
    }

    @Test
    fun goneOrders_areSettledFromThatDaysHistory() {
        board(item(1, "REQUESTED"), item(2, "READY"), item(3, "REQUESTED"), item(4, "REQUESTED"))
        refresh()
        server.takeRequest()
        board()
        history(
            """{"orderId":1,"status":"CANCELED","totalAmount":9000}""",
            """{"orderId":2,"status":"COMPLETED","totalAmount":4500,"completedAt":"2026-11-29T11:59:00+09:00"}""",
            """{"orderId":3,"status":"REQUESTED","totalAmount":1000}""",
        )

        assertTrue(refresh())

        server.takeRequest()
        assertEquals("/api/v1/staff/stores/3/orders?date=2026-11-29", server.takeRequest().path)
        assertEquals(OrderStatus.CUSTOMER_CANCELED, statusOf("1"))
        assertEquals(9000, repository.get("1")!!.totalPrice)
        assertNull(repository.get("1")!!.requestDeadlineAt)
        assertTrue("내역만으로는 환불이 끝났는지 모른다", repository.get("1")!!.refundPending)
        assertFalse(repository.get("2")!!.refundPending)
        assertEquals(OrderStatus.COMPLETED, statusOf("2"))
        assertEquals(millis("2026-11-29T12:01:00+09:00"), repository.get("2")!!.closedAt)
        assertEquals("두 목록 사이에 바뀌는 중이면 그대로", OrderStatus.REQUESTED, statusOf("3"))
        assertNull("내역에도 없으면 뺀다", repository.get("4"))
    }

    @Test
    fun goneOrder_staysUntilHistoryCanBeRead() {
        board(item(1, "REQUESTED"))
        refresh()
        board()
        respond("null", status = 500, code = "C006")

        assertTrue(refresh())
        assertEquals(OrderStatus.REQUESTED, statusOf("1"))

        board()
        history("""{"orderId":1,"status":"CANCELED","totalAmount":9000}""")
        refresh()
        assertEquals(OrderStatus.CUSTOMER_CANCELED, statusOf("1"))

        // 끝난 주문은 남고, 다시 묻지 않는다.
        val before = server.requestCount
        board()
        refresh()
        assertEquals(before + 1, server.requestCount)
        assertEquals(OrderStatus.CUSTOMER_CANCELED, statusOf("1"))
    }

    @Test
    fun failure_keepsTheOrders() {
        board(item(1, "REQUESTED"))
        refresh()
        respond("null", status = 500, code = "C006")

        assertFalse(refresh())

        assertEquals(OrderStatus.REQUESTED, statusOf("1"))
    }

    @Test
    fun anotherStore_startsEmpty_andSignedOutSendsNothing() = runBlocking {
        board(item(1, "REQUESTED"))
        refresh()
        repository.load()
        assertEquals("같은 매장이면 그대로 둔다", 1, repository.orders.value.size)

        storeId = null
        val before = server.requestCount
        assertFalse(repository.refresh())
        assertEquals(before, server.requestCount)

        storeId = 4L
        repository.load()
        assertTrue(repository.orders.value.isEmpty())
    }

    // ---- 처리 ----

    private fun done(data: String = "{}") = respond(data)

    private fun invalid(current: String) =
        server.enqueue(
            MockResponse().setResponseCode(409)
                .setBody("""{"code":"OD006","message":"m","data":{"currentStatus":"$current"}}"""),
        )

    private fun send(no: String, action: OrderAction) = runBlocking { repository.send(no, action) }

    /** 목록을 받은 뒤의 요청 경로만 돌려준다. */
    private fun sentPaths(): List<String> {
        server.takeRequest()
        return List(server.requestCount - 1) { server.takeRequest().path!!.removePrefix("/api/v1/staff/orders/") }
    }

    @Test
    fun accept_alsoStartsMaking_andKeepsTheTimes() {
        board(item(1, "REQUESTED"))
        refresh()
        done("""{"orderId":1,"status":"ACCEPTED","acceptedAt":"2026-11-29T11:59:00+09:00"}""")
        done("""{"orderId":1,"status":"MAKING","makingAt":"2026-11-29T11:59:01+09:00"}""")

        assertEquals(ActionResult.Done, send("1", OrderAction.Accept))

        assertEquals(listOf("1/accept", "1/start"), sentPaths())
        assertEquals(OrderStatus.ACCEPTED, statusOf("1"))
        assertEquals(millis("2026-11-29T12:01:00+09:00"), repository.get("1")!!.acceptedAt)

        board(item(1, "MAKING"))
        refresh()
        assertEquals("목록에 없는 시각은 지킨다", millis("2026-11-29T12:01:00+09:00"), repository.get("1")!!.acceptedAt)
    }

    @Test
    fun accept_succeedsEvenIfStartFails_andWhenAlreadyMaking() {
        board(item(1, "REQUESTED"), item(2, "REQUESTED"))
        refresh()
        done()
        respond("null", status = 500, code = "C006")
        assertEquals(ActionResult.Done, send("1", OrderAction.Accept))
        invalid("MAKING")
        assertEquals(ActionResult.Done, send("2", OrderAction.Accept))

        assertEquals(OrderStatus.ACCEPTED, statusOf("1"))
        assertEquals(OrderStatus.ACCEPTED, statusOf("2"))
    }

    @Test
    fun ready_startsFirstWhenTheOrderWasOnlyAccepted() {
        board(item(1, "ACCEPTED"))
        refresh()
        invalid("ACCEPTED")
        done()
        done("""{"readyAt":"2026-11-29T12:00:00+09:00"}""")

        assertEquals(ActionResult.Done, send("1", OrderAction.Ready))

        assertEquals(listOf("1/ready", "1/start", "1/ready"), sentPaths())
        assertEquals(OrderStatus.READY, statusOf("1"))
        assertEquals(now, repository.get("1")!!.readyAt)
    }

    @Test
    fun complete_closesTheOrder() {
        board(item(1, "READY"))
        refresh()
        done("""{"completedAt":"2026-11-29T12:00:00+09:00"}""")

        assertEquals(ActionResult.Done, send("1", OrderAction.Complete))

        assertEquals(OrderStatus.COMPLETED, statusOf("1"))
        assertEquals(OrderStatus.COMPLETED, repository.get("1")!!.closedAs)
        assertEquals(now, repository.get("1")!!.closedAt)
    }

    @Test
    fun customerCancel_isReportedAndApplied() {
        board(item(1, "REQUESTED"))
        refresh()
        invalid("CANCELED")

        assertEquals(ActionResult.CanceledByCustomer, send("1", OrderAction.Accept))

        assertEquals(OrderStatus.CUSTOMER_CANCELED, statusOf("1"))
        assertEquals(listOf("1/accept"), sentPaths())
    }

    @Test
    fun serverTerminalConflicts_applyTheActualState() {
        board(item(1, "REQUESTED"), item(2, "REQUESTED"))
        refresh()
        invalid("REJECTED")
        invalid("AUTO_CANCELED")

        assertEquals(ActionResult.RejectedByStore, send("1", OrderAction.Accept))
        assertEquals(ActionResult.AutoCanceled, send("2", OrderAction.Reject(RejectReason.OVERLOAD)))
        assertEquals(OrderStatus.REJECTED, statusOf("1"))
        assertEquals(OrderStatus.AUTO_CANCELED, statusOf("2"))
        assertEquals(listOf("1/accept", "2/reject"), sentPaths())
    }

    @Test
    fun expiredRequestConflict_keepsRequestedUntilServerCancels() {
        board("""{"orderId":1,"status":"REQUESTED","placedAt":"2026-11-29T11:58:00+09:00"}""")
        refresh()
        server.enqueue(MockResponse().setResponseCode(409).setBody(
            """{"code":"OD006","data":{"currentStatus":"REQUESTED","requestDeadlineAt":"2026-11-29T12:01:00+09:00"}}""",
        ))

        assertEquals(ActionResult.RequestExpired, send("1", OrderAction.Accept))
        assertEquals(OrderStatus.REQUESTED, statusOf("1"))
        val deadline = millis("2026-11-29T12:03:00+09:00")
        assertEquals(deadline, repository.get("1")!!.requestDeadlineAt)
        assertEquals(0L, repository.get("1")!!.requestRemainingMillis(now))

        board(item(1, "REQUESTED"))
        assertTrue(refresh())
        assertEquals(deadline, repository.get("1")!!.requestDeadlineAt)
        assertEquals(0L, repository.get("1")!!.requestRemainingMillis(now))
    }

    @Test
    fun failures_keepTheStatus_andOnlyBusyOrConflictShowTheServerText() {
        board(item(1, "REQUESTED"))
        refresh()

        respond("null", status = 500, code = "C006")
        assertEquals(ActionResult.Failed(null), send("1", OrderAction.Accept))
        invalid("ACCEPTED")
        assertEquals(ActionResult.Failed(null), send("1", OrderAction.Accept))
        for (code in listOf("C005" to 429, "C007" to 409)) {
            server.enqueue(
                MockResponse().setResponseCode(code.second)
                    .setBody("""{"code":"${code.first}","message":"잠시 후 다시"}"""),
            )
            assertEquals(ActionResult.Failed("잠시 후 다시"), send("1", OrderAction.Accept))
        }
        assertEquals(OrderStatus.REQUESTED, statusOf("1"))
    }

    private fun rejected(refundStatus: String, status: Int = 200) = respond(
        """{"orderId":1,"status":"REJECTED","rejectedAt":"2026-11-29T11:59:00+09:00",
           "refundStatus":"$refundStatus","refundAmount":9000}""",
        status = status,
    )

    @Test
    fun reject_sendsTheServerReasonCodes() {
        val expected = listOf(
            RejectReason.OUT_OF_STOCK to """{"reasonCode":"SOLD_OUT"}""",
            RejectReason.OVERLOAD to """{"reasonCode":"STORE_BUSY"}""",
            RejectReason.CLOSING_SOON to """{"reasonCode":"STORE_CLOSING"}""",
            RejectReason.STORE_ISSUE to """{"reasonCode":"OTHER","reasonDetail":"가게 사정"}""",
        )
        board(item(1, "REQUESTED"))
        refresh()
        server.takeRequest()

        expected.forEach { (reason, body) ->
            rejected("SUCCEEDED")
            send("1", OrderAction.Reject(reason))
            val request = server.takeRequest()
            assertEquals("/api/v1/staff/orders/1/reject", request.path)
            assertEquals(body, request.body.readUtf8())
        }
    }

    @Test
    fun reject_keepsAmountReasonAndWhetherTheRefundFinished() {
        for ((refund, status, pending) in listOf(
            Triple("SUCCEEDED", 200, false),
            Triple("REQUESTED", 202, true),
            Triple("FAILED", 200, true),
        )) {
            storeId = storeId!! + 1
            runBlocking { repository.load() }
            board(item(1, "REQUESTED"))
            refresh()
            rejected(refund, status)

            assertEquals(ActionResult.Done, send("1", OrderAction.Reject(RejectReason.OVERLOAD)))

            val order = repository.get("1")!!
            assertEquals(OrderStatus.REJECTED, order.status)
            assertEquals(RejectReason.OVERLOAD, order.rejectReason)
            assertEquals(9000, order.totalPrice)
            assertEquals(millis("2026-11-29T12:01:00+09:00"), order.closedAt)
            assertEquals(refund, pending, order.refundPending)
        }
    }

    @Test
    fun amount_isReadFromThatDaysHistory_andStays() = runBlocking {
        board(item(1, "REQUESTED"))
        repository.refresh()
        server.takeRequest()
        respond("null", status = 500, code = "C006")
        repository.loadAmount("1")
        assertEquals(0, repository.get("1")!!.totalPrice)
        server.takeRequest()

        history("""{"orderId":1,"status":"REQUESTED","totalAmount":9000}""")
        repository.loadAmount("1")

        assertEquals("/api/v1/staff/stores/3/orders?date=2026-11-29", server.takeRequest().path)
        assertEquals(9000, repository.get("1")!!.totalPrice)
        board(item(1, "REQUESTED"))
        repository.refresh()
        assertEquals(9000, repository.get("1")!!.totalPrice)
    }

    @Test
    fun listAskedBeforeAnAction_isDropped() = runBlocking {
        board(item(1, "REQUESTED"))
        repository.refresh()
        // 처리 전에 물어본 목록이 처리 뒤에 도착한다.
        server.enqueue(
            MockResponse()
                .setBody(
                    """{"code":"SUCCESS","data":{"serverTime":"2026-11-29T12:00:00+09:00",
                       "orders":[${item(1, "REQUESTED")}]}}""",
                )
                .setBodyDelay(400, TimeUnit.MILLISECONDS),
        )
        done()
        done()
        val late = async { repository.refresh() }
        delay(100)

        repository.send("1", OrderAction.Accept)

        assertTrue(late.await())
        assertEquals(OrderStatus.ACCEPTED, statusOf("1"))
    }

    // ---- 새 서버의 항목과 오늘 내역 ----

    @Test
    fun board_readsTheNewFields() {
        board(
            """{"orderId":1,"pickupNo":7,"status":"READY","placedAt":"2026-11-29T11:50:00+09:00",
               "items":[{"menuName":"아메리카노","options":[],"quantity":1}],"customerName":"민준",
               "fulfillmentType":"TAKEOUT","acceptedAt":"2026-11-29T11:51:00+09:00",
               "readyAt":"2026-11-29T11:55:00+09:00","totalAmount":4500}""",
        )

        refresh()

        val order = repository.get("1")!!
        assertEquals("민준", order.customerNickname)
        assertEquals(PickupMethod.TAKEOUT, order.pickupMethod)
        assertEquals(millis("2026-11-29T11:53:00+09:00"), order.acceptedAt)
        assertEquals(millis("2026-11-29T11:57:00+09:00"), order.readyAt)
        assertEquals(4500, order.totalPrice)
    }

    private fun ended(id: Int, status: String, extra: String = "") =
        """{"orderId":$id,"pickupNo":$id,"status":"$status","totalAmount":9000,
           "placedAt":"2026-11-29T11:00:00+09:00","processedAt":"2026-11-29T11:30:00+09:00",
           "customerName":"하린","fulfillmentType":"DINE_IN",
           "items":[{"menuName":"카페라떼","options":["ICE"],"unitPrice":4500,"quantity":2,"lineAmount":9000}]$extra}"""

    private fun refreshHistory() = runBlocking { repository.refreshHistory() }

    @Test
    fun history_addsTodaysEndedOrders() {
        // 앱처럼 보드를 먼저 받아 서버와의 시각 차이를 안다.
        board()
        refresh()
        server.takeRequest()
        history(
            ended(1, "COMPLETED", ""","completedAt":"2026-11-29T11:30:00+09:00""""),
            ended(2, "CANCELED"),
            ended(3, "REJECTED", ""","rejectReason":"INGREDIENT_SHORTAGE""""),
            ended(4, "AUTO_CANCELED"),
            ended(5, "UNCLAIMED"),
            ended(6, "REFUNDED", ""","refundedAt":"2026-11-29T11:40:00+09:00""""),
            ended(7, "PARTIALLY_REFUNDED"),
            ended(8, "MAKING"),
            ended(9, "EXPIRED"),
        )

        assertTrue(refreshHistory())

        assertEquals("/api/v1/staff/stores/3/orders?date=2026-11-29", server.takeRequest().path)
        assertEquals(
            listOf(
                OrderStatus.COMPLETED,
                OrderStatus.CUSTOMER_CANCELED,
                OrderStatus.REJECTED,
                OrderStatus.AUTO_CANCELED,
                OrderStatus.NO_SHOW,
                OrderStatus.REFUNDED,
                OrderStatus.COMPLETED,
            ),
            (1..7).map { statusOf("$it") },
        )
        assertNull(repository.get("8"))
        assertNull(repository.get("9"))
        val rejected = repository.get("3")!!
        assertEquals(RejectReason.OUT_OF_STOCK, rejected.rejectReason)
        assertEquals("하린", rejected.customerNickname)
        assertEquals(PickupMethod.DINE_IN, rejected.pickupMethod)
        assertEquals(4500, rejected.lines.single().price)
        assertEquals(millis("2026-11-29T11:32:00+09:00"), rejected.closedAt)
        assertEquals(
            listOf(false, true, true, true, false),
            (1..5).map { repository.get("$it")!!.refundPending },
        )
        assertEquals(millis("2026-11-29T11:42:00+09:00"), repository.get("6")!!.refundedAt)
    }

    @Test
    fun loadDay_asksForThatDate_andReturnsItsEndedOrders() {
        board()
        refresh()
        server.takeRequest()
        history(
            ended(1, "COMPLETED"),
            ended(2, "REJECTED"),
            ended(3, "MAKING"),
        )

        val nos = runBlocking { repository.loadDay(java.time.LocalDate.of(2026, 11, 24)) }

        assertEquals("/api/v1/staff/stores/3/orders?date=2026-11-24", server.takeRequest().path)
        assertEquals(setOf("1", "2"), nos!!.toSet())
        assertEquals(OrderStatus.REJECTED, statusOf("2"))
        assertNull("진행 중인 주문은 주문 내역에 넣지 않는다", repository.get("3"))
    }

    @Test
    fun loadDay_failure_isNull_andKeepsWhatWeHave() {
        history(ended(1, "COMPLETED"))
        refreshHistory()
        respond("null", status = 500, code = "C006")

        val nos = runBlocking { repository.loadDay(java.time.LocalDate.of(2026, 11, 24)) }

        assertNull(nos)
        assertEquals(OrderStatus.COMPLETED, statusOf("1"))
    }

    @Test
    fun history_fromAnOldServer_addsNothingNew_andLeavesTheBoardAlone() {
        board(item(1, "REQUESTED"))
        refresh()
        history(
            """{"orderId":1,"status":"CANCELED","totalAmount":9000}""",
            """{"orderId":2,"status":"COMPLETED","totalAmount":4500}""",
        )

        assertTrue(refreshHistory())

        assertEquals("보드의 주문은 refresh가 다룬다", OrderStatus.REQUESTED, statusOf("1"))
        assertNull(repository.get("2"))
    }

    @Test
    fun history_failure_keepsWhatWeHave() {
        history(ended(1, "COMPLETED"))
        refreshHistory()
        respond("null", status = 500, code = "C006")

        assertFalse(refreshHistory())

        assertEquals(OrderStatus.COMPLETED, statusOf("1"))
    }

    @Test
    fun detail_confirmsTheRefund_andItStaysConfirmed() = runBlocking {
        history(ended(1, "REJECTED"))
        repository.refreshHistory()
        server.takeRequest()
        respond("""{"refundStatus":"SUCCEEDED"}""")

        repository.loadDetail("1")

        assertEquals("/api/v1/staff/orders/1", server.takeRequest().path)
        assertFalse(repository.get("1")!!.refundPending)
        history(ended(1, "REJECTED"))
        repository.refreshHistory()
        assertFalse(repository.get("1")!!.refundPending)

        respond("null", status = 404, code = "OD005")
        repository.loadDetail("1")
        assertFalse(repository.get("1")!!.refundPending)
    }

    @Test
    fun autoCanceledOnTheServer_isReported() {
        board(item(1, "REQUESTED"))
        refresh()
        invalid("AUTO_CANCELED")

        assertEquals(ActionResult.AutoCanceled, send("1", OrderAction.Accept))

        assertEquals(OrderStatus.AUTO_CANCELED, statusOf("1"))
        assertTrue(repository.get("1")!!.refundPending)
    }

    // ---- 미수령 정리 · 환불 ----

    @Test
    fun cleanup_marksUnclaimed() {
        board(item(1, "READY"))
        refresh()
        done("""{"orderId":1,"status":"UNCLAIMED","unclaimedAt":"2026-11-29T11:59:00+09:00"}""")

        assertEquals(ActionResult.Done, send("1", OrderAction.Cleanup))

        assertEquals(listOf("1/cleanup"), sentPaths())
        assertEquals(OrderStatus.NO_SHOW, statusOf("1"))
        assertEquals(millis("2026-11-29T12:01:00+09:00"), repository.get("1")!!.closedAt)
    }

    private fun summary(
        canRefund: Boolean = false,
        remaining: Int = 9000,
        refunded: Int = 0,
        pending: Int = 0,
        failed: Boolean = false,
        until: String = "2026-12-02T11:00:00+09:00",
    ) = """{"orderId":1,"canRefund":$canRefund,"totalAmount":9000,"remainingAmount":$remaining,
           "refundedAmount":$refunded,"pendingAmount":$pending,"hasFailedRefund":$failed,"refundableUntil":"$until"}"""

    /** 오늘 내역에 픽업 완료 주문 "1"이 있는 상태 */
    private fun completedOrder() {
        history(ended(1, "COMPLETED"))
        refreshHistory()
        server.takeRequest()
    }

    private fun check() = runBlocking { repository.checkRefund("1") }

    @Test
    fun refundCheck_saysHowMuchOrWhyNot() {
        completedOrder()
        respond(summary(canRefund = true, remaining = 4000, refunded = 5000))
        assertEquals(RefundCheck.Allowed(4000), check())
        assertEquals("/api/v1/staff/orders/1/refund", server.takeRequest().path)

        respond(summary(failed = true))
        assertEquals(RefundCheck.Blocked(RefundBlock.NEEDS_ATTENTION), check())
        respond(summary(until = "2026-11-29T11:00:00+09:00"))
        assertEquals(RefundCheck.Blocked(RefundBlock.EXPIRED), check())
        respond(summary())
        assertEquals(RefundCheck.Blocked(RefundBlock.UNAVAILABLE), check())
        assertEquals(OrderStatus.COMPLETED, statusOf("1"))
        respond("null", status = 404, code = "C004")
        assertEquals(RefundCheck.Failed(null), check())

        respond(summary(pending = 9000, remaining = 0))
        assertEquals(RefundCheck.Blocked(RefundBlock.PROCESSING), check())
        assertEquals(OrderStatus.REFUNDED, statusOf("1"))
        assertTrue(repository.get("1")!!.refundPending)
        respond(summary(refunded = 9000, remaining = 0))
        assertEquals(RefundCheck.Blocked(RefundBlock.ALREADY_REFUNDED), check())
        assertFalse(repository.get("1")!!.refundPending)
    }

    private val request = RefundRequest(9000, RefundReason.HYGIENE, "  죄송합니다  ", "key-1")

    private fun refund(request: RefundRequest = this.request) = runBlocking { repository.refund("1", request) }

    private fun refundAnswer(status: String, http: Int = 200, remaining: Int = 0, pending: Int = 0) = respond(
        """{"orderId":1,"refundStatus":"$status","amount":9000,
           "summary":${summary(remaining = remaining, pending = pending)}}""",
        status = http,
    )

    @Test
    fun refund_sendsKeyReasonAndMemo() {
        completedOrder()
        refundAnswer("SUCCEEDED")
        refund()
        val sent = server.takeRequest()
        assertEquals("/api/v1/staff/orders/1/refund", sent.path)
        assertEquals("key-1", sent.getHeader("Idempotency-Key"))
        assertEquals(
            """{"amount":9000,"reason":"위생 문제가 있어요","customerMemo":"죄송합니다"}""",
            sent.body.readUtf8(),
        )

        refundAnswer("SUCCEEDED")
        refund(RefundRequest(100, RefundReason.OTHER, "컵이 깨졌어요", "key-2"))
        assertEquals(
            """{"amount":100,"reason":"컵이 깨졌어요","customerMemo":"컵이 깨졌어요"}""",
            server.takeRequest().body.readUtf8(),
        )
        refundAnswer("SUCCEEDED")
        refund(RefundRequest(100, RefundReason.WRONG_DRINK, "", "key-3"))
        assertEquals("""{"amount":100,"reason":"음료가 잘못 나왔어요"}""", server.takeRequest().body.readUtf8())
    }

    @Test
    fun refund_requested_isShownAsProcessing_evenWhenHistoryStillSaysCompleted() {
        completedOrder()
        refundAnswer("REQUESTED", http = 202, pending = 9000)

        assertEquals(RefundResult.Processing, refund())

        assertEquals(OrderStatus.REFUNDED, statusOf("1"))
        assertTrue(repository.get("1")!!.refundPending)
        history(ended(1, "COMPLETED"))
        refreshHistory()
        assertEquals(OrderStatus.REFUNDED, statusOf("1"))
        history(ended(1, "REFUNDED"))
        refreshHistory()
        assertFalse(repository.get("1")!!.refundPending)
    }

    @Test
    fun refund_thatLaterFails_goesBackWhenChecked() = runBlocking {
        completedOrder()
        refundAnswer("REQUESTED", http = 202, pending = 9000)
        repository.refund("1", request)
        respond("""{"refundStatus":"FAILED"}""")

        repository.loadDetail("1")

        assertEquals(OrderStatus.COMPLETED, statusOf("1"))
        assertFalse(repository.get("1")!!.refundPending)
        assertNull(repository.get("1")!!.refundedAt)
    }

    @Test
    fun refund_succeededOrFailed() {
        completedOrder()
        refundAnswer("FAILED")
        assertEquals(RefundResult.NeedsAttention, refund())
        assertEquals(OrderStatus.COMPLETED, statusOf("1"))

        refundAnswer("SUCCEEDED", remaining = 100)
        assertEquals(RefundResult.Succeeded, refund())
        assertEquals("남은 금액이 있으면 환불로 바꾸지 않는다", OrderStatus.COMPLETED, statusOf("1"))

        refundAnswer("SUCCEEDED")
        assertEquals(RefundResult.Succeeded, refund())
        assertEquals(OrderStatus.REFUNDED, statusOf("1"))
        assertFalse(repository.get("1")!!.refundPending)
    }

    @Test
    fun refund_ruleRejectionsAreNotRetried() {
        completedOrder()
        server.enqueue(
            MockResponse().setResponseCode(409).setBody("""{"code":"PY015","message":"기간이 지났어요."}"""),
        )
        assertEquals(RefundResult.Failed("기간이 지났어요.", retryable = false), refund())
        respond("null", status = 500, code = "C006")
        assertEquals(RefundResult.Failed(null, retryable = true), refund())
        assertEquals(OrderStatus.COMPLETED, statusOf("1"))
    }

    @Test
    fun orderActions_areNotAppliedLocally() {
        board(item(1, "REQUESTED"))
        refresh()

        assertEquals(TransitionResult.NOT_ALLOWED, repository.transition("1", OrderStatus.ACCEPTED))
        assertEquals(OrderStatus.REQUESTED, statusOf("1"))
    }
}
