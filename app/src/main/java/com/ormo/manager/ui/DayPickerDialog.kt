package com.ormo.manager.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.ormo.manager.R
import com.ormo.manager.ui.theme.OrmoColors
import com.ormo.manager.ui.theme.OrmoType
import java.time.LocalDate
import java.time.YearMonth

/**
 * 날짜 선택 창(주문 내역). 한 달 달력이며 오늘 뒤의 날은 흐리게 보이고 누를 수 없다.
 * 날을 누르면 바로 고르고 닫힌다.
 */
@Composable
internal fun DayPickerDialog(
    selected: LocalDate,
    today: LocalDate,
    onPick: (LocalDate) -> Unit,
    onDismiss: () -> Unit,
) {
    var month by remember { mutableStateOf(YearMonth.from(selected)) }
    val thisMonth = YearMonth.from(today)
    val weekdays = stringArrayResource(R.array.weekdays_from_monday)
    val sundayFirst = listOf(weekdays[6]) + weekdays.take(6)
    // 1일 앞의 빈 칸 수 (일요일 = 0)
    val leading = month.atDay(1).dayOfWeek.value % 7
    val cells: List<LocalDate?> = List(leading) { null } + (1..month.lengthOfMonth()).map(month::atDay)

    DialogSurface(width = 560.dp, onDismiss = onDismiss) {
        Column(
            verticalArrangement = Arrangement.spacedBy(24.dp),
            modifier = Modifier.padding(start = 24.dp, end = 24.dp, top = 32.dp, bottom = 24.dp),
        ) {
            Text(stringResource(R.string.history_pick_date), style = OrmoType.TitleBold, color = OrmoColors.TextStrong)

            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.height(40.dp)) {
                    Text(
                        stringResource(R.string.sales_date_month, month.year, month.monthValue),
                        style = OrmoType.BodyLgSemibold,
                        color = OrmoColors.TextPrimary,
                        modifier = Modifier.weight(1f),
                    )
                    StepButton(
                        next = false,
                        enabled = true,
                        label = stringResource(R.string.sales_previous),
                        filled = false,
                    ) { month = month.minusMonths(1) }
                    Spacer(Modifier.width(4.dp))
                    StepButton(
                        next = true,
                        enabled = month.isBefore(thisMonth),
                        label = stringResource(R.string.sales_next),
                        filled = false,
                    ) { month = month.plusMonths(1) }
                }
                Row(Modifier.height(40.dp)) {
                    sundayFirst.forEach {
                        Box(contentAlignment = Alignment.Center, modifier = Modifier.weight(1f).height(40.dp)) {
                            Text(
                                it,
                                style = OrmoType.BodySmRegular,
                                color = OrmoColors.TextTertiary,
                                textAlign = TextAlign.Center,
                            )
                        }
                    }
                }
                cells.chunked(7).forEach { week ->
                    Row(Modifier.fillMaxWidth()) {
                        for (column in 0 until 7) {
                            val day = week.getOrNull(column)
                            val allowed = day != null && !day.isAfter(today)
                            val isSelected = day == selected
                            Box(
                                contentAlignment = Alignment.Center,
                                modifier = Modifier
                                    .weight(1f)
                                    .height(52.dp)
                                    .padding(horizontal = 2.dp)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(if (isSelected) OrmoColors.FillBrandWeak else Color.Transparent)
                                    .clickable(enabled = allowed, role = Role.Button) { onPick(day!!) },
                            ) {
                                if (day != null) {
                                    Text(
                                        "${day.dayOfMonth}",
                                        style = if (isSelected) OrmoType.BodyMdSemibold else OrmoType.BodyMdRegular,
                                        color = when {
                                            isSelected -> OrmoColors.TextBrand
                                            allowed -> OrmoColors.TextPrimary
                                            else -> OrmoColors.Placeholder
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
            }

            ActionButton(
                text = stringResource(R.string.dialog_close),
                tone = ButtonTone.NEUTRAL_WEAK,
                onClick = onDismiss,
                height = 56.dp,
                radius = 16.dp,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}
