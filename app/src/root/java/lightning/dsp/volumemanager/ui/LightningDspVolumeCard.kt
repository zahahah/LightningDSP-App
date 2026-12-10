package lightning.dsp.volumemanager.ui

import android.content.Intent
import android.content.SharedPreferences
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import androidx.compose.ui.res.stringResource
import lightning.dsp.R
import lightning.dsp.activity.MainActivity
import lightning.dsp.interop.PostGainRangePolicy
import lightning.dsp.interop.PreferenceCache
import lightning.dsp.utils.Constants
import lightning.dsp.utils.extensions.ContextExtensions.sendLocalBroadcast
import java.util.Locale
import org.json.JSONArray
import kotlin.math.abs

private val DspBlue = Color(0xFF4997D0)
private val DspBlueOn = Color(0xFF002B43)

private class PendingDspSliderWrite {
    var value: DspSliderWrite? = null
    var job: Job? = null
}

/** Track-only styling: effect buttons and the native DSP state are independent. */
internal fun dspTrackColors(monochrome: Boolean, lightTheme: Boolean, floating: Boolean): Pair<Color, Color> = when {
    monochrome && lightTheme -> FloatingLightBaseTrack to FloatingLightProgressTrack
    monochrome -> Color(0xFF8D969C) to Color(0xFFD1D5D8)
    floating -> Color(0xFFA6B6C4) to Color(0xFF347FB6)
    else -> DspBlue.copy(alpha = 0.22f) to DspBlue
}

/** A stationary hold selects a parameter; horizontal movement keeps the reorder gesture. */
internal fun shouldSelectEffectOnHold(travel: Float, touchSlop: Float): Boolean = travel < touchSlop

private data class DspParameter(
    val namespace: String,
    val key: Int,
    val title: Int,
    val default: Float,
    val minimum: Float,
    val maximum: Float,
    val shortTitle: Int,
)

private data class DspEffect(
    val id: String,
    val namespace: String,
    val enabledKey: Int,
    val title: Int,
    val shortTitle: String,
    val parameter: DspParameter? = null,
)

private val bassParameter = DspParameter(
    Constants.PREF_BASS, R.string.key_bass_max_gain, R.string.bass_max_gain, 5f, 3f, 15f, R.string.ldsp_vm_bass_gain_short
)
private val reverbParameter = DspParameter(
    Constants.PREF_REVERB, R.string.key_reverb_intensity, R.string.reverb_intensity, 100f, 0f, 100f, R.string.ldsp_vm_reverb_intensity_short
)
private val stereoParameter = DspParameter(
    Constants.PREF_STEREOWIDE, R.string.key_stereowide_mode, R.string.stereowide_level, 60f, 30f, 75f, R.string.ldsp_vm_stereo_width_short
)
private val tubeParameter = DspParameter(
    Constants.PREF_TUBE, R.string.key_tube_drive, R.string.tube_drive, 2f, -3f, 12f, R.string.ldsp_vm_tube_drive_short
)

private val dspEffects = listOf(
    DspEffect("compander", Constants.PREF_COMPANDER, R.string.key_compander_enable, R.string.compander_enable, "DRC"),
    DspEffect("bass", Constants.PREF_BASS, R.string.key_bass_enable, R.string.ldsp_vm_effect_bass, "BASS", bassParameter),
    DspEffect("equalizer", Constants.PREF_EQ, R.string.key_eq_enable, R.string.eq_enable, "MEQ"),
    DspEffect("graphic_eq", Constants.PREF_GEQ, R.string.key_geq_enable, R.string.geq_enable, "AREQ"),
    DspEffect("reverb", Constants.PREF_REVERB, R.string.key_reverb_enable, R.string.ldsp_vm_effect_reverb, "REV", reverbParameter),
    DspEffect("stereo_wide", Constants.PREF_STEREOWIDE, R.string.key_stereowide_enable, R.string.ldsp_vm_effect_stereo, "ST", stereoParameter),
    DspEffect("crossfeed", Constants.PREF_CROSSFEED, R.string.key_crossfeed_enable, R.string.crossfeed_enable, "CF"),
    DspEffect("tube", Constants.PREF_TUBE, R.string.key_tube_enable, R.string.tube_enable, "AM", tubeParameter),
    DspEffect("ddc", Constants.PREF_DDC, R.string.key_ddc_enable, R.string.ddc_enable, "DDC"),
    DspEffect("liveprog", Constants.PREF_LIVEPROG, R.string.key_liveprog_enable, R.string.liveprog_enable, "DSP"),
    DspEffect("convolver", Constants.PREF_CONVOLVER, R.string.key_convolver_enable, R.string.convolver_enable, "CONV"),
)

/** Compact LightningDSP control card, styled after the reference's circular DSP controls. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun LightningDspVolumeCard(
    onOpenEffect: (() -> Unit)?,
    floating: Boolean = false,
    floatingLightTheme: Boolean = false,
    onDspIconClick: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val appPreferences = remember(context) { PreferenceCache.getPreferences(context, Constants.PREF_APP) }
    val outputPreferences = remember(context) { PreferenceCache.getPreferences(context, Constants.PREF_OUTPUT) }
    val effectPreferences = remember(context) {
        dspEffects.map { it.namespace }.distinct().associateWith { PreferenceCache.getPreferences(context, it) }
    }
    val observedPreferences = remember(appPreferences, outputPreferences, effectPreferences) {
        (effectPreferences.values + appPreferences + outputPreferences).distinct()
    }
    var preferenceRevision by remember { mutableIntStateOf(0) }
    DisposableEffect(observedPreferences) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> preferenceRevision++ }
        observedPreferences.forEach { it.registerOnSharedPreferenceChangeListener(listener) }
        onDispose { observedPreferences.forEach { it.unregisterOnSharedPreferenceChangeListener(listener) } }
    }
    @Suppress("UNUSED_VARIABLE") val currentPreferenceRevision = preferenceRevision

    // Presentation order is deliberately separate from the native DSP processing chain.
    val displayPreferences = remember(context) {
        context.getSharedPreferences(LightningVolumePanel.PREFERENCES, android.content.Context.MODE_PRIVATE)
    }
    var monochromeBar by remember(displayPreferences) {
        mutableStateOf(displayPreferences.getBoolean("dsp_bar_monochrome", false))
    }
    var effectOrder by remember(displayPreferences) {
        mutableStateOf(runCatching {
            val saved = JSONArray(displayPreferences.getString("dsp_effect_display_order", "[]"))
            VolumeDisplayOrder.resolve(List(saved.length()) { saved.getString(it) }, dspEffects.map { it.id })
        }.getOrElse { dspEffects.map { it.id } })
    }
    DisposableEffect(displayPreferences) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, changed ->
            if (changed == null || changed == "dsp_bar_monochrome") {
                monochromeBar = displayPreferences.getBoolean("dsp_bar_monochrome", false)
            }
            if (changed == null || changed == "dsp_effect_display_order") {
                effectOrder = runCatching {
                    val saved = JSONArray(displayPreferences.getString("dsp_effect_display_order", "[]"))
                    VolumeDisplayOrder.resolve(List(saved.length()) { saved.getString(it) }, dspEffects.map { it.id })
                }.getOrElse { dspEffects.map { it.id } }
            }
        }
        displayPreferences.registerOnSharedPreferenceChangeListener(listener)
        onDispose { displayPreferences.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    var draggingEffect by remember { mutableStateOf<String?>(null) }
    var dragDistance by remember { mutableFloatStateOf(0f) }
    var holdTravel by remember { mutableFloatStateOf(0f) }
    val effectsScroll = rememberScrollState()
    val cellPitch = with(LocalDensity.current) { 62.dp.toPx() }
    fun moveEffect(id: String, direction: Int): Boolean {
        val index = effectOrder.indexOf(id)
        val target = effectOrder.getOrNull(index + direction) ?: return false
        effectOrder = VolumeDisplayOrder.move(effectOrder, id, target)
        displayPreferences.edit().putString("dsp_effect_display_order", JSONArray(effectOrder).toString()).apply()
        // Keep the moving button reachable as it crosses the visible row edges.
        val left = ((effectOrder.indexOf(id) + 1) * cellPitch).toInt()
        val right = left + cellPitch.toInt()
        val scrollTarget = when {
            left < effectsScroll.value -> left
            right > effectsScroll.value + effectsScroll.viewportSize -> right - effectsScroll.viewportSize
            else -> effectsScroll.value
        }
        scope.launch { effectsScroll.scrollTo(scrollTarget.coerceAtLeast(0)) }
        return true
    }
    val latestMoveEffect = rememberUpdatedState<(String, Int) -> Boolean> { id, direction -> moveEffect(id, direction) }

    var expanded by rememberSaveable { mutableStateOf(false) }
    var selectedParameter by remember { mutableStateOf<DspParameter?>(null) }
    val pendingWrite = remember { PendingDspSliderWrite() }
    val extraPostGain = outputPreferences.getBoolean(context.getString(R.string.key_output_extra_postgain), false)
    val postGainLimit = PostGainRangePolicy.limit(extraPostGain)
    val parameter = selectedParameter
    val range = parameter?.let { it.minimum..it.maximum } ?: -postGainLimit..postGainLimit
    val valuePreferences = parameter?.let { effectPreferences.getValue(it.namespace) } ?: outputPreferences
    val valueKey = context.getString(parameter?.key ?: R.string.key_output_postgain)
    val rawValue = valuePreferences.getFloat(valueKey, parameter?.default ?: 0f)
    val initialValue = if (rawValue.isFinite()) rawValue.coerceIn(range.start, range.endInclusive)
        else parameter?.default ?: 0f
    // Unrelated preference changes must not reset a drag that has not been committed yet.
    val sliderValueState = remember { mutableFloatStateOf(initialValue) }
    var sliderValue by sliderValueState
    LaunchedEffect(parameter, initialValue) { sliderValueState.floatValue = initialValue }
    var sliderTrackWidthPx by remember { mutableFloatStateOf(1f) }

    fun commitValue(write: DspSliderWrite) {
        PreferenceCache.getPreferences(context, write.namespace).edit().putFloat(write.key, write.value).apply()
        context.sendLocalBroadcast(Intent(Constants.ACTION_PREFERENCES_UPDATED))
    }

    fun flushPendingValue() {
        pendingWrite.job?.cancel()
        pendingWrite.job = null
        pendingWrite.value?.let { write ->
            pendingWrite.value = null
            commitValue(write)
        }
    }

    fun selectParameter(target: DspParameter) {
        flushPendingValue()
        selectedParameter = target
        val preferences = effectPreferences.getValue(target.namespace)
        val key = context.getString(target.key)
        val stored = preferences.getFloat(key, target.default)
        sliderValueState.floatValue = if (stored.isFinite()) stored.coerceIn(target.minimum, target.maximum)
            else target.default
    }

    fun queueWrite(write: DspSliderWrite) {
        sliderValueState.floatValue = write.value
        pendingWrite.value = write
        pendingWrite.job?.cancel()
        pendingWrite.job = scope.launch {
            delay(140)
            if (pendingWrite.value == write) {
                pendingWrite.value = null
                pendingWrite.job = null
                commitValue(write)
            }
        }
    }

    fun queueValue(value: Float, target: DspParameter?) {
        val targetRange = target?.let { it.minimum..it.maximum } ?: (-postGainLimit..postGainLimit)
        val targetKey = context.getString(target?.key ?: R.string.key_output_postgain)
        queueWrite(DspSliderWrite.bounded(target?.namespace ?: Constants.PREF_OUTPUT,
            targetKey, value, targetRange, target?.default ?: 0f))
    }

    val latestCommit = rememberUpdatedState<(DspSliderWrite) -> Unit> { commitValue(it) }
    DisposableEffect(context) {
        onDispose {
            pendingWrite.job?.cancel()
            pendingWrite.value?.let(latestCommit.value)
            pendingWrite.value = null
        }
    }

    fun notifyEngine() = context.sendLocalBroadcast(Intent(Constants.ACTION_PREFERENCES_UPDATED))
    fun openEffect(effect: DspEffect) {
        onOpenEffect?.invoke()
        context.startActivity(
            Intent(context, MainActivity::class.java)
                .setAction("${context.packageName}.action.OPEN_EFFECT")
                .putExtra("effect_id", effect.id)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        )
    }

    fun openHome() {
        onOpenEffect?.invoke()
        context.startActivity(Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP))
    }
    fun toggleExpanded() {
        flushPendingValue()
        selectedParameter = null
        expanded = !expanded
        onDspIconClick?.invoke()
    }
    val latestOpenHome = rememberUpdatedState<() -> Unit> { openHome() }

    val powered = appPreferences.getBoolean(context.getString(R.string.key_powered_on), true)
    val buttonFill = if (powered) DspBlue else MaterialTheme.colorScheme.outlineVariant
    val buttonContent = if (powered) DspBlueOn else MaterialTheme.colorScheme.onSurfaceVariant

    val lightTheme = if (floating) floatingLightTheme else MaterialTheme.colorScheme.background.luminance() > 0.5f
    val (baseTrack, progressTrack) = dspTrackColors(monochromeBar, lightTheme, floating)
    // Labels are drawn twice, clipped against the fill, so both portions need contrast.
    val baseText = dspTrackTextColor(baseTrack.compositeOver(MaterialTheme.colorScheme.background))
    val progressText = dspTrackTextColor(progressTrack)

    Column(
        // Each track/button owns its background; do not paint a second padded card behind it.
        modifier = Modifier.padding(start = if (floating) 0.dp else 14.dp, end = if (floating) 0.dp else 14.dp,
            bottom = if (expanded) 8.dp else 0.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        // Standard track icons are 32dp with a 16dp inset: center = 32dp.
        // A 44dp DSP button needs 10dp inset to share that center without shrinking its hit area.
        Row(modifier = Modifier.padding(start = if (floating) 10.dp else 0.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val iconAction = if (floating) Modifier.pointerInput(Unit) {
                awaitEachGesture {
                    awaitFirstDown()
                    val released = withTimeoutOrNull(250L) {
                        waitForUpOrCancellation() != null
                    }
                    when (released) {
                        true -> toggleExpanded()
                        null -> { flushPendingValue(); latestOpenHome.value(); waitForUpOrCancellation() }
                        false -> Unit
                    }
                }
            } else Modifier.combinedClickable(
                onClick = { toggleExpanded() },
                onLongClick = { flushPendingValue(); selectedParameter = null; expanded = true },
            )
            Box(
                modifier = Modifier.size(44.dp).clip(CircleShape).background(buttonFill)
                    .then(iconAction)
                    .semantics {
                        contentDescription = context.getString(R.string.ldsp_vm_dsp_effects)
                        role = Role.Button
                        stateDescription = if (expanded) context.getString(R.string.ldsp_vm_expanded) else context.getString(R.string.ldsp_vm_collapsed)
                        if (floating) {
                            onClick(label = context.getString(R.string.ldsp_vm_toggle_effects)) {
                                toggleExpanded(); true
                            }
                            onLongClick(label = context.getString(R.string.ldsp_vm_open_app)) {
                                flushPendingValue(); latestOpenHome.value(); true
                            }
                        }
                    },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_lightning_volume_mixer),
                    contentDescription = null,
                    tint = buttonContent,
                    modifier = Modifier.size(24.dp)
                )
            }

            TrackSurface(
                value = sliderValue,
                range = range,
                enabled = true,
                label = parameter?.let { context.getString(it.shortTitle) } ?: context.getString(R.string.output_control_postgain),
                valueLabel = if (parameter?.key == R.string.key_reverb_intensity)
                    String.format(Locale.getDefault(), "%.0f%%", sliderValue)
                else if (parameter?.key == R.string.key_stereowide_mode)
                    String.format(Locale.getDefault(), "%.1f", sliderValue)
                else String.format(Locale.getDefault(), "%+.1f dB", sliderValue),
                // Capture this composition's selected effect explicitly. A callable reference
                // with a default nullable target can otherwise route a stale interaction to
                // the post-gain fallback when the floating card changes its displayed control.
                onValue = { value -> queueValue(value, parameter) },
                yieldOnLongPress = false,
                onTrackWidthChanged = { sliderTrackWidthPx = it },
                modifier = Modifier.weight(1f),
                baseTrackColor = baseTrack,
                progressFillColor = progressTrack,
                trackContentColor = baseText,
                progressContentColor = progressText,
            )
        }

        if (expanded) {
            Row(
                // The first round control is 58dp wide. A 3dp inset centers its 42dp
                // power button under the floating card's icon center at 32dp.
                modifier = Modifier.horizontalScroll(effectsScroll)
                    .padding(start = if (floating) 3.dp else 0.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                DspRoundControl(
                    shortTitle = null,
                    title = stringResource(R.string.ldsp_vm_dsp_power),
                    checked = powered,
                    power = true,
                    onClick = {
                        appPreferences.edit().putBoolean(context.getString(R.string.key_powered_on), !powered).apply()
                        notifyEngine()
                    }
                )
                effectOrder.forEach { effectId ->
                    key(effectId) {
                        val effect = dspEffects.first { it.id == effectId }
                        val prefs = effectPreferences.getValue(effect.namespace)
                        val checked = prefs.getBoolean(context.getString(effect.enabledKey), false)
                        DspRoundControl(
                            shortTitle = effect.shortTitle,
                            title = context.getString(effect.title),
                            checked = checked,
                            onClick = {
                                prefs.edit().putBoolean(context.getString(effect.enabledKey), !checked).apply()
                                notifyEngine()
                            },
                            modifier = if (floating) Modifier else Modifier
                                .pointerInput(effect.id) {
                                    detectDragGesturesAfterLongPress(
                                        onDragStart = {
                                            draggingEffect = effect.id
                                            dragDistance = 0f
                                            holdTravel = 0f
                                        },
                                        onDragEnd = {
                                            if (effect.parameter != null && shouldSelectEffectOnHold(
                                                    holdTravel, viewConfiguration.touchSlop)) {
                                                flushPendingValue()
                                                selectedParameter = effect.parameter
                                            }
                                            draggingEffect = null
                                            dragDistance = 0f
                                        },
                                        onDragCancel = { draggingEffect = null; dragDistance = 0f },
                                        onDrag = { change, amount ->
                                            change.consume()
                                            holdTravel += abs(amount.x) + abs(amount.y)
                                            dragDistance += amount.x
                                            if (abs(dragDistance) >= cellPitch) {
                                                val direction = if (dragDistance > 0) 1 else -1
                                                latestMoveEffect.value(effect.id, direction)
                                                dragDistance -= cellPitch * direction
                                            }
                                        }
                                    )
                                }
                                .semantics {
                                    customActions = listOf(
                                        CustomAccessibilityAction(context.getString(R.string.ldsp_vm_move_effect_left)) { moveEffect(effect.id, -1) },
                                        CustomAccessibilityAction(context.getString(R.string.ldsp_vm_move_effect_right)) { moveEffect(effect.id, 1) },
                                    )
                                    stateDescription = when {
                                        draggingEffect == effect.id -> context.getString(R.string.ldsp_vm_effect_moving)
                                        floating && effect.parameter != null -> context.getString(R.string.ldsp_vm_effect_hold_and_slide)
                                        effect.parameter != null -> context.getString(R.string.ldsp_vm_effect_hold_adjust_drag_reorder)
                                        else -> context.getString(R.string.ldsp_vm_effect_hold_and_drag)
                                    }
                                },
                            onLongClick = if (floating) ({
                                val control = effect.parameter
                                if (control != null) selectParameter(control) else openEffect(effect)
                            }) else null,
                            onLongPressDrag = if (floating) effect.parameter?.let { control ->
                                { deltaX: Float ->
                                    queueWrite(DspSliderWrite.dragged(
                                        control.namespace,
                                        context.getString(control.key),
                                        sliderValueState.floatValue,
                                        deltaX,
                                        sliderTrackWidthPx,
                                        control.minimum..control.maximum,
                                        control.default,
                                    ))
                                }
                            } else null,
                            onLongPressDragEnd = if (floating && effect.parameter != null) ({ flushPendingValue() }) else null
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun DspRoundControl(
    shortTitle: String?,
    title: String,
    checked: Boolean,
    modifier: Modifier = Modifier,
    power: Boolean = false,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null,
    onLongPressDrag: ((Float) -> Unit)? = null,
    onLongPressDragEnd: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val inactiveColor = MaterialTheme.colorScheme.onSurfaceVariant
    val fill = if (checked) DspBlue else DspBlue.copy(alpha = 0.24f)
    val content = if (checked) DspBlueOn else inactiveColor
    val latestClick = rememberUpdatedState(onClick)
    val latestLongClick = rememberUpdatedState(onLongClick)
    val latestHoldDrag = rememberUpdatedState(onLongPressDrag)
    val latestHoldDragEnd = rememberUpdatedState(onLongPressDragEnd)
    val interactionModifier = if (onLongPressDrag != null) Modifier.pointerInput(Unit) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            var last = down
            var held = false
            var moved = false
            val deadline = down.uptimeMillis + viewConfiguration.longPressTimeoutMillis
            while (last.pressed) {
                val remaining = (deadline - last.uptimeMillis).coerceAtLeast(1L)
                val event = if (held || moved) awaitPointerEvent()
                    else withTimeoutOrNull(remaining) { awaitPointerEvent() }
                if (event == null) {
                    if (!held && !moved) {
                        held = true
                        latestLongClick.value?.invoke()
                    }
                    continue
                }
                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                val totalX = change.position.x - down.position.x
                val totalY = change.position.y - down.position.y
                if (!held && (abs(totalX) > viewConfiguration.touchSlop || abs(totalY) > viewConfiguration.touchSlop)) {
                    moved = true
                }
                if (!held && !moved && change.uptimeMillis >= deadline) {
                    held = true
                    latestLongClick.value?.invoke()
                }
                val deltaX = change.position.x - last.position.x
                if (held && change.pressed && deltaX != 0f) {
                    change.consume()
                    latestHoldDrag.value?.invoke(deltaX)
                }
                last = change
            }
            if (held) latestHoldDragEnd.value?.invoke()
            else if (!moved && !last.pressed) latestClick.value()
        }
    } else Modifier.combinedClickable(onClick = onClick, onLongClick = onLongClick)
    Column(
        modifier = Modifier.width(58.dp).then(modifier),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(3.dp)
    ) {
        Box(
            modifier = Modifier.size(42.dp).clip(CircleShape).background(fill)
                .then(interactionModifier)
                .semantics {
                    contentDescription = title
                    role = Role.Switch
                    stateDescription = if (checked) context.getString(R.string.ldsp_vm_effect_on) else context.getString(R.string.ldsp_vm_effect_off)
                    if (onLongPressDrag != null) {
                        onClick(label = context.getString(R.string.ldsp_vm_toggle_named_effect, title)) { latestClick.value(); true }
                        customActions = listOf(CustomAccessibilityAction(context.getString(R.string.ldsp_vm_select_intensity, title)) {
                            latestLongClick.value?.invoke(); true
                        })
                    }
                },
            contentAlignment = Alignment.Center
        ) {
            if (power) {
                Icon(Icons.Default.PowerSettingsNew, contentDescription = null, tint = content, modifier = Modifier.size(20.dp))
            } else {
                Text(shortTitle.orEmpty(), color = content, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
            }
        }
        Text(
            text = title,
            modifier = Modifier.fillMaxWidth(),
            textAlign = TextAlign.Center,
            style = MaterialTheme.typography.labelSmall,
            fontSize = 9.sp,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Clip,
            color = inactiveColor
        )
    }
}

/** Choose a readable foreground from the actual opaque track, independent of app theme. */
internal fun dspTrackTextColor(background: Color): Color =
    if (background.luminance() > 0.179f) Color.Black else Color.White
