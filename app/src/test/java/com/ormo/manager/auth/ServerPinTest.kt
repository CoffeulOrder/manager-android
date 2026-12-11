package com.ormo.manager.auth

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

/** 응답 모양은 BE의 `docs/STORE_PIN_API.md`를 따른 시험용 값이다. 실제 번호 · 증명이 아니다. */
class ServerPinTest {

    private val server = MockWebServer()
    private var now = 0L
    private var role: String? = "OWNER"
    private var storeId: Long? = 3L
    private val pin = "2" + "580"
    private lateinit var gateway: ServerPinGateway

    @Before
    fun setUp() {
        server.start()
        gateway = ServerPinGateway(
            ApiClient(server.url("/"), accessToken = { "access-1" }),
            storeId = { storeId },
            role = { role },
            clock = { now },
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun respond(status: Int, body: String) {
        server.enqueue(MockResponse().setResponseCode(status).setBody(body))
    }

    /** 맞는 번호의 답: 매출용 증명과 메뉴용 증명 */
    private fun proof(expiresAt: String) {
        respond(200, """{"code":"SUCCESS","data":{"proof":"p1.sig","scope":"SALES","expiresAt":"$expiresAt"}}""")
        respond(200, """{"code":"SUCCESS","data":{"proof":"m1.sig","scope":"MENU_WRITE","expiresAt":"$expiresAt"}}""")
    }

    /** 증명이 끝나는 시각: 1970-01-01T00:16:40Z = 1,000,000ms */
    private val tenMinutesLater = "1970-01-01T09:16:40+09:00"

    @Test
    fun isSet_readsTheConfiguredFlag() = runBlocking {
        respond(200, """{"code":"SUCCESS","data":{"configured":true,"updatedAt":"2026-12-03T14:20:00+09:00"}}""")
        assertTrue(gateway.isSet().getOrThrow())
        respond(200, """{"code":"SUCCESS","data":{"configured":false,"updatedAt":null}}""")
        assertFalse(gateway.isSet().getOrThrow())

        val request = server.takeRequest()
        assertEquals("GET", request.method)
        assertEquals("/api/v1/staff/stores/3/pin", request.path)
        assertEquals("Bearer access-1", request.getHeader("Authorization"))
    }

    @Test
    fun verify_getsSalesAndMenuProofs_andKeepsThemInMemoryUntilTheyExpire() = runBlocking {
        proof(tenMinutesLater)

        assertEquals(PinVerification.Verified, gateway.verify(pin).getOrThrow())

        val request = server.takeRequest()
        assertEquals("/api/v1/staff/stores/3/pin/proofs", request.path)
        assertEquals("""{"pin":"$pin","scope":"SALES"}""", request.body.readUtf8())
        assertEquals("""{"pin":"$pin","scope":"MENU_WRITE"}""", server.takeRequest().body.readUtf8())
        assertEquals("p1.sig", gateway.currentProof())
        assertEquals("m1.sig", gateway.menuProof())
        now = 999_999L
        assertEquals("p1.sig", gateway.currentProof())
        now = 1_000_000L
        assertNull("끝난 증명은 쓰지 않는다", gateway.currentProof())
        assertNull(gateway.menuProof())
    }

    @Test
    fun verify_wrongAndNotSet_areAnswers_othersAreFailures() = runBlocking {
        respond(403, """{"code":"PIN003","message":"m"}""")
        assertEquals(PinVerification.Wrong, gateway.verify(pin).getOrThrow())
        respond(409, """{"code":"PIN004","message":"m"}""")
        assertEquals(PinVerification.NotSet, gateway.verify(pin).getOrThrow())
        respond(403, """{"code":"AUTH_004","message":"m"}""")
        assertTrue(gateway.verify(pin).isFailure)
        respond(500, """{"code":"C006","message":"m"}""")
        assertTrue(gateway.verify(pin).isFailure)
        respond(200, """{"code":"SUCCESS","data":{"scope":"SALES"}}""")
        assertTrue("증명이 없는 답은 맞은 것으로 보지 않는다", gateway.verify(pin).isFailure)
        assertNull(gateway.currentProof())
    }

    @Test
    fun verify_isStillVerified_whenOnlyTheMenuProofFails() = runBlocking {
        respond(200, """{"code":"SUCCESS","data":{"proof":"p1.sig","expiresAt":"$tenMinutesLater"}}""")
        respond(500, """{"code":"C006","message":"m"}""")

        assertEquals(PinVerification.Verified, gateway.verify(pin).getOrThrow())

        assertEquals("p1.sig", gateway.currentProof())
        assertNull(gateway.menuProof())
    }

    @Test
    fun save_putsThePin_andDropsTheOldProof() = runBlocking {
        proof(tenMinutesLater)
        gateway.verify(pin)
        server.takeRequest()
        server.takeRequest()
        respond(200, """{"code":"SUCCESS","data":{"configured":true,"updatedAt":"2026-12-03T14:20:00+09:00"}}""")

        assertEquals(PinSave.Saved, gateway.save("1357").getOrThrow())

        val request = server.takeRequest()
        assertEquals("PUT", request.method)
        assertEquals("/api/v1/staff/stores/3/pin", request.path)
        assertEquals("""{"pin":"1357"}""", request.body.readUtf8())
        assertNull("번호를 바꾸면 서버가 이전 증명을 폐기한다", gateway.currentProof())
        assertNull(gateway.menuProof())
    }

    @Test
    fun save_byStaff_isAnAnswer() = runBlocking {
        respond(403, """{"code":"AUTH_004","message":"m"}""")
        assertEquals(PinSave.NotAllowed, gateway.save("1357").getOrThrow())
        respond(400, """{"code":"C001","message":"m"}""")
        assertTrue(gateway.save("1357").isFailure)
    }

    @Test
    fun canSet_isFalseOnlyForStaff() {
        assertTrue(gateway.canSet)
        role = null
        assertTrue("모르면 시도하고 서버가 막으면 안내한다", gateway.canSet)
        role = "STAFF"
        assertFalse(gateway.canSet)
    }

    @Test
    fun clear_andAnotherStore_dropTheProof() = runBlocking {
        proof(tenMinutesLater)
        gateway.verify(pin)
        storeId = 4L
        assertNull("다른 매장의 증명은 쓰지 않는다", gateway.currentProof())
        storeId = 3L
        assertEquals("p1.sig", gateway.currentProof())

        gateway.clear()

        assertNull(gateway.currentProof())
    }

    @Test
    fun withoutAStore_nothingIsSent() = runBlocking {
        storeId = null

        assertTrue(gateway.isSet().isFailure)
        assertTrue(gateway.verify(pin).isFailure)
        assertTrue(gateway.save(pin).isFailure)
        assertEquals(0, server.requestCount)
    }
}
