package com.ormo.manager.auth

import com.ormo.manager.network.ApiClient
import com.ormo.manager.network.HttpMethod
import com.ormo.manager.network.defaultHttpClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** 응답 모양은 백엔드 코드를 따른 시험용 값이다. 실제 계정 · 토큰이 아니다. */
class ServerAuthTest {

    private val server = MockWebServer()
    private val store = InMemorySessionStore()
    private var expired = 0
    private val password = "abcd" + "1234"
    private lateinit var sessions: SessionManager
    private lateinit var gateway: ServerAuthGateway

    @Before
    fun setUp() {
        server.start()
        create()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun create() {
        val url = server.url("/")
        sessions = SessionManager(store, ApiClient(url), onExpired = { expired += 1 })
        gateway = ServerAuthGateway(
            ApiClient(url, accessToken = sessions::accessToken),
            sessions,
            io = Dispatchers.Unconfined,
        )
    }

    private fun signedIn() {
        store.save(StaffSession("access-1", "refresh-1", "직원", 3L, "범석관점"))
        create()
    }

    private fun respond(status: Int, body: String) {
        server.enqueue(MockResponse().setResponseCode(status).setBody(body))
    }

    private fun ok(data: String? = null) =
        respond(200, """{"code":"SUCCESS"${if (data == null) "" else ",\"data\":$data"}}""")

    private fun rejected(status: Int, code: String, data: String? = null) =
        respond(status, """{"code":"$code","message":"m"${if (data == null) "" else ",\"data\":$data"}}""")

    private fun tokens(n: Int) = ok("""{"accessToken":"access-$n","refreshToken":"refresh-$n","expiresIn":3600}""")

    private fun login() = runBlocking { gateway.login("store-a", password) }

    @Test
    fun login_savesSessionAndStoreName() {
        ok(
            """{"accessToken":"access-1","refreshToken":"refresh-1","expiresIn":3600,
               "staff":{"staffId":9,"name":"직원","role":"STAFF"},
               "stores":[{"storeId":3,"name":"범석관점","status":"OPEN"}]}""",
        )

        assertEquals(LoginResult.Success(firstLogin = false), login().getOrThrow())

        assertEquals("범석관점", gateway.storeName)
        assertEquals(StaffSession("access-1", "refresh-1", "직원", 3L, "범석관점", role = "STAFF"), store.load())
        val request = server.takeRequest()
        assertEquals("/api/v1/auth/staff/login", request.path)
        assertEquals("""{"loginId":"store-a","password":"$password"}""", request.body.readUtf8())
        assertNull(request.getHeader("Authorization"))
    }

    @Test
    fun login_wrongOrLocked_areAnswers_othersAreFailures() {
        rejected(401, "AUTH_001")
        assertEquals(LoginResult.Rejected, login().getOrThrow())

        rejected(423, "AUTH_002", """{"retryAfterSeconds":27}""")
        assertEquals(LoginResult.Locked(27), login().getOrThrow())

        rejected(403, "AUTH_005")
        assertEquals(LoginResult.Unusable, login().getOrThrow())

        ok("""{"accessToken":"a","refreshToken":"r","staff":{"name":"직원"},"stores":[]}""")
        assertTrue("볼 수 있는 매장이 없으면 들어가지 않는다", login().isFailure)
        assertNull(store.load())
    }

    private val temporaryLogin = """{"accessToken":"access-1","refreshToken":"refresh-1","expiresIn":3600,
        "staff":{"staffId":9,"name":"직원","role":"STAFF","temporaryPassword":true},
        "stores":[{"storeId":3,"name":"범석관점","status":"OPEN"}]}"""

    private val newPassword = "wxyz" + "5678"

    private fun changeOwn(current: String = password, new: String = newPassword) =
        runBlocking { gateway.changePasswordWithCurrent(current, new) }

    @Test
    fun temporaryPassword_loginIsFirstLogin_andIsNotSavedOrOpenedUntilChanged() {
        ok(temporaryLogin)

        assertEquals(LoginResult.Success(firstLogin = true), login().getOrThrow())

        assertNull("바꾸기 전에는 저장하지 않는다", store.load())
        assertNull("바꾸기 전에는 들어간 것으로 보지 않는다", gateway.storeName)
        assertEquals("access-1", sessions.accessToken())
    }

    @Test
    fun temporaryPassword_isChangedWithTheLoginPassword_thenSignedOut() = runBlocking {
        ok(temporaryLogin)
        login()
        server.takeRequest()
        ok()
        ok()

        val result = gateway.changePassword(newPassword).getOrThrow()

        assertEquals(PasswordChangeResult.ChangedSignedOut, result)
        val change = server.takeRequest()
        assertEquals("/api/v1/staff/me/password", change.path)
        assertEquals("Bearer access-1", change.getHeader("Authorization"))
        assertEquals("""{"currentPassword":"$password","newPassword":"$newPassword"}""", change.body.readUtf8())
        val logout = server.takeRequest()
        assertEquals("/api/v1/auth/logout", logout.path)
        assertEquals("""{"refreshToken":"refresh-1"}""", logout.body.readUtf8())
        assertNull(sessions.session)
        assertNull(store.load())
        // 다시 시도해도 임시 비밀번호는 남지 않는다.
        assertTrue(gateway.changePassword(newPassword).isFailure)
    }

    @Test
    fun temporaryPassword_sameAsTheLoginPassword_isAnAnswer_andKeepsTheLogin() = runBlocking {
        ok(temporaryLogin)
        login()
        rejected(400, "STF003")

        assertEquals(PasswordChangeResult.SameAsCurrent, gateway.changePassword(password).getOrThrow())

        assertNull(gateway.storeName)
        assertEquals("access-1", sessions.accessToken())
    }

    @Test
    fun changePassword_withoutATemporaryLogin_failsWithoutAsking() = runBlocking {
        ok("""{"accessToken":"a","refreshToken":"r","staff":{"name":"직원"},"stores":[{"storeId":3,"name":"범석관점"}]}""")
        login()
        server.takeRequest()

        assertTrue(gateway.changePassword(newPassword).isFailure)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun ownPasswordChange_success_revokesAndSignsOut() {
        signedIn()
        ok()
        ok()

        assertEquals(PasswordChangeResult.ChangedSignedOut, changeOwn().getOrThrow())

        assertEquals("/api/v1/staff/me/password", server.takeRequest().path)
        assertEquals("/api/v1/auth/logout", server.takeRequest().path)
        assertNull(store.load())
        assertNull(gateway.storeName)
        assertEquals("만료 창이 뜨면 안 된다", 0, expired)
    }

    @Test
    fun ownPasswordChange_signsOutEvenWhenTheServerRefusesTheLogout() {
        signedIn()
        ok()
        rejected(401, "AUTH_003")

        assertEquals(PasswordChangeResult.ChangedSignedOut, changeOwn().getOrThrow())
        assertNull(store.load())
    }

    @Test
    fun ownPasswordChange_rejections_areAnswers_andKeepTheLogin() {
        signedIn()

        rejected(400, "STF001")
        assertEquals(PasswordChangeResult.WrongCurrent, changeOwn().getOrThrow())
        rejected(400, "STF003")
        assertEquals(PasswordChangeResult.SameAsCurrent, changeOwn().getOrThrow())
        rejected(423, "STF005", """{"retryAfterSeconds":27}""")
        assertEquals(PasswordChangeResult.Locked(27), changeOwn().getOrThrow())

        rejected(400, "STF002")
        assertTrue(changeOwn().isFailure)
        rejected(500, "C006")
        assertTrue(changeOwn().isFailure)
        assertNotNull("실패해도 로그인은 그대로다", store.load())
        assertEquals(5, server.requestCount)
    }

    @Test
    fun ownPasswordChange_withExpiredAccessToken_renewsOnceAndSendsAgain() {
        signedIn()
        rejected(401, "C002")
        tokens(2)
        ok()
        ok()

        assertEquals(PasswordChangeResult.ChangedSignedOut, changeOwn().getOrThrow())

        assertEquals("Bearer access-1", server.takeRequest().getHeader("Authorization"))
        assertEquals("/api/v1/auth/refresh", server.takeRequest().path)
        assertEquals("Bearer access-2", server.takeRequest().getHeader("Authorization"))
    }

    @Test
    fun logout_revokesRefreshToken_andClearsEvenWhenServerFails() = runBlocking {
        signedIn()
        rejected(500, "C006")

        gateway.logout()

        val request = server.takeRequest()
        assertEquals("/api/v1/auth/logout", request.path)
        assertEquals("""{"refreshToken":"refresh-1"}""", request.body.readUtf8())
        assertEquals("Bearer access-1", request.getHeader("Authorization"))
        assertNull(store.load())
        assertNull(gateway.storeName)
    }

    @Test
    fun logout_withExpiredAccessToken_revokesTheRenewedRefreshToken() = runBlocking {
        signedIn()
        rejected(401, "C002")
        tokens(2)
        ok()

        gateway.logout()

        server.takeRequest()
        assertEquals("/api/v1/auth/refresh", server.takeRequest().path)
        assertEquals("""{"refreshToken":"refresh-2"}""", server.takeRequest().body.readUtf8())
        assertNull(store.load())
    }

    @Test
    fun logout_withUnusableRefreshToken_doesNotAnnounceExpiry() = runBlocking {
        signedIn()
        rejected(401, "C002")
        rejected(401, "AUTH_003")

        gateway.logout()

        assertNull(store.load())
        assertEquals("다음 로그인에 만료 창이 뜨면 안 된다", 0, expired)
    }

    @Test
    fun verifySession_renewsTokens_andSignsOutOnlyWhenServerSaysSo() = runBlocking {
        signedIn()
        tokens(2)
        gateway.verifySession()
        assertEquals("refresh-2", store.load()?.refreshToken)

        rejected(500, "C006")
        gateway.verifySession()
        assertNotNull("서버 오류는 만료가 아니다", store.load())
        assertEquals(0, expired)

        rejected(401, "AUTH_003")
        gateway.verifySession()
        assertNull(store.load())
        assertEquals(1, expired)
    }

    private fun protectedClient() = ApiClient(
        server.url("/"),
        accessToken = sessions::accessToken,
        http = defaultHttpClient().newBuilder().authenticator(sessions.authenticator()).build(),
    )

    private fun getProtected() = runBlocking {
        protectedClient().send<Unit>(HttpMethod.GET, "/api/v1/staff/stores", Unit::class.java)
    }

    @Test
    fun expiredAccessToken_isRenewedAndTheRequestSentAgain() {
        signedIn()
        rejected(401, "C002")
        tokens(2)
        ok()

        assertTrue(getProtected().isSuccess)

        assertEquals("Bearer access-1", server.takeRequest().getHeader("Authorization"))
        assertEquals("""{"refreshToken":"refresh-1"}""", server.takeRequest().body.readUtf8())
        assertEquals("Bearer access-2", server.takeRequest().getHeader("Authorization"))
    }

    @Test
    fun otherRejections_doNotRenew_andARenewedRequestIsNotRepeatedForever() {
        signedIn()
        rejected(403, "AUTH_004")
        assertTrue(getProtected().isFailure)
        assertEquals(1, server.requestCount)

        rejected(401, "C002")
        tokens(2)
        rejected(401, "C002")
        assertTrue(getProtected().isFailure)
        assertEquals(4, server.requestCount)
    }

    @Test
    fun alreadyRenewedToken_isNotRenewedAgain() {
        signedIn()

        assertTrue(sessions.renew(usedAccessToken = "access-0"))
        assertEquals(0, server.requestCount)
        sessions.end()
        assertFalse(sessions.renew())
    }
}
