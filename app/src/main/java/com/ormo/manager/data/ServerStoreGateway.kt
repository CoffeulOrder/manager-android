package com.ormo.manager.data

import com.google.gson.JsonObject
import com.google.gson.reflect.TypeToken
import com.ormo.manager.domain.PauseReason
import com.ormo.manager.network.ApiClient
import com.ormo.manager.network.HttpMethod
import java.time.OffsetDateTime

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

    override suspend fun fetchStatus(): Result<RemoteStore> {
        val id = storeId() ?: return signedOut()
        return api.send<List<JsonObject?>>(
            method = HttpMethod.GET,
            path = "/api/v1/staff/stores",
            type = object : TypeToken<List<JsonObject?>>() {}.type,
        ).mapCatching { response ->
            val store = response.data.firstOrNull { it?.text("storeId") == id.toString() }
            val status = RemoteStoreStatus.entries.firstOrNull { it.name == store?.text("status") }
            if (store == null || status == null) error("매장 목록에 이 매장의 영업 상태가 없다")
            remoteStore(store, status)
        }
    }

    /**
     * 마감도 `force` 없이 보낸다. 앱은 접수 대기를 먼저 취소하고, 제조 중 · 픽업 대기가 남으면 마감하지 않는다.
     * 화면에 없는 주문이 서버에 남아 있으면 서버가 막는다(ST002).
     */
    override suspend fun changeStatus(
        to: RemoteStoreStatus,
        pauseMinutes: Int?,
        pauseReason: PauseReason?,
    ): Result<RemoteStore> {
        val id = storeId() ?: return signedOut()
        val body = buildMap<String, Any> {
            put("status", to.name)
            put("force", false)
            // 옛 서버는 모르는 값을 무시한다.
            if (to == RemoteStoreStatus.PAUSED) {
                pauseMinutes?.let { put("pauseMinutes", it) }
                pauseReason?.let { put("pauseReason", it.name) }
            }
        }
        return api.send<JsonObject>(
            method = HttpMethod.PATCH,
            path = "/api/v1/staff/stores/$id/status",
            type = JsonObject::class.java,
            body = body,
        ).map { remoteStore(it.data, to) }
    }

    /** 새 서버는 값이 없어도 `pauseReason` 항목을 보낸다. */
    private fun remoteStore(json: JsonObject, status: RemoteStoreStatus) = RemoteStore(
        status = status,
        pauseUntil = json.text("pauseUntil")?.let {
            runCatching { OffsetDateTime.parse(it).toInstant().toEpochMilli() }.getOrNull()
        },
        pauseReason = PauseReason.entries.firstOrNull { it.name == json.text("pauseReason") },
        tracksPause = json.has("pauseReason"),
    )

    private fun JsonObject.text(name: String): String? = get(name)?.takeIf { it.isJsonPrimitive }?.asString

    private fun <T> signedOut(): Result<T> = Result.failure(IllegalStateException("로그인한 매장이 없다"))
}
