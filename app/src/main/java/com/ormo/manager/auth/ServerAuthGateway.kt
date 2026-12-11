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
    data class Staff(val name: String?, val role: String?, val temporaryPassword: Boolean?)

    data class Store(val storeId: Long?, val name: String?)
}

/** 임시 비밀번호로 로그인해 아직 비밀번호를 바꾸지 않은 동안만 메모리에 둔다(첫 변경에 현재 비밀번호가 필요하다). */
private class PendingTemporary(val password: String)

private const val PASSWORD_PATH = "/api/v1/staff/me/password"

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

    /** 비밀번호를 바꾸기 전에는 들어간 것으로 보지 않는다(앱 화면이 다시 만들어져도 변경 화면을 건너뛰지 않는다). */
    override val storeName: String? get() = if (pending != null) null else sessions.session?.storeName

    @Volatile
    private var pending: PendingTemporary? = null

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
        // 임시 비밀번호로 들어왔으면 비밀번호를 바꿀 때까지 저장하지 않는다. 서버는 다른 요청을 막지 않으므로 앱이 막는다.
        val temporary = response.staff?.temporaryPassword == true
        pending = if (temporary) PendingTemporary(password) else null
        // 토큰 갱신이 진행 중이면 기다릴 수 있으므로 메인 스레드에서 하지 않는다.
        withContext(io) { sessions.start(session, persist = !temporary) }
        return Result.success(LoginResult.Success(firstLogin = temporary))
    }

    private fun StaffLoginResponse.toSession(): StaffSession? {
        val store = stores?.firstOrNull() ?: return null
        return StaffSession(
            accessToken = accessToken ?: return null,
            refreshToken = refreshToken ?: return null,
            staffName = staff?.name.orEmpty(),
            storeId = store.storeId ?: return null,
            storeName = store.name ?: return null,
            role = staff?.role,
        )
    }

    private fun rejection(error: Throwable?): Result<LoginResult> {
        val rejected = error as? ApiException.Rejected
        return when (rejected?.code) {
            ApiCode.WRONG_CREDENTIALS -> Result.success(LoginResult.Rejected)
            ApiCode.ACCOUNT_UNUSABLE -> Result.success(LoginResult.Unusable)
            ApiCode.LOGIN_LOCKED -> Result.success(
                LoginResult.Locked(rejected.data?.get("retryAfterSeconds")?.asInt ?: DEFAULT_LOCK_SECONDS),
            )
            else -> Result.failure(error ?: IllegalStateException("로그인 실패"))
        }
    }

    override suspend fun changePassword(newPassword: String): Result<PasswordChangeResult> {
        val temporary = pending ?: return Result.failure(IllegalStateException("임시 비밀번호로 로그인한 상태가 아니다"))
        // 맞는 현재 비밀번호를 방금 입력했으므로 틀렸다는 답은 서버가 다른 값을 가졌다는 뜻이다. 바뀐 것으로 보지 않는다.
        return change(temporary.password, newPassword).mapCatching {
            if (it == PasswordChangeResult.WrongCurrent) error("현재 비밀번호가 맞지 않다") else it
        }
    }

    override suspend fun changePasswordWithCurrent(
        currentPassword: String,
        newPassword: String,
    ): Result<PasswordChangeResult> = change(currentPassword, newPassword)

    /**
     * 비밀번호 변경(B10 · B11). 성공하면 서버가 갱신 토큰을 모두 폐기하므로 이 태블릿도 로그아웃하고,
     * 새 비밀번호로 다시 로그인하게 한다.
     */
    private suspend fun change(current: String, new: String): Result<PasswordChangeResult> = signing.withLock {
        var result = sendChange(current, new)
        // 접근 토큰(60분)이 끝났으면 한 번 갱신하고 다시 보낸다.
        if ((result.exceptionOrNull() as? ApiException.Rejected)?.code == ApiCode.UNAUTHORIZED &&
            withContext(io) { sessions.renew() }
        ) {
            result = sendChange(current, new)
        }
        if (result.isSuccess) {
            signOut()
            return@withLock Result.success(PasswordChangeResult.ChangedSignedOut)
        }
        val rejected = result.exceptionOrNull() as? ApiException.Rejected
        when (rejected?.code) {
            ApiCode.PASSWORD_WRONG_CURRENT -> Result.success(PasswordChangeResult.WrongCurrent)
            ApiCode.PASSWORD_SAME -> Result.success(PasswordChangeResult.SameAsCurrent)
            ApiCode.PASSWORD_LOCKED -> Result.success(
                PasswordChangeResult.Locked(rejected.data?.get("retryAfterSeconds")?.asInt ?: DEFAULT_LOCK_SECONDS),
            )
            else -> Result.failure(result.exceptionOrNull() ?: IllegalStateException("비밀번호 변경 실패"))
        }
    }

    private suspend fun sendChange(current: String, new: String) = api.send<Unit>(
        method = HttpMethod.POST,
        path = PASSWORD_PATH,
        type = Unit::class.java,
        body = mapOf("currentPassword" to current, "newPassword" to new),
    )

    override suspend fun verifySession() {
        withContext(io) { sessions.renew() }
    }

    /** 서버에 알리지 못해도 이 태블릿의 로그인은 지운다. */
    override suspend fun logout() = signing.withLock { signOut() }

    private suspend fun signOut() {
        pending = null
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
