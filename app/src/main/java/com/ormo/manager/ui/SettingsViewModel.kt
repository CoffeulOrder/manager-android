package com.ormo.manager.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.ormo.manager.data.PickupHoldDay
import com.ormo.manager.data.PickupHoldGateway
import com.ormo.manager.data.PickupHoldSettings
import com.ormo.manager.domain.BusinessHours
import com.ormo.manager.domain.DEFAULT_BUSINESS_HOURS
import com.ormo.manager.domain.isValid
import com.ormo.manager.network.ApiException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class PickupHoldState(
    val settings: PickupHoldSettings? = null,
    val loading: Boolean = false,
    val saving: Boolean = false,
    val ownerOnly: Boolean = false,
    val failed: Boolean = false,
    val serverMessage: String? = null,
)

class SettingsViewModel(private val pickupHoldGateway: PickupHoldGateway? = null) : ViewModel() {

    private val hours = MutableStateFlow(DEFAULT_BUSINESS_HOURS)
    val businessHours: StateFlow<BusinessHours> = hours.asStateFlow()

    fun saveBusinessHours(new: BusinessHours) {
        if (new.isValid()) hours.value = new
    }

    val supportsPickupHold: Boolean get() = pickupHoldGateway != null
    private val holdState = MutableStateFlow(PickupHoldState())
    val pickupHold: StateFlow<PickupHoldState> = holdState.asStateFlow()
    private var loadJob: Job? = null
    private var saveJob: Job? = null

    fun resetPickupHold() {
        loadJob?.cancel()
        saveJob?.cancel()
        holdState.value = PickupHoldState()
    }

    fun loadPickupHold() {
        val gateway = pickupHoldGateway ?: return
        if (holdState.value.saving) return
        loadJob?.cancel()
        holdState.value = PickupHoldState(loading = true)
        loadJob = viewModelScope.launch {
            gateway.load().fold(
                onSuccess = { holdState.value = PickupHoldState(settings = it) },
                onFailure = { holdState.value = failure(it) },
            )
        }
    }

    fun savePickupHold(minutes: Int, days: List<PickupHoldDay>, holiday: PickupHoldDay?, onSaved: () -> Unit) {
        val gateway = pickupHoldGateway ?: return
        val current = holdState.value
        val settings = current.settings ?: return
        if (current.saving) return
        holdState.value = PickupHoldState(settings = settings, saving = true)
        saveJob = viewModelScope.launch {
            gateway.save(minutes, days, holiday).fold(
                onSuccess = {
                    holdState.value = PickupHoldState(settings = it)
                    onSaved()
                },
                onFailure = { holdState.value = failure(it, settings) },
            )
        }
    }

    private fun failure(error: Throwable, settings: PickupHoldSettings? = null): PickupHoldState {
        val rejected = error as? ApiException.Rejected
        return PickupHoldState(
            settings = settings,
            ownerOnly = settings != null && rejected?.httpStatus == 403,
            failed = true,
            serverMessage = rejected?.takeIf { it.httpStatus == 400 || it.httpStatus == 409 }
                ?.serverMessage?.takeIf { it.isNotBlank() },
        )
    }
}
