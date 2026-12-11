package com.ormo.manager.auth

import com.ormo.manager.network.ApiClient
import com.ormo.manager.network.ApiCode
import com.ormo.manager.network.ApiException
import com.ormo.manager.network.HttpMethod
import okhttp3.Authenticator

/** MS-3 응답 */
private data class TokenResponse(val accessToken: String?, val refreshToken: String?)

private const val BEARER = "Bearer "

/**
 * 로그인 상태를 들고 있고, 접근 토큰(60분)이 끝나면 갱신 토큰(30일)으로 바꿔 온다.
 * 갱신 토큰은 한 번 쓰면 바뀌고 옛 것을 다시 쓰면 모두 폐기되므로, 갱신은 한 번에 하나만 한다.
 *
 * @param refreshApi 갱신 요청을 보낼 클라이언트. 자동 갱신([authenticator])이 붙지 않은 것이어야 한다.
 * @param onExpired 갱신 토큰도 쓸 수 없어 다시 로그인해야 할 때. 어느 스레드에서든 불릴 수 있다.
 */
class SessionManager(
    private val store: SessionStore,
    private val refreshApi: ApiClient,
    private val onExpired: () -> Unit = {},
) {

    @Volatile
    var session: StaffSession? = store.load()
        private set

    /** false면 이 로그인은 메모리에만 있다(앱을 끄면 사라진다). */
    @Volatile
    private var persisted = true

    fun accessToken(): String? = session?.accessToken

    /** @param persist false면 저장하지 않는다(임시 비밀번호로 들어와 아직 비밀번호를 바꾸지 않은 로그인). */
    @Synchronized
    fun start(new: StaffSession, persist: Boolean = true) {
        if (persist) store.save(new) else store.clear()
        persisted = persist
        session = new
    }

    /** 저장해 둔 것만 지운다. 로그아웃 답을 기다리다 앱이 꺼져도 로그인된 채 열리지 않게 한다. */
    fun forgetStored() = store.clear()

    @Synchronized
    fun end() {
        store.clear()
        session = null
        persisted = true
    }

    /**
     * 토큰을 새로 받는다. 네트워크를 쓰므로 메인 스레드에서 부르지 않는다.
     *
     * @param usedAccessToken 거절당한 토큰. 그 사이 다른 요청이 이미 바꿨으면 다시 갱신하지 않는다.
     * @param announce false면 만료를 알리지 않는다(로그아웃하는 중).
     * @return 새 토큰으로 다시 보낼 수 있으면 true
     */
    @Synchronized
    fun renew(usedAccessToken: String? = null, announce: Boolean = true): Boolean {
        val current = session ?: return false
        if (usedAccessToken != null && usedAccessToken != current.accessToken) return true
        val result = refreshApi.sendBlocking<TokenResponse>(
            method = HttpMethod.POST,
            path = "/api/v1/auth/refresh",
            type = TokenResponse::class.java,
            body = mapOf("refreshToken" to current.refreshToken),
            authorized = false,
        )
        val tokens = result.getOrNull()?.data
        val access = tokens?.accessToken
        val refresh = tokens?.refreshToken
        if (access != null && refresh != null) {
            start(current.copy(accessToken = access, refreshToken = refresh), persisted)
            return true
        }
        // 통신이 안 된 것은 만료가 아니다. 서버가 못 쓴다고 답했을 때만 로그인을 지운다.
        val error = result.exceptionOrNull() as? ApiException.Rejected
        if (error?.code == ApiCode.REFRESH_INVALID) {
            end()
            if (announce) onExpired()
        }
        return false
    }

    /** 요청이 "다시 로그인해주세요"(401 C002)로 거절되면 토큰을 갱신해 한 번 더 보낸다. */
    fun authenticator(): Authenticator = Authenticator { _, response ->
        val used = response.request.header("Authorization")?.removePrefix(BEARER)
        val expired = response.peekBody(4_096).string().contains("\"${ApiCode.UNAUTHORIZED}\"")
        if (used == null || !expired || response.priorResponse != null || !renew(used)) return@Authenticator null
        val renewed = accessToken() ?: return@Authenticator null
        response.request.newBuilder().header("Authorization", BEARER + renewed).build()
    }
}
