package com.ormo.manager.data

import com.ormo.manager.domain.DaySales
import com.ormo.manager.domain.MenuSale
import com.ormo.manager.network.ApiClient
import com.ormo.manager.domain.daysOf
import com.ormo.manager.domain.weekOf
import java.time.LocalDate
import java.time.YearMonth
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** 응답 모양은 BE의 `docs/STORE_PAYMENT_ACTIVITY.md`와 `OrderStaffSalesService`를 따른 시험용 값이다. */
class ServerSalesTest {

    private val server = MockWebServer()
    private val today = LocalDate.of(2026, 12, 3)
    private var proof: String? = "proof-1"
    private lateinit var source: ServerSalesSource

    @Before
    fun setUp() {
        server.start()
        source = ServerSalesSource(
            ApiClient(server.url("/"), accessToken = { "access-1" }),
            storeId = { 3L },
            proof = { proof },
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun respond(status: Int, body: String) {
        server.enqueue(MockResponse().setResponseCode(status).setBody(body))
    }

    private fun load(dates: List<LocalDate>) = runBlocking { source.load(dates, today) }

    private fun hour(h: Int, gross: Int, orders: Int, refunded: Int = 0, refundedOrders: Int = 0) =
        """{"date":"2026-12-03","hour":$h,"grossAmount":$gross,"orderCount":$orders,"refundedAmount":$refunded,
            "refundedOrderCount":$refundedOrders,"refundTransactionCount":$refundedOrders}"""

    @Test
    fun day_sendsTheProofAndMapsHoursRefundsAndMenus() {
        respond(
            200,
            """{"code":"SUCCESS","data":{"firstAvailableDate":"2026-11-23","fromInclusive":"2026-12-03","toExclusive":"2026-12-04",
              "totals":{"grossAmount":13500},
              "days":[{"date":"2026-12-03","totals":{},"hours":[${hour(9, 4500, 1)},${hour(10, 9000, 2, refunded = 4500, refundedOrders = 1)}]}],
              "topMenus":[{"menuId":1,"name":"카페라떼","quantity":2,"lineAmount":9000},{"menuId":2,"name":"아메리카노","quantity":1,"lineAmount":4500}]}}""",
        )

        val days = load(listOf(today)).getOrThrow()

        assertEquals(
            listOf(
                DaySales(
                    date = today,
                    hourly = mapOf(9 to 4500, 10 to 9000),
                    orderCount = 3,
                    refundCount = 1,
                    refundAmount = 4500,
                    menus = listOf(MenuSale("카페라떼", 2, 9000), MenuSale("아메리카노", 1, 4500)),
                ),
            ),
            days,
        )
        val request = server.takeRequest()
        assertEquals("GET", request.method)
        assertEquals("/api/v1/staff/stores/3/sales?period=DAY&date=2026-12-03", request.path)
        assertEquals("proof-1", request.getHeader("X-Store-Pin-Proof"))
        assertEquals("Bearer access-1", request.getHeader("Authorization"))
    }

    @Test
    fun weekAndMonth_areAskedAsWholePeriods_andMissingDaysAreEmpty() {
        val week = weekOf(today)
        respond(200, """{"code":"SUCCESS","data":{"days":[{"date":"2026-12-01","hours":[${hour(8, 3000, 1).replace("2026-12-03", "2026-12-01")}]}],
            "topMenus":[{"name":"카페라떼","quantity":1,"lineAmount":3000}]}}""")

        val days = load(week).getOrThrow()

        assertEquals("/api/v1/staff/stores/3/sales?period=WEEK&date=2026-11-30", server.takeRequest().path)
        assertEquals(week, days.map { it.date })
        assertEquals(3000, days[1].total)
        assertEquals(0, days[0].total)
        assertTrue("인기 메뉴는 기간 전체의 것이라 마지막 날에 붙는다", days.last().menus.single().name == "카페라떼")
        assertTrue(days.dropLast(1).all { it.menus.isEmpty() })

        respond(200, """{"code":"SUCCESS","data":{"days":[],"topMenus":[]}}""")
        val month = daysOf(YearMonth.of(2026, 12))
        assertEquals(month, load(month).getOrThrow().map { it.date })
        assertEquals("/api/v1/staff/stores/3/sales?period=MONTH&date=2026-12-01", server.takeRequest().path)
    }

    @Test
    fun missingValuesInTheAnswer_areZeroNotACrash() {
        respond(200, """{"code":"SUCCESS","data":{"days":[{"date":"2026-12-03","hours":[{"hour":9},{"hour":99,"grossAmount":5},null]},null],"topMenus":[{"quantity":1},null]}}""")

        val day = load(listOf(today)).getOrThrow().single()

        assertEquals(DaySales(date = today), day)
    }

    @Test
    fun withoutOrWithARejectedProof_theAnswerIsToAskForThePinAgain() {
        proof = null
        assertTrue(load(listOf(today)).exceptionOrNull() is PinProofRequired)
        assertEquals("증명 없이는 서버에 묻지 않는다", 0, server.requestCount)

        proof = "old"
        respond(403, """{"code":"PIN001","message":"m"}""")
        assertTrue(load(listOf(today)).exceptionOrNull() is PinProofRequired)
    }

    @Test
    fun otherFailures_andUnknownRanges_areFailures() {
        respond(500, """{"code":"C006","message":"m"}""")
        val error = load(listOf(today)).exceptionOrNull()
        assertTrue(error != null && error !is PinProofRequired)

        respond(404, "not found")
        assertTrue(load(listOf(today)).isFailure)

        val odd = listOf(today, today.plusDays(1))
        assertTrue(load(odd).isFailure)
        assertTrue(load(emptyList()).isFailure)
        assertEquals(2, server.requestCount)
    }
}
