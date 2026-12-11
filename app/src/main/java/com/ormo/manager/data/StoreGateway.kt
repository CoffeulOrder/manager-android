package com.ormo.manager.data

import com.ormo.manager.domain.PauseReason

/** 서버가 아는 영업 상태 */
enum class RemoteStoreStatus { OPEN, PAUSED, CLOSED }

/**
 * @param pauseUntil 잠시 중지가 끝나는 시각. null이면 직접 열 때까지
 * @param tracksPause 서버가 중지의 시각 · 사유를 관리한다(B14). 아니면 이 태블릿이 아는 값을 유지한다.
 */
data class RemoteStore(
    val status: RemoteStoreStatus,
    val pauseUntil: Long? = null,
    val pauseReason: PauseReason? = null,
    val tracksPause: Boolean = false,
)

/** 이 태블릿 매장의 영업 상태를 서버에 묻고 바꾼다. 실패는 [Result.failure] */
interface StoreGateway {
    suspend fun fetchStatus(): Result<RemoteStore>

    /**
     * @param pauseMinutes · pauseReason [RemoteStoreStatus.PAUSED]일 때만 쓴다.
     * @return 서버가 저장한 상태
     */
    suspend fun changeStatus(
        to: RemoteStoreStatus,
        pauseMinutes: Int? = null,
        pauseReason: PauseReason? = null,
    ): Result<RemoteStore>
}
