package com.ormo.manager.ui

import com.ormo.manager.data.InMemorySalesSource
import com.ormo.manager.data.PinProofRequired
import com.ormo.manager.data.SalesSource
import com.ormo.manager.domain.DaySales
import java.time.LocalDate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SalesViewModelTest {

    private val today = LocalDate.of(2026, 11, 27)
    private val source = InMemorySalesSource()

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun failure_isShownInsteadOfZeros_andRetryLoadsTheSamePeriod() {
        val vm = SalesViewModel(source)
        val dates = listOf(today.minusDays(7), today.minusDays(6))
        source.failing = true

        vm.load(dates, today)
        assertEquals(SalesLoad.Failed, vm.uiState.value)

        source.failing = false
        vm.retry()

        val loaded = vm.uiState.value as SalesLoad.Loaded
        assertEquals(dates, loaded.dates)
        assertEquals(dates, loaded.days.map { it.date })
    }

    @Test
    fun missingProof_isNotAPlainFailure_andRetryLoadsOnceItIsBack() {
        var proofReady = false
        val source = object : SalesSource {
            override suspend fun load(dates: List<LocalDate>, today: LocalDate): Result<List<DaySales>> =
                if (proofReady) Result.success(dates.map { DaySales(it) }) else Result.failure(PinProofRequired())
        }
        val vm = SalesViewModel(source)
        val dates = listOf(today)

        vm.load(dates, today)
        assertEquals(SalesLoad.PinRequired, vm.uiState.value)

        proofReady = true
        vm.retry()
        assertEquals(SalesLoad.Loaded(dates, listOf(DaySales(today))), vm.uiState.value)
    }
}
