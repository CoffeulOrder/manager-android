package com.ormo.manager.network

import com.google.gson.JsonObject
import java.io.IOException

/** 입력값 오류 하나 */
data class FieldError(val field: String, val reason: String)

/** 서버 요청이 실패한 이유 */
sealed class ApiException(message: String, cause: Throwable? = null) : IOException(message, cause) {

    /**
     * 서버가 처리하지 않겠다고 답했다. 화면은 [code]로 나눠 처리한다(문구를 조건으로 쓰지 않는다).
     *
     * @param data 일부 오류가 함께 주는 값(예: `currentStatus`, `retryAfterSeconds`)
     */
    class Rejected(
        val httpStatus: Int,
        val code: String,
        val serverMessage: String,
        val data: JsonObject? = null,
        val fieldErrors: List<FieldError> = emptyList(),
    ) : ApiException("$httpStatus $code")

    /** 답을 받지 못했다(연결 실패 · 시간 초과). 처리됐는지 알 수 없다. */
    class Unreachable(cause: Throwable) : ApiException("unreachable", cause)

    /** 약속한 모양이 아닌 답(점검 안내 페이지, 형식이 다른 값 등) */
    class Unreadable(val httpStatus: Int, cause: Throwable? = null) : ApiException("unreadable $httpStatus", cause)
}

/** 서버의 오류 코드 중 앱이 나눠 처리하는 것 */
object ApiCode {
    const val INVALID_INPUT = "C001"
    const val UNAUTHORIZED = "C002"
    const val FORBIDDEN = "C003"
    const val TOO_MANY_REQUESTS = "C005"
    const val CONFLICT = "C007"
    const val WRONG_CREDENTIALS = "AUTH_001"
    const val LOGIN_LOCKED = "AUTH_002"
    const val REFRESH_INVALID = "AUTH_003"
    const val STORE_FORBIDDEN = "AUTH_004"
    const val ACCOUNT_UNUSABLE = "AUTH_005"
    const val ACTIVE_ORDERS_REMAIN = "ST002"
    const val PIN_PROOF_INVALID = "PIN001"
    const val PIN_WRONG = "PIN003"
    const val PIN_NOT_SET = "PIN004"
    const val PASSWORD_WRONG_CURRENT = "STF001"
    const val PASSWORD_RULE = "STF002"
    const val PASSWORD_SAME = "STF003"
    const val PASSWORD_LOCKED = "STF005"
    const val INVALID_TRANSITION = "OD006"
}
