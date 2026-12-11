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
    /** 서버가 공휴일 영업시간을 저장할 수 있다(B16). */
    val holidaySupported: Boolean = false,
    /** 저장한 적이 없으면 null */
    val holiday: PickupHoldDay? = null,
)

/** 공휴일 줄의 [PickupHoldDay.dayOfWeek] */
const val HOLIDAY_DAY_OF_WEEK = 0

class PickupHoldGateway(private val api: ApiClient, private val storeId: () -> Long?) {
    private data class Update(val holdMinutes: Int, val days: List<PickupHoldDay>, val holiday: Holiday?)

    private data class Holiday(
        val openTime: String?,
        val closeTime: String?,
        val lastOrderTime: String?,
        val closed: Boolean,
    )

    private data class Response(
        val holdMinutes: Int?,
        val minHoldMinutes: Int?,
        val maxHoldMinutes: Int?,
        val days: List<Day?>?,
        val holidaySupported: Boolean?,
        val holiday: Day?,
    )

    private data class Day(
        val dayOfWeek: Int?,
        val openTime: String?,
        val closeTime: String?,
        val lastOrderTime: String?,
        val closed: Boolean?,
    )

    suspend fun load(): Result<PickupHoldSettings> = request(HttpMethod.GET)

    /** @param holiday null이면 서버의 공휴일 값을 그대로 둔다. */
    suspend fun save(
        holdMinutes: Int,
        days: List<PickupHoldDay>,
        holiday: PickupHoldDay? = null,
    ): Result<PickupHoldSettings> = request(
        HttpMethod.PATCH,
        Update(holdMinutes, days, holiday?.let { Holiday(it.openTime, it.closeTime, it.lastOrderTime, it.closed) }),
    )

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
            val holiday = data.holiday?.let { day ->
                val closed = day.closed ?: throw ApiException.Unreadable(result.status)
                PickupHoldDay(HOLIDAY_DAY_OF_WEEK, day.openTime, day.closeTime, day.lastOrderTime, closed)
            }
            PickupHoldSettings(hold, minimum, data.maxHoldMinutes, days, data.holidaySupported == true, holiday)
        }
    }
}
