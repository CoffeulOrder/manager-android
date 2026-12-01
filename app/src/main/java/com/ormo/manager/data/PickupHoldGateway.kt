package com.ormo.manager.data

import com.ormo.manager.network.ApiClient
import com.ormo.manager.network.ApiException
import com.ormo.manager.network.HttpMethod

data class PickupHoldDay(
    val dayOfWeek: Int,
    val openTime: String?,
    val closeTime: String?,
    val lastOrderTime: String?,
    val closed: Boolean,
)

data class PickupHoldSettings(
    val holdMinutes: Int,
    val minHoldMinutes: Int,
    val maxHoldMinutes: Int?,
    val days: List<PickupHoldDay>,
)

class PickupHoldGateway(private val api: ApiClient, private val storeId: () -> Long?) {
    private data class Update(val holdMinutes: Int, val days: List<PickupHoldDay>)

    private data class Response(
        val holdMinutes: Int?,
        val minHoldMinutes: Int?,
        val maxHoldMinutes: Int?,
        val days: List<Day?>?,
    )

    private data class Day(
        val dayOfWeek: Int?,
        val openTime: String?,
        val closeTime: String?,
        val lastOrderTime: String?,
        val closed: Boolean?,
    )

    suspend fun load(): Result<PickupHoldSettings> = request(HttpMethod.GET)

    suspend fun save(holdMinutes: Int, days: List<PickupHoldDay>): Result<PickupHoldSettings> =
        request(HttpMethod.PATCH, Update(holdMinutes, days))

    private suspend fun request(method: HttpMethod, update: Update? = null): Result<PickupHoldSettings> {
        val store = storeId() ?: return Result.failure(ApiException.Unreadable(0))
        val response = api.send<Response?>(
            method = method,
            path = "/api/v1/staff/stores/$store/pickup-hold-settings",
            type = Response::class.java,
            body = update,
        )
        if (store != storeId()) return Result.failure(ApiException.Unreadable(0))
        return response.mapCatching { result ->
            val data = result.data ?: throw ApiException.Unreadable(result.status)
            val hold = data.holdMinutes ?: throw ApiException.Unreadable(result.status)
            val minimum = data.minHoldMinutes ?: throw ApiException.Unreadable(result.status)
            val supplied = data.days ?: throw ApiException.Unreadable(result.status)
            val days = supplied.map { day ->
                val weekday = day?.dayOfWeek?.takeIf { it in 1..7 } ?: throw ApiException.Unreadable(result.status)
                val closed = day.closed ?: throw ApiException.Unreadable(result.status)
                PickupHoldDay(weekday, day.openTime, day.closeTime, day.lastOrderTime, closed)
            }
            if (days.distinctBy { it.dayOfWeek }.size != days.size) throw ApiException.Unreadable(result.status)
            PickupHoldSettings(hold, minimum, data.maxHoldMinutes, days)
        }
    }
}
