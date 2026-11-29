package com.ormo.manager.data

/** 서버가 아는 영업 상태. 잠시 중지의 시각과 사유는 서버에 아직 없다(B14). */
enum class RemoteStoreStatus { OPEN, PAUSED, CLOSED }

/** 이 태블릿 매장의 영업 상태를 서버에 묻고 바꾼다. 실패는 [Result.failure] */
interface StoreGateway {
    suspend fun fetchStatus(): Result<RemoteStoreStatus>

    suspend fun changeStatus(to: RemoteStoreStatus): Result<Unit>
}
