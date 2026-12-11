package com.ormo.manager.data

import com.ormo.manager.domain.DaySales
import com.ormo.manager.domain.MenuSale
import com.ormo.manager.network.ApiClient
import com.ormo.manager.network.ApiCode
import com.ormo.manager.network.ApiException
import com.ormo.manager.network.HttpMethod
import java.time.DayOfWeek
import java.time.LocalDate

/** 매출 조회. 백엔드를 붙일 때 이 인터페이스를 구현한다. 받지 못하면 [Result.failure]. */
interface SalesSource {
    /** [dates] 순서대로 하루 매출을 돌려준다. */
    suspend fun load(dates: List<LocalDate>, today: LocalDate): Result<List<DaySales>>
}

/** 2차 비밀번호 증명이 없거나 끝났거나 서버가 받아주지 않았다. 다시 확인하면 된다. */
class PinProofRequired : IllegalStateException("2차 비밀번호를 다시 확인해야 한다")

/** 매출 조회 응답(B24, BE `GET /api/v1/staff/stores/{storeId}/sales`). 값은 서버가 빠뜨릴 수 있다. */
internal data class SalesReport(
    val days: List<ReportDay?>?,
    val topMenus: List<ReportMenu?>?,
)

internal data class ReportDay(val date: LocalDate?, val hours: List<ReportHour?>?)

internal data class ReportHour(
    val hour: Int?,
    val grossAmount: Long?,
    val orderCount: Long?,
    val refundedAmount: Long?,
    val refundedOrderCount: Long?,
)

internal data class ReportMenu(val name: String?, val quantity: Long?, val lineAmount: Long?)

private fun Long?.toCount(): Int = (this ?: 0L).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()

/**
 * 서버 응답을 [dates] 순서의 하루 매출로 바꾼다. 응답에 없는 날은 빈 날이다.
 *
 * - 금액은 결제 승인일 기준의 총액이고, 환불은 승인일에 따로 센다(환불한 날이 아니다).
 * - 환불 건수는 환불된 주문 수다(환불 거래 수가 아니다).
 * - 인기 메뉴는 서버가 조회 기간 전체에 대해서만 주므로 마지막 날에 붙인다. 기간 합계의 인기 메뉴는 그대로 나온다.
 */
internal fun SalesReport.toDaySales(dates: List<LocalDate>): List<DaySales> {
    val byDate = days.orEmpty().filterNotNull().filter { it.date != null }.associateBy { it.date!! }
    val menus = topMenus.orEmpty().filterNotNull().mapNotNull { menu ->
        menu.name?.let { MenuSale(it, menu.quantity.toCount(), menu.lineAmount.toCount()) }
    }
    return dates.mapIndexed { index, date ->
        val hours = byDate[date]?.hours.orEmpty().filterNotNull().filter { it.hour in 0..23 }
        DaySales(
            date = date,
            hourly = hours.groupBy { it.hour!! }
                .mapValues { (_, list) -> list.sumOf { it.grossAmount.toCount() } }
                .filterValues { it > 0 },
            orderCount = hours.sumOf { it.orderCount.toCount() },
            refundCount = hours.sumOf { it.refundedOrderCount.toCount() },
            refundAmount = hours.sumOf { it.refundedAmount.toCount() },
            menus = if (index == dates.lastIndex) menus else emptyList(),
        )
    }
}

/**
 * 서버의 매출 조회. 일간 · 주간(월~일) · 월간 중 [dates]의 모양에 맞는 것으로 한 번에 불러온다.
 * 2차 비밀번호를 확인해 받은 증명([proof])이 있어야 하고, 없거나 끝났으면 [PinProofRequired]로 실패한다.
 *
 * @param api 접근 토큰을 붙이고 만료되면 갱신하는 클라이언트
 */
class ServerSalesSource(
    private val api: ApiClient,
    private val storeId: () -> Long?,
    private val proof: () -> String?,
) : SalesSource {

    override suspend fun load(dates: List<LocalDate>, today: LocalDate): Result<List<DaySales>> {
        val id = storeId() ?: return Result.failure(IllegalStateException("로그인한 매장이 없다"))
        val period = periodOf(dates) ?: return Result.failure(IllegalArgumentException("지원하지 않는 기간이다"))
        val held = proof() ?: return Result.failure(PinProofRequired())
        val result = api.send<SalesReport>(
            method = HttpMethod.GET,
            path = "/api/v1/staff/stores/$id/sales",
            type = SalesReport::class.java,
            query = mapOf("period" to period, "date" to dates.first().toString()),
            headers = mapOf(PROOF_HEADER to held),
        )
        result.getOrNull()?.data?.let { return Result.success(it.toDaySales(dates)) }
        val error = result.exceptionOrNull()
        // 서버가 증명을 받아주지 않았다(만료 · 번호가 바뀜). 다시 확인하게 한다.
        if ((error as? ApiException.Rejected)?.code == ApiCode.PIN_PROOF_INVALID) {
            return Result.failure(PinProofRequired())
        }
        return Result.failure(error ?: IllegalStateException("매출 조회 실패"))
    }

    /** 하루, 월~일 7일, 한 달 전체. 그 밖의 모양은 서버에 물을 수 없다. */
    private fun periodOf(dates: List<LocalDate>): String? {
        val first = dates.firstOrNull() ?: return null
        return when {
            dates.size == 1 -> "DAY"
            dates.size == 7 && first.dayOfWeek == DayOfWeek.MONDAY -> "WEEK"
            first.dayOfMonth == 1 && dates.size == first.lengthOfMonth() -> "MONTH"
            else -> null
        }
    }

    private companion object {
        const val PROOF_HEADER = "X-Store-Pin-Proof"
    }
}

/**
 * 서버 연동 전: 지난 날짜는 예시 값([MockSales]), 오늘은 빈 값이다(화면이 앱 안의 주문으로 채운다).
 * [failing]은 개발 빌드의 화면 확인용이다.
 */
class InMemorySalesSource(var failing: Boolean = false) : SalesSource {

    override suspend fun load(dates: List<LocalDate>, today: LocalDate): Result<List<DaySales>> =
        if (failing) {
            Result.failure(IllegalStateException("sales unavailable"))
        } else {
            Result.success(dates.map { MockSales.of(it, today) })
        }
}
