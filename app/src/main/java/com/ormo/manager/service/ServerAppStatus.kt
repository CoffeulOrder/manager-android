package com.ormo.manager.service

import com.ormo.manager.network.ApiClient
import com.ormo.manager.network.HttpMethod
import java.time.OffsetDateTime

/** B25 응답 */
private data class AppStatusResponse(
    val maintenance: MaintenanceDto?,
    val version: VersionDto?,
    val serverTime: OffsetDateTime?,
) {
    data class MaintenanceDto(val active: Boolean?, val message: String?, val endsAt: OffsetDateTime?)

    data class VersionDto(val updateRequired: Boolean?, val url: String?)
}

private const val CHECK_MILLIS = 60_000L

/** 점검 중에는 끝난 것을 빨리 알아채도록 더 자주 묻는다. */
private const val CHECK_WHILE_MAINTENANCE_MILLIS = 30_000L

/**
 * 서버 점검과 필수 업데이트를 묻는다(B25). 로그인하지 않아도 부를 수 있다.
 *
 * 서버는 점검 중에도 다른 API를 막지 않으므로 호출을 멈추는 것은 앱이 한다. 묻지 못했으면(서버가 내려감 ·
 * 이 API가 없는 옛 서버) 알던 상태를 바꾸지 않는다.
 *
 * 선택 업데이트는 서버에 없다.
 *
 * @param version 지금 설치된 앱 버전(예: "1.0")
 */
class ServerAppStatus(
    private val api: ApiClient,
    private val version: String,
    private val target: InMemoryServiceStatusSource,
    private val clock: () -> Long = System::currentTimeMillis,
) {

    /** 다음에 물을 때까지의 시간 */
    val nextCheckMillis: Long
        get() = if (target.status.value.maintenance != null) CHECK_WHILE_MAINTENANCE_MILLIS else CHECK_MILLIS

    /** @return 상태를 받았으면 true */
    suspend fun check(): Boolean {
        val data = api.send<AppStatusResponse>(
            method = HttpMethod.GET,
            path = "/api/v1/app/status",
            type = AppStatusResponse::class.java,
            query = mapOf("app" to "STAFF", "platform" to "ANDROID", "version" to version),
            authorized = false,
        ).getOrNull()?.data ?: return false
        val maintenance = data.maintenance ?: return false

        target.update { status ->
            status.copy(
                maintenance = if (maintenance.active == true) {
                    Maintenance(
                        until = remainingUntil(maintenance.endsAt, data.serverTime),
                        message = maintenance.message?.takeIf { it.isNotBlank() },
                    )
                } else {
                    null
                },
                update = data.version?.takeIf { it.updateRequired == true }?.let {
                    AppUpdate(required = true, url = it.url?.takeIf { url -> url.startsWith("https://") })
                },
            )
        }
        return true
    }

    /**
     * 끝나는 시각을 태블릿 시계 기준으로 바꾼다. 예정 시각이 지났는데 점검이 이어지면 시각을 보이지 않는다.
     */
    private fun remainingUntil(endsAt: OffsetDateTime?, serverTime: OffsetDateTime?): Long? {
        if (endsAt == null || serverTime == null) return null
        val remaining = endsAt.toInstant().toEpochMilli() - serverTime.toInstant().toEpochMilli()
        return if (remaining > 0) clock() + remaining else null
    }
}
