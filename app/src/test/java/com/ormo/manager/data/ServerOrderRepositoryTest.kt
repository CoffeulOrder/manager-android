package com.ormo.manager.data

import com.ormo.manager.domain.OrderStatus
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
        respond("""{"serverTime":"2026-11-29T12:00:00+09:00","orders":[${items.joinToString(",")}]}""")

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

        assertEquals(ActionResult.Done, send("1", OrderAction.ACCEPT))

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
        assertEquals(ActionResult.Done, send("1", OrderAction.ACCEPT))
        invalid("MAKING")
        assertEquals(ActionResult.Done, send("2", OrderAction.ACCEPT))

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

        assertEquals(ActionResult.Done, send("1", OrderAction.READY))

        assertEquals(listOf("1/ready", "1/start", "1/ready"), sentPaths())
        assertEquals(OrderStatus.READY, statusOf("1"))
        assertEquals(now, repository.get("1")!!.readyAt)
    }

    @Test
    fun complete_closesTheOrder() {
        board(item(1, "READY"))
        refresh()
        done("""{"completedAt":"2026-11-29T12:00:00+09:00"}""")

        assertEquals(ActionResult.Done, send("1", OrderAction.COMPLETE))

        assertEquals(OrderStatus.COMPLETED, statusOf("1"))
        assertEquals(OrderStatus.COMPLETED, repository.get("1")!!.closedAs)
        assertEquals(now, repository.get("1")!!.closedAt)
    }

    @Test
    fun customerCancel_isReportedAndApplied() {
        board(item(1, "REQUESTED"))
        refresh()
        invalid("CANCELED")

        assertEquals(ActionResult.CanceledByCustomer, send("1", OrderAction.ACCEPT))

        assertEquals(OrderStatus.CUSTOMER_CANCELED, statusOf("1"))
        assertEquals(listOf("1/accept"), sentPaths())
    }

    @Test
    fun failures_keepTheStatus_andOnlyBusyOrConflictShowTheServerText() {
        board(item(1, "REQUESTED"))
        refresh()

        respond("null", status = 500, code = "C006")
        assertEquals(ActionResult.Failed(null), send("1", OrderAction.ACCEPT))
        invalid("REJECTED")
        assertEquals(ActionResult.Failed(null), send("1", OrderAction.ACCEPT))
        for (code in listOf("C005" to 429, "C007" to 409)) {
            server.enqueue(
                MockResponse().setResponseCode(code.second)
                    .setBody("""{"code":"${code.first}","message":"잠시 후 다시"}"""),
            )
            assertEquals(ActionResult.Failed("잠시 후 다시"), send("1", OrderAction.ACCEPT))
        }
        assertEquals(OrderStatus.REQUESTED, statusOf("1"))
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

        repository.send("1", OrderAction.ACCEPT)

        assertTrue(late.await())
        assertEquals(OrderStatus.ACCEPTED, statusOf("1"))
    }

    @Test
    fun orderActions_areNotAppliedLocally() {
        board(item(1, "REQUESTED"))
        refresh()

        assertEquals(TransitionResult.NOT_ALLOWED, repository.transition("1", OrderStatus.ACCEPTED))
        assertEquals(OrderStatus.REQUESTED, statusOf("1"))
    }
}
