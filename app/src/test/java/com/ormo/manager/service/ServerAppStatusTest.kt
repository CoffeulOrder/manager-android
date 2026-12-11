package com.ormo.manager.service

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

/** 응답 모양은 백엔드 문서를 따른 시험용 값이다. */
class ServerAppStatusTest {

    private val server = MockWebServer()
    private val source = InMemoryServiceStatusSource()
    private val now = 1_000_000_000L
    private lateinit var appStatus: ServerAppStatus

    @Before
    fun setUp() {
        server.start()
        appStatus = ServerAppStatus(
            ApiClient(server.url("/"), accessToken = { "test-token" }),
            version = "1.0",
            target = source,
            clock = { now },
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun answer(
        active: Boolean = false,
        message: String? = null,
        endsAt: String? = null,
        updateRequired: Boolean = false,
        url: String? = null,
    ) {
        fun json(value: String?) = if (value == null) "null" else "\"$value\""
        server.enqueue(
            MockResponse().setBody(
                """{"code":"SUCCESS","data":{
                   "maintenance":{"active":$active,"message":${json(message)},"endsAt":${json(endsAt)}},
                   "version":{"minimum":"1.0","updateRequired":$updateRequired,"url":${json(url)}},
                   "serverTime":"2026-11-30T15:00:00.123+09:00"}}""",
            ),
        )
    }

    private fun check() = runBlocking { appStatus.check() }

    private val status get() = source.status.value

    @Test
    fun requiredUpdate_takesTheDownloadAddress_onlyOverHttps() {
        answer(updateRequired = true, url = "https://example.com/app")
        check()
        assertEquals(AppUpdate(required = true, url = "https://example.com/app"), status.update)

        answer(updateRequired = true, url = "http://example.com/app")
        check()
        assertEquals(AppUpdate(required = true), status.update)
    }

    @Test
    fun asksForTheStaffAppWithoutAToken() {
        answer()

        assertTrue(check())

        val request = server.takeRequest()
        assertEquals("/api/v1/app/status?app=STAFF&platform=ANDROID&version=1.0", request.path)
        assertNull(request.getHeader("Authorization"))
        assertNull(status.maintenance)
        assertNull(status.update)
        assertEquals(60_000L, appStatus.nextCheckMillis)
    }

    @Test
    fun maintenance_keepsMessageAndEndTime_andIsCheckedMoreOften() {
        answer(active = true, message = "서버 점검 중이에요.", endsAt = "2026-11-30T15:30:00.123+09:00")

        check()

        assertEquals(Maintenance(now + 30 * 60_000L, "서버 점검 중이에요."), status.maintenance)
        assertEquals(30_000L, appStatus.nextCheckMillis)

        answer(active = true, endsAt = "2026-11-30T14:00:00+09:00")
        check()
        assertEquals("지난 예정 시각은 보이지 않는다", Maintenance(null, null), status.maintenance)

        answer(active = false)
        check()
        assertNull(status.maintenance)
    }

    @Test
    fun requiredUpdate_hasNoDownloadAddress() {
        answer(updateRequired = true)

        check()

        assertEquals(AppUpdate(required = true, url = null), status.update)
    }

    @Test
    fun failure_keepsWhatWeKnew() {
        answer(active = true)
        check()
        source.update { it.copy(sessionExpired = true) }
        server.enqueue(MockResponse().setResponseCode(404).setBody("""{"code":"C004"}"""))
        server.enqueue(MockResponse().setResponseCode(503).setBody("down"))

        assertFalse(check())
        assertFalse(check())

        assertEquals(Maintenance(null, null), status.maintenance)
        assertTrue("로그인 만료는 건드리지 않는다", status.sessionExpired)
    }
}
