package com.ormo.manager.data

import com.ormo.manager.network.ApiClient
import com.ormo.manager.network.ApiException
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** 응답 모양은 백엔드 코드를 따른 시험용 값이다. */
class ServerStoreGatewayTest {

    private val server = MockWebServer()
    private var storeId: Long? = 3L
    private lateinit var gateway: ServerStoreGateway

    @Before
    fun setUp() {
        server.start()
        gateway = ServerStoreGateway(ApiClient(server.url("/")), storeId = { storeId })
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun respond(status: Int, body: String) {
        server.enqueue(MockResponse().setResponseCode(status).setBody(body))
    }

    @Test
    fun fetch_readsThisStoreFromTheList() = runBlocking {
        respond(
            200,
            """{"code":"SUCCESS","data":[
               {"storeId":2,"name":"다른 매장","schoolName":"학교","status":"OPEN"},
               {"storeId":3,"name":"이 매장","schoolName":"학교","status":"PAUSED"}]}""",
        )

        assertEquals(RemoteStoreStatus.PAUSED, gateway.fetchStatus().getOrThrow())

        val request = server.takeRequest()
        assertEquals("GET", request.method)
        assertEquals("/api/v1/staff/stores", request.path)
    }

    @Test
    fun fetch_failsWhenTheStoreOrStatusIsUnknown() = runBlocking {
        respond(200, """{"code":"SUCCESS","data":[{"storeId":2,"status":"OPEN"}]}""")
        assertTrue(gateway.fetchStatus().isFailure)

        respond(200, """{"code":"SUCCESS","data":[{"storeId":3,"status":"SOMETHING"}]}""")
        assertTrue(gateway.fetchStatus().isFailure)
    }

    @Test
    fun change_sendsForceOnlyWhenClosing() = runBlocking {
        repeat(3) { respond(200, """{"code":"SUCCESS","data":{"storeId":3}}""") }

        RemoteStoreStatus.entries.forEach { assertTrue(gateway.changeStatus(it).isSuccess) }

        val sent = List(3) { server.takeRequest() }
        assertTrue(sent.all { it.method == "PATCH" && it.path == "/api/v1/staff/stores/3/status" })
        assertEquals(
            listOf(
                """{"status":"OPEN","force":false}""",
                """{"status":"PAUSED","force":false}""",
                """{"status":"CLOSED","force":true}""",
            ),
            sent.map { it.body.readUtf8() },
        )
    }

    @Test
    fun change_keepsTheServerReason() = runBlocking {
        respond(403, """{"code":"AUTH_004","message":"이 매장에 접근할 권한이 없어요."}""")

        val error = gateway.changeStatus(RemoteStoreStatus.OPEN).exceptionOrNull()

        assertEquals("이 매장에 접근할 권한이 없어요.", (error as ApiException.Rejected).serverMessage)
    }

    @Test
    fun signedOut_sendsNothing() = runBlocking {
        storeId = null

        assertTrue(gateway.fetchStatus().isFailure)
        assertTrue(gateway.changeStatus(RemoteStoreStatus.OPEN).isFailure)
        assertEquals(0, server.requestCount)
    }
}
