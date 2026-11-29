package com.ormo.manager.data

import com.ormo.manager.domain.OrderStatus
import com.ormo.manager.network.ApiClient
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

    @Test
    fun orderActions_areNotAppliedLocally() {
        board(item(1, "REQUESTED"))
        refresh()

        assertEquals(TransitionResult.NOT_ALLOWED, repository.transition("1", OrderStatus.ACCEPTED))
        assertEquals(OrderStatus.REQUESTED, statusOf("1"))
    }
}
