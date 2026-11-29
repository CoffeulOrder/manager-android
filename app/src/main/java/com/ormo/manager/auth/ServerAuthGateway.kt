package com.ormo.manager.auth

import com.ormo.manager.network.ApiClient
import com.ormo.manager.network.ApiCode
import com.ormo.manager.network.ApiException
import com.ormo.manager.network.HttpMethod
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

private const val DEFAULT_LOCK_SECONDS = 30

/** MS-2 응답 */
private data class StaffLoginResponse(
    val accessToken: String?,
    val refreshToken: String?,
    val staff: Staff?,
    val stores: List<Store?>?,
) {
    data class Staff(val name: String?)

    data class Store(val storeId: Long?, val name: String?)
}

/** 서버에 아직 없는 기능 */
class NotSupportedByServer(what: String) : UnsupportedOperationException(what)

/**
 * 서버의 직원 로그인(MS-2 · MS-3 · MS-4).
 * 매장마다 그 매장 하나만 접근하는 계정을 쓰므로(B13) 첫 매장이 이 태블릿의 매장이다.
 *
 * @param api 접근 토큰을 붙이되 자동 갱신은 하지 않는 클라이언트(로그아웃은 갱신 토큰을 본문에 담아 직접 다룬다).
 */
class ServerAuthGateway(
    private val api: ApiClient,
    private val sessions: SessionManager,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : AuthGateway {

    override val storeName: String? get() = sessions.session?.storeName

    /** 늦게 끝난 로그아웃이 다음 로그인을 지우지 않게 하나씩 처리한다. */
    private val signing = Mutex()

    override suspend fun login(id: String, password: String): Result<LoginResult> =
        signing.withLock { signIn(id, password) }

    private suspend fun signIn(id: String, password: String): Result<LoginResult> {
        val result = api.send<StaffLoginResponse>(
            method = HttpMethod.POST,
            path = "/api/v1/auth/staff/login",
            type = StaffLoginResponse::class.java,
            body = mapOf("loginId" to id, "password" to password),
            authorized = false,
        )
        val response = result.getOrNull()?.data ?: return rejection(result.exceptionOrNull())
        val session = response.toSession()
            ?: return Result.failure(IllegalStateException("로그인 응답에 토큰이나 매장이 없다"))
        // 토큰 갱신이 진행 중이면 기다릴 수 있으므로 메인 스레드에서 하지 않는다.
        withContext(io) { sessions.start(session) }
        // 서버에 첫 로그인 구분이 아직 없다(B10).
        return Result.success(LoginResult.Success(firstLogin = false))
    }

    private fun StaffLoginResponse.toSession(): StaffSession? {
        val store = stores?.firstOrNull() ?: return null
        return StaffSession(
            accessToken = accessToken ?: return null,
            refreshToken = refreshToken ?: return null,
            staffName = staff?.name.orEmpty(),
            storeId = store.storeId ?: return null,
            storeName = store.name ?: return null,
        )
    }

    private fun rejection(error: Throwable?): Result<LoginResult> {
        val rejected = error as? ApiException.Rejected
        return when (rejected?.code) {
            ApiCode.WRONG_CREDENTIALS -> Result.success(LoginResult.Rejected)
            ApiCode.LOGIN_LOCKED -> Result.success(
                LoginResult.Locked(rejected.data?.get("retryAfterSeconds")?.asInt ?: DEFAULT_LOCK_SECONDS),
            )
            else -> Result.failure(error ?: IllegalStateException("로그인 실패"))
        }
    }

    /** 직원 비밀번호 변경 API가 아직 없다(B10 · B11). 바뀐 척하지 않는다. */
    override suspend fun changePassword(newPassword: String): Result<Unit> =
        Result.failure(NotSupportedByServer("changePassword"))

    override suspend fun changePasswordWithCurrent(
        currentPassword: String,
        newPassword: String,
    ): Result<PasswordChangeResult> = Result.failure(NotSupportedByServer("changePasswordWithCurrent"))

    override suspend fun verifySession() {
        withContext(io) { sessions.renew() }
    }

    /** 서버에 알리지 못해도 이 태블릿의 로그인은 지운다. */
    override suspend fun logout() = signing.withLock {
        sessions.forgetStored()
        val first = sendLogout()
        // 접근 토큰이 끝났으면 갱신한 뒤, 새 갱신 토큰을 폐기한다.
        val expired = (first?.exceptionOrNull() as? ApiException.Rejected)?.code == ApiCode.UNAUTHORIZED
        if (expired && withContext(io) { sessions.renew(announce = false) }) sendLogout()
        withContext(io) { sessions.end() }
    }

    private suspend fun sendLogout() = sessions.session?.let { session ->
        api.send<Unit>(
            method = HttpMethod.POST,
            path = "/api/v1/auth/logout",
            type = Unit::class.java,
            body = mapOf("refreshToken" to session.refreshToken),
        )
    }
}
