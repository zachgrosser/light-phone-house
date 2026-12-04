package com.zachgrosser.house

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.viewModelScope
import com.thelightphone.sdk.LightScreen
import com.thelightphone.sdk.LightViewModel
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.SimpleLightScreen
import com.thelightphone.sdk.ui.LightBarButton
import com.thelightphone.sdk.ui.LightBottomBar
import com.thelightphone.sdk.ui.LightIcons
import com.thelightphone.sdk.ui.LightScrollView
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.LightTopBar
import com.thelightphone.sdk.ui.LightTopBarCenter
import com.thelightphone.sdk.ui.gridUnitsAsDp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

private const val SEND_AFTER_MILLIS = 1_000L
private const val RECHECK_MILLIS = 2_000L

// Not tied to the screen, so a change still goes out if you tap and leave straight away.
private val sendScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

data class ThermostatState(
    val name: String,
    val loaded: Boolean = false,
    // null if Home Assistant doesn't have it or it's unavailable
    val climate: Climate? = null,
    // What the up and down buttons have set but Home Assistant hasn't confirmed yet.
    val pendingTarget: Double? = null,
    val unit: String? = null,
    val message: String? = null,
) {
    val shownTarget: Double? get() = pendingTarget ?: climate?.target
    val canNudge: Boolean
        get() = climate != null && climate.mode != "off" && !climate.isRange && shownTarget != null
}

class ThermostatViewModel(private val store: HouseStore, private val shortcut: Shortcut) : LightViewModel<Unit>() {

    private val _state = MutableStateFlow(ThermostatState(name = shortcut.name))
    val state: StateFlow<ThermostatState> = _state

    private var api: HomeAssistantApi? = null
    private var sendJob: Job? = null
    private val entityId get() = shortcut.entityId

    init {
        viewModelScope.launch {
            val settings = store.load()
            if (!settings.isConnected) {
                _state.update { it.copy(loaded = true, message = "Connect to Home Assistant in Settings first.") }
                return@launch
            }
            val api = HomeAssistantApi(settings.address!!, settings.token!!)
            this@ThermostatViewModel.api = api
            refresh()
            val climate = _state.value.climate
            if (climate != null && climate.step == null) {
                val unit = api.serverInfo().getOrNull()?.temperatureUnit
                _state.update { it.copy(unit = unit) }
            }
        }
    }

    private suspend fun refresh() {
        val api = api ?: return
        api.states(listOf(entityId)).fold(
            onSuccess = { show(it[entityId]) },
            onFailure = { error -> _state.update { it.copy(loaded = true, message = errorMessage(error)) } },
        )
    }

    private fun show(entity: Entity?) {
        val climate = entity?.climate?.takeIf { entity.state !in UNAVAILABLE_STATES }
        _state.update { it.copy(loaded = true, climate = climate, message = null) }
    }

    fun nudge(up: Boolean) {
        val api = api ?: return
        val current = _state.value
        val climate = current.climate ?: return
        if (!current.canNudge) return
        val target = nudgeTemperature(current.shownTarget!!, up, temperatureStep(climate, current.unit), climate.min, climate.max)
        _state.update { it.copy(pendingTarget = target) }
        sendJob?.cancel()
        sendJob = sendScope.launch {
            delay(SEND_AFTER_MILLIS)
            api.call(setTemperatureCall(entityId, target)).fold(
                onSuccess = {
                    var entity = api.states(listOf(entityId)).getOrNull()?.get(entityId)
                    // Some thermostats take a moment to report the new target.
                    if (entity?.climate?.target != target) {
                        delay(RECHECK_MILLIS)
                        entity = api.states(listOf(entityId)).getOrNull()?.get(entityId) ?: entity
                    }
                    if (_state.value.pendingTarget == target) {
                        if (entity != null) show(entity)
                        _state.update { it.copy(pendingTarget = null) }
                    }
                },
                onFailure = { error ->
                    _state.update { it.copy(pendingTarget = null, message = errorMessage(error)) }
                },
            )
        }
    }

    fun setMode(mode: String) {
        val api = api ?: return
        val before = _state.value.climate ?: return
        if (mode == before.mode) return
        _state.update { it.copy(climate = before.copy(mode = mode)) }
        viewModelScope.launch {
            api.call(setModeCall(entityId, mode)).fold(
                onSuccess = { updated -> if (updated != null) show(updated) else refresh() },
                onFailure = { error -> _state.update { it.copy(climate = before, message = errorMessage(error)) } },
            )
        }
    }
}

class ThermostatScreen(
    sealedActivity: SealedLightActivity,
    private val shortcut: Shortcut,
) : LightScreen<Unit, ThermostatViewModel>(sealedActivity) {

    override val viewModelClass: Class<ThermostatViewModel>
        get() = ThermostatViewModel::class.java

    override fun createViewModel() = ThermostatViewModel(HouseStore(lightContext.filesDir), shortcut)

    @Composable
    override fun Content() {
        val state by viewModel.state.collectAsState()
        HouseTheme {
            ThermostatContent(
                state = state,
                onBack = { goBack() },
                onNudge = viewModel::nudge,
                onMode = {
                    val modes = state.climate?.modes.orEmpty()
                    if (modes.isNotEmpty()) navigateTo({ ModeScreen(it, modes) }, viewModel::setMode)
                },
            )
        }
    }
}

@Composable
internal fun ThermostatContent(
    state: ThermostatState,
    onBack: () -> Unit,
    onNudge: (up: Boolean) -> Unit,
    onMode: () -> Unit,
) {
    val unit = 1f.gridUnitsAsDp()
    val climate = state.climate
    Column(modifier = Modifier.fillMaxSize()) {
        LightTopBar(leftButton = backButton(onBack), center = LightTopBarCenter.Text(state.name))
        LightScrollView(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(horizontal = unit),
        ) {
            state.message?.let {
                LightText(text = it, variant = LightTextVariant.Detail, modifier = Modifier.padding(bottom = unit * 0.5f))
            }
            when {
                !state.loaded -> LightText(text = "Loading…", variant = LightTextVariant.Copy, lighten = true)
                climate == null -> LightText(text = "Unavailable", variant = LightTextVariant.Copy, lighten = true)
                else -> {
                    LightText(text = "Now", variant = LightTextVariant.Detail)
                    LightText(text = climate.current?.let(::formatTemperature) ?: "–", variant = LightTextVariant.Copy)
                    Spacer(Modifier.height(unit))
                    LightText(text = "Set to", variant = LightTextVariant.Detail)
                    val target = state.shownTarget
                    when {
                        climate.mode == "off" -> LightText(text = "Off", variant = LightTextVariant.Title)
                        climate.isRange -> LightText(
                            text = "${formatTemperature(climate.targetLow!!)}–${formatTemperature(climate.targetHigh!!)}",
                            variant = LightTextVariant.Subtitle,
                        )
                        target != null -> LightText(text = formatTemperature(target), variant = LightTextVariant.Title)
                        else -> LightText(text = "–", variant = LightTextVariant.Title)
                    }
                    actionLabel(climate.action)?.takeIf { climate.mode != "off" }?.let {
                        LightText(text = it, variant = LightTextVariant.Detail, lighten = true)
                    }
                    if (climate.isRange && climate.mode != "off") {
                        LightText(
                            text = "Change the range in Home Assistant for now.",
                            variant = LightTextVariant.Detail,
                            modifier = Modifier.padding(top = unit),
                        )
                    }
                }
            }
        }
        LightBottomBar(
            items = listOf(
                if (state.canNudge) {
                    LightBarButton.LightIcon(icon = LightIcons.DOWN, onClick = { onNudge(false) }, contentDescription = "Lower")
                } else {
                    null
                },
                if (climate != null && climate.modes.isNotEmpty()) {
                    LightBarButton.Text(text = modeLabel(climate.mode).uppercase(), onClick = onMode)
                } else {
                    null
                },
                if (state.canNudge) {
                    LightBarButton.LightIcon(icon = LightIcons.UP, onClick = { onNudge(true) }, contentDescription = "Raise")
                } else {
                    null
                },
            ),
            modifier = Modifier.padding(bottom = unit),
        )
    }
}

class ModeScreen(sealedActivity: SealedLightActivity, private val modes: List<String>) :
    SimpleLightScreen<String>(sealedActivity) {

    @Composable
    override fun Content() {
        HouseTheme {
            ModeContent(modes = modes, onPick = { goBack(it) }, onBack = { goBack() })
        }
    }
}

@Composable
internal fun ModeContent(modes: List<String>, onPick: (String) -> Unit, onBack: () -> Unit) {
    val unit = 1f.gridUnitsAsDp()
    Column(modifier = Modifier.fillMaxSize()) {
        LightTopBar(leftButton = backButton(onBack), center = LightTopBarCenter.Text("Mode"))
        LightScrollView(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(start = unit),
        ) {
            modes.forEach { mode -> ListRow(title = modeLabel(mode), onClick = { onPick(mode) }) }
            Spacer(Modifier.height(unit))
        }
    }
}
