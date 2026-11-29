package com.ormo.manager.network

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.OffsetDateTime

class ApiClientTest {

    /** 응답 모양을 확인하는 시험용 값 */
    private data class Sample(val orderId: Long?, val status: String?, val acceptedAt: OffsetDateTime?, val memo: String?)

    private val server = MockWebServer()
    private var token: String? = "test-token"
    private lateinit var client: ApiClient

    @Before
    fun setUp() {
        server.start()
        client = ApiClient(server.url("/"), accessToken = { token })
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun respond(status: Int, body: String) {
        server.enqueue(MockResponse().setResponseCode(status).setBody(body))
    }

    private fun get(query: Map<String, String> = emptyMap()) = runBlocking {
        client.send<Sample>(HttpMethod.GET, "/api/v1/sample", Sample::class.java, query)
    }

    @Test
    fun success_readsData_andSendsTokenPathAndQuery() {
        respond(
            200,
            """{"status":200,"code":"SUCCESS","message":"ok",
               "data":{"orderId":7,"status":"ACCEPTED","acceptedAt":"2026-11-24T12:00:00+09:00"}}""",
        )

        val success = get(mapOf("date" to "2026-11-24")).getOrThrow()

        assertEquals(200, success.status)
        assertEquals(7L, success.data.orderId)
        assertEquals(OffsetDateTime.parse("2026-11-24T12:00:00+09:00"), success.data.acceptedAt)
        assertNull("서버가 뺀 항목은 null", success.data.memo)
        val request = server.takeRequest()
        assertEquals("/api/v1/sample?date=2026-11-24", request.path)
        assertEquals("Bearer test-token", request.getHeader("Authorization"))
    }

    @Test
    fun post_sendsJsonBody_withoutTokenWhenNotAuthorized() = runBlocking {
        respond(200, """{"code":"SUCCESS","message":"ok"}""")

        client.send<Unit>(
            HttpMethod.POST,
            "api/v1/auth/staff/login",
            Unit::class.java,
            body = mapOf("loginId" to "tester"),
            authorized = false,
        ).getOrThrow()

        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("""{"loginId":"tester"}""", request.body.readUtf8())
        assertNull(request.getHeader("Authorization"))
    }

    @Test
    fun accepted202_isASuccess_andNoTokenMeansNoHeader() {
        token = null
        respond(202, """{"code":"SUCCESS","data":{"orderId":1,"status":"REJECTED"}}""")

        assertEquals(202, get().getOrThrow().status)
        assertNull(server.takeRequest().getHeader("Authorization"))
    }

    @Test
    fun serverError_keepsCodeMessageDataAndFieldErrors() {
        respond(
            423,
            """{"status":423,"code":"AUTH_002","message":"잠시 잠겼어요.","data":{"retryAfterSeconds":30},
               "errors":[{"field":"password","reason":"다시 확인"}]}""",
        )

        val error = get().exceptionOrNull() as ApiException.Rejected

        assertEquals(423, error.httpStatus)
        assertEquals(ApiCode.LOGIN_LOCKED, error.code)
        assertEquals("잠시 잠겼어요.", error.serverMessage)
        assertEquals(30, error.data?.get("retryAfterSeconds")?.asInt)
        assertEquals(listOf(FieldError("password", "다시 확인")), error.fieldErrors)
    }

    @Test
    fun answerThatIsNotTheAgreedShape_isUnreadable() {
        respond(502, "<html>점검 중</html>")
        assertEquals(502, (get().exceptionOrNull() as ApiException.Unreadable).httpStatus)

        respond(200, """{"code":"SUCCESS"}""")
        assertTrue("data가 있어야 할 곳에 없다", get().exceptionOrNull() is ApiException.Unreadable)

        respond(200, """{"code":"SUCCESS","data":{"acceptedAt":"어제"}}""")
        assertTrue(get().exceptionOrNull() is ApiException.Unreadable)
    }

    @Test
    fun noConnection_isUnreachable() {
        server.shutdown()

        assertTrue(get().exceptionOrNull() is ApiException.Unreachable)
    }
}
