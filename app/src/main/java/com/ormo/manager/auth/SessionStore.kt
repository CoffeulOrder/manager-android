package com.ormo.manager.auth

/** 로그인한 직원 계정과 이 태블릿의 매장. 비밀번호는 담지 않는다. */
data class StaffSession(
    val accessToken: String,
    val refreshToken: String,
    val staffName: String,
    val storeId: Long,
    val storeName: String,
    /** `OWNER` · `STAFF`. 예전에 저장한 로그인에는 없다. */
    val role: String? = null,
)

/** 앱을 껐다 켜도 로그인이 유지되도록 [StaffSession]을 보관한다. */
interface SessionStore {
    fun load(): StaffSession?

    fun save(session: StaffSession)

    fun clear()
}

/** 시험용: 메모리에만 둔다. */
class InMemorySessionStore(private var session: StaffSession? = null) : SessionStore {
    override fun load(): StaffSession? = session

    override fun save(session: StaffSession) {
        this.session = session
    }

    override fun clear() {
        session = null
    }
}
