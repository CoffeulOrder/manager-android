package com.ormo.manager.data

import com.google.gson.reflect.TypeToken
import com.ormo.manager.network.ApiClient
import com.ormo.manager.network.HttpMethod

/** MS-7 응답의 항목 */
private data class StaffStoreResponse(val storeId: Long?, val status: String?)

/**
 * 영업 상태의 서버 구현(MS-7 · MS-8).
 *
 * @param api 접근 토큰을 붙이고 만료되면 갱신하는 클라이언트
 * @param storeId 로그인한 매장. 로그인하지 않았으면 null
 */
class ServerStoreGateway(
    private val api: ApiClient,
    private val storeId: () -> Long?,
) : StoreGateway {

    override suspend fun fetchStatus(): Result<RemoteStoreStatus> {
        val id = storeId() ?: return signedOut()
        return api.send<List<StaffStoreResponse?>>(
            method = HttpMethod.GET,
            path = "/api/v1/staff/stores",
            type = object : TypeToken<List<StaffStoreResponse?>>() {}.type,
        ).mapCatching { response ->
            val status = response.data.firstOrNull { it?.storeId == id }?.status
            RemoteStoreStatus.entries.firstOrNull { it.name == status }
                ?: error("매장 목록에 이 매장의 영업 상태가 없다")
        }
    }

    /**
     * 마감도 `force` 없이 보낸다. 앱은 접수 대기를 먼저 취소하고, 제조 중 · 픽업 대기가 남으면 마감하지 않는다.
     * 화면에 없는 주문이 서버에 남아 있으면 서버가 막는다(ST002).
     */
    override suspend fun changeStatus(to: RemoteStoreStatus): Result<Unit> {
        val id = storeId() ?: return signedOut()
        return api.send<Unit>(
            method = HttpMethod.PATCH,
            path = "/api/v1/staff/stores/$id/status",
            type = Unit::class.java,
            body = mapOf("status" to to.name, "force" to false),
        ).map { }
    }

    private fun <T> signedOut(): Result<T> = Result.failure(IllegalStateException("로그인한 매장이 없다"))
}
