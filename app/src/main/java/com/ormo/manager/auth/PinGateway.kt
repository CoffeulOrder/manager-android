package com.ormo.manager.auth

import com.ormo.manager.network.ApiClient
import com.ormo.manager.network.ApiCode
import com.ormo.manager.network.ApiException
import com.ormo.manager.network.HttpMethod
import java.time.OffsetDateTime

/** 2차 비밀번호를 확인한 서버의 답 */
sealed interface PinVerification {
    data object Verified : PinVerification

    /** 틀렸다. 서버는 횟수를 세지 않는다. */
    data object Wrong : PinVerification

    /** 매장에 아직 정한 2차 비밀번호가 없다. */
    data object NotSet : PinVerification
}

/** 2차 비밀번호를 정하거나 바꾼 서버의 답 */
sealed interface PinSave {
    data object Saved : PinSave

    /** 이 계정은 정할 수 없다(사장님만 정한다). */
    data object NotAllowed : PinSave
}

/**
 * 매장 공용 2차 비밀번호(B12). 사장님이 정하고, 사장님과 그 매장 직원이 같은 번호를 쓴다.
 * 실패(Result.failure)는 통신 오류처럼 답을 받지 못한 경우다.
 */
interface PinGateway {
    /** 이 계정이 2차 비밀번호를 정하거나 바꿀 수 있는지. 직원은 사장님이 정한 것을 쓴다. */
    val canSet: Boolean get() = true

    /** 매장에 2차 비밀번호가 정해져 있는지 */
    suspend fun isSet(): Result<Boolean>

    /** 번호가 맞는지 확인한다. 맞으면 매출을 열고 메뉴를 고칠 수 있는 증명을 받아 둔다. */
    suspend fun verify(pin: String): Result<PinVerification>

    /** 처음 정하거나 바꾼다(지금 번호를 묻는 것은 화면의 일이다). */
    suspend fun save(pin: String): Result<PinSave>

    /** 매출 API에 보낼 증명. 없거나 끝났으면 null(다시 확인해야 한다). */
    fun currentProof(): String? = null

    /** 메뉴 추가·수정·삭제에 보낼 증명. 없거나 끝났으면 null */
    fun menuProof(): String? = null

    /** 로그아웃: 받아 둔 증명을 버린다. */
    fun clear() {}
}

/** 서버 연동 전: 이 앱 안에서만 기억한다. 앱을 끄면 사라진다. */
class LocalPinGateway : PinGateway {
    private var pin: String? = null

    override suspend fun isSet(): Result<Boolean> = Result.success(pin != null)

    override suspend fun verify(pin: String): Result<PinVerification> = Result.success(
        when {
            this.pin == null -> PinVerification.NotSet
            this.pin == pin -> PinVerification.Verified
            else -> PinVerification.Wrong
        },
    )

    override suspend fun save(pin: String): Result<PinSave> {
        this.pin = pin
        return Result.success(PinSave.Saved)
    }
}

private data class PinStatusResponse(val configured: Boolean?)

private data class ProofResponse(val proof: String?, val expiresAt: OffsetDateTime?)

private const val STAFF_ROLE = "STAFF"
private const val SALES_SCOPE = "SALES"
private const val MENU_SCOPE = "MENU_WRITE"

/**
 * 서버의 매장 공용 2차 비밀번호. 증명(10분)은 메모리에만 두고 디스크에 저장하지 않는다.
 *
 * @param api 접근 토큰을 붙이고 만료되면 갱신하는 클라이언트
 * @param role 로그인한 계정의 역할. 모르면(예전에 저장한 로그인) null
 */
class ServerPinGateway(
    private val api: ApiClient,
    private val storeId: () -> Long?,
    private val role: () -> String?,
    private val clock: () -> Long = System::currentTimeMillis,
) : PinGateway {

    private data class Held(val storeId: Long, val proof: String, val expiresAt: Long)

    @Volatile
    private var held: Held? = null

    @Volatile
    private var heldMenu: Held? = null

    /** 직원 계정이 아니면 정해 볼 수 있다. 역할을 모를 때는 시도하고 서버가 막으면 안내한다. */
    override val canSet: Boolean get() = role() != STAFF_ROLE

    override fun currentProof(): String? = usable(held)

    override fun menuProof(): String? = usable(heldMenu)

    private fun usable(current: Held?): String? {
        if (current == null) return null
        return current.proof.takeIf { current.storeId == storeId() && clock() < current.expiresAt }
    }

    override suspend fun isSet(): Result<Boolean> {
        val id = storeId() ?: return signedOut()
        return api.send<PinStatusResponse>(
            method = HttpMethod.GET,
            path = pinPath(id),
            type = PinStatusResponse::class.java,
        ).mapCatching { it.data.configured ?: error("설정 여부가 없다") }
    }

    override suspend fun verify(pin: String): Result<PinVerification> {
        val id = storeId() ?: return signedOut()
        val result = requestProof(id, pin, SALES_SCOPE)
        result.getOrNull()?.data?.let { response ->
            held = response.toHeld(id) ?: return Result.failure(IllegalStateException("증명 응답이 비었다"))
            // 증명은 용도마다 따로다. 번호는 남기지 않으므로 메뉴용도 지금 받아 둔다.
            // 못 받으면 메뉴를 저장할 때 다시 묻는다.
            heldMenu = requestProof(id, pin, MENU_SCOPE).getOrNull()?.data?.toHeld(id)
            return Result.success(PinVerification.Verified)
        }
        return when ((result.exceptionOrNull() as? ApiException.Rejected)?.code) {
            ApiCode.PIN_WRONG -> Result.success(PinVerification.Wrong)
            ApiCode.PIN_NOT_SET -> Result.success(PinVerification.NotSet)
            else -> Result.failure(result.exceptionOrNull() ?: IllegalStateException("확인 실패"))
        }
    }

    override suspend fun save(pin: String): Result<PinSave> {
        val id = storeId() ?: return signedOut()
        val result = api.send<PinStatusResponse>(
            method = HttpMethod.PUT,
            path = pinPath(id),
            type = PinStatusResponse::class.java,
            body = mapOf("pin" to pin),
        )
        if (result.isSuccess) {
            // 번호를 바꾸면 서버가 이전 증명을 모두 폐기한다.
            clear()
            return Result.success(PinSave.Saved)
        }
        return when ((result.exceptionOrNull() as? ApiException.Rejected)?.code) {
            ApiCode.STORE_FORBIDDEN -> Result.success(PinSave.NotAllowed)
            else -> Result.failure(result.exceptionOrNull() ?: IllegalStateException("저장 실패"))
        }
    }

    override fun clear() {
        held = null
        heldMenu = null
    }

    private suspend fun requestProof(storeId: Long, pin: String, scope: String) = api.send<ProofResponse>(
        method = HttpMethod.POST,
        path = "${pinPath(storeId)}/proofs",
        type = ProofResponse::class.java,
        body = mapOf("pin" to pin, "scope" to scope),
    )

    private fun ProofResponse.toHeld(storeId: Long): Held? {
        val value = proof ?: return null
        val until = expiresAt ?: return null
        return Held(storeId, value, until.toInstant().toEpochMilli())
    }

    private fun pinPath(storeId: Long) = "/api/v1/staff/stores/$storeId/pin"

    private fun <T> signedOut(): Result<T> = Result.failure(IllegalStateException("로그인한 매장이 없다"))
}
