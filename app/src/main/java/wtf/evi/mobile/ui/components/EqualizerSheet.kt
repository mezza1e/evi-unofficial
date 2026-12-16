package wtf.evi.mobile.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import wtf.evi.mobile.data.model.AppSettings
import wtf.evi.mobile.data.model.EqPreset
import wtf.evi.mobile.ui.theme.LocalEviColors
import kotlin.math.abs
import kotlin.math.roundToInt

private val BAND_LABELS = listOf("60 Hz", "230 Hz", "910 Hz", "3.6 kHz", "14 kHz")
private val BAND_DESCRIPTIONS = listOf("Sub-bass", "Bass", "Mids", "High-mids", "Treble")

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun EqualizerBottomSheet(
    settings: AppSettings,
    onDismiss: () -> Unit,
    onToggleEq: (Boolean) -> Unit,
    onSelectPreset: (EqPreset) -> Unit,
    onBandChange: (Int, Float) -> Unit,
    onBassBoostChange: (Float) -> Unit,
    onVirtualizerChange: (Float) -> Unit,
    onResetToFlat: () -> Unit,
    onLivePreviewEq: ((Boolean, List<Float>, Float, Float) -> Unit)? = null
) {
    val colors = LocalEviColors.current

    val initialBands = if (settings.eqPreset == EqPreset.CUSTOM) {
        settings.customEqBands
    } else {
        settings.eqPreset.bandWeights
    }
    var localEnabled by remember { mutableStateOf(settings.eqEnabled) }
    var localPreset by remember { mutableStateOf(settings.eqPreset) }
    val localBands = remember {
        mutableStateListOf<Float>().apply {
            for (i in 0 until 5) add(initialBands.getOrElse(i) { 0f }.coerceIn(-1f, 1f))
        }
    }
    var localBass by remember { mutableFloatStateOf(settings.bassBoostStrength.coerceIn(0f, 1f)) }
    var localVirt by remember { mutableFloatStateOf(settings.virtualizerStrength.coerceIn(0f, 1f)) }
    var draggingBandIdx by remember { mutableStateOf<Int?>(null) }
    var draggingBass by remember { mutableStateOf(false) }
    var draggingVirt by remember { mutableStateOf(false) }

    LaunchedEffect(settings) {
        if (draggingBandIdx == null && !draggingBass && !draggingVirt) {
            localEnabled = settings.eqEnabled
            localPreset = settings.eqPreset
            val src = if (settings.eqPreset == EqPreset.CUSTOM) {
                settings.customEqBands
            } else {
                settings.eqPreset.bandWeights
            }
            for (i in 0 until 5) {
                localBands[i] = src.getOrElse(i) { 0f }.coerceIn(-1f, 1f)
            }
            localBass = settings.bassBoostStrength.coerceIn(0f, 1f)
            localVirt = settings.virtualizerStrength.coerceIn(0f, 1f)
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = colors.surface,
        contentColor = colors.textPrimary
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 32.dp)
                .verticalScroll(rememberScrollState())
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Rounded.GraphicEq,
                        contentDescription = "Equalizer",
                        tint = if (localEnabled) colors.accent else colors.textMuted
                    )
                    Spacer(modifier = Modifier.width(10.dp))
                    Column {
                        Text(
                            text = "Audio Equalizer",
                            style = MaterialTheme.typography.titleLarge,
                            color = colors.textPrimary,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = if (localEnabled) "${localPreset.label} mode active" else "Equalizer bypassed",
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.textSecondary
                        )
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(
                        onClick = {
                            localPreset = EqPreset.FLAT
                            for (i in 0 until 5) localBands[i] = 0f
                            localBass = 0f
                            localVirt = 0f
                            onLivePreviewEq?.invoke(localEnabled, listOf(0f, 0f, 0f, 0f, 0f), 0f, 0f)
                            onResetToFlat()
                        },
                        enabled = localEnabled
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.RestartAlt,
                            contentDescription = "Reset to Flat",
                            tint = if (localEnabled) colors.textSecondary else colors.textMuted
                        )
                    }
                    Switch(
                        checked = localEnabled,
                        onCheckedChange = { enabled ->
                            localEnabled = enabled
                            onLivePreviewEq?.invoke(enabled, localBands.toList(), localBass, localVirt)
                            onToggleEq(enabled)
                        }
                    )
                }
            }

            HorizontalDivider(
                color = colors.border,
                modifier = Modifier.padding(vertical = 12.dp)
            )

            Text(
                text = "Presets",
                style = MaterialTheme.typography.titleMedium,
                color = colors.textPrimary,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(modifier = Modifier.height(8.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                EqPreset.entries.forEach { preset ->
                    val isSelected = localPreset == preset
                    FilterChip(
                        selected = isSelected,
                        onClick = {
                            localEnabled = true
                            localPreset = preset
                            if (preset != EqPreset.CUSTOM) {
                                for (i in 0 until 5) {
                                    localBands[i] = preset.bandWeights.getOrElse(i) { 0f }.coerceIn(-1f, 1f)
                                }
                            }
                            onLivePreviewEq?.invoke(true, localBands.toList(), localBass, localVirt)
                            onSelectPreset(preset)
                        },
                        label = {
                            Text(
                                text = preset.label,
                                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal
                            )
                        },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = colors.accent.copy(alpha = 0.22f),
                            selectedLabelColor = colors.accent
                        )
                    )
                }
            }

            Spacer(modifier = Modifier.height(20.dp))

            Text(
                text = "Frequency Bands (dB)",
                style = MaterialTheme.typography.titleMedium,
                color = colors.textPrimary,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(modifier = Modifier.height(10.dp))

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(colors.surfaceElevated.copy(alpha = 0.6f))
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                for (b in 0 until 5) {
                    val weight = localBands[b].coerceIn(-1f, 1f)
                    val dbValue = (weight * 12f).roundToInt()
                    val dbText = if (dbValue > 0) "+$dbValue dB" else "$dbValue dB"

                    Column(modifier = Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = BAND_LABELS[b],
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = if (localEnabled) colors.textPrimary else colors.textMuted
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = "(${BAND_DESCRIPTIONS[b]})",
                                    fontSize = 11.sp,
                                    color = colors.textMuted
                                )
                            }
                            Text(
                                text = dbText,
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Bold,
                                color = if (dbValue != 0 && localEnabled) colors.accent else colors.textSecondary,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .clickable {
                                        localEnabled = true
                                        localPreset = EqPreset.CUSTOM
                                        localBands[b] = 0f
                                        onLivePreviewEq?.invoke(true, localBands.toList(), localBass, localVirt)
                                        onBandChange(b, 0f)
                                    }
                                    .padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }
                        Slider(
                            value = (weight + 1f) / 2f,
                            onValueChange = { norm ->
                                draggingBandIdx = b
                                val rawWeight = ((norm * 2f) - 1f).coerceIn(-1f, 1f)
                                val snappedCenter = if (abs(rawWeight * 12f) < 0.42f) 0f else rawWeight
                                localEnabled = true
                                localPreset = EqPreset.CUSTOM
                                localBands[b] = snappedCenter
                                onLivePreviewEq?.invoke(true, localBands.toList(), localBass, localVirt)
                            },
                            onValueChangeFinished = {
                                val snappedDb = (localBands[b] * 12f).roundToInt().coerceIn(-12, 12)
                                val finalWeight = snappedDb / 12f
                                localBands[b] = finalWeight
                                draggingBandIdx = null
                                onLivePreviewEq?.invoke(true, localBands.toList(), localBass, localVirt)
                                onBandChange(b, finalWeight)
                            },
                            colors = SliderDefaults.colors(
                                thumbColor = colors.accent,
                                activeTrackColor = colors.accent,
                                inactiveTrackColor = colors.textPrimary.copy(alpha = 0.2f)
                            ),
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(20.dp))

            Text(
                text = "Audio Enhancements",
                style = MaterialTheme.typography.titleMedium,
                color = colors.textPrimary,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(modifier = Modifier.height(10.dp))

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(colors.surfaceElevated.copy(alpha = 0.6f))
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "Bass Boost",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = if (localEnabled) colors.textPrimary else colors.textMuted
                        )
                        Text(
                            text = "${(localBass * 100).roundToInt()}%",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold,
                            color = if (localBass > 0f && localEnabled) colors.accent else colors.textSecondary
                        )
                    }
                    Slider(
                        value = localBass,
                        onValueChange = { raw ->
                            draggingBass = true
                            val clamped = if (raw < 0.02f) 0f else raw.coerceIn(0f, 1f)
                            localEnabled = true
                            localBass = clamped
                            onLivePreviewEq?.invoke(true, localBands.toList(), clamped, localVirt)
                        },
                        onValueChangeFinished = {
                            val snapped = (localBass * 100f).roundToInt().coerceIn(0, 100) / 100f
                            localBass = snapped
                            draggingBass = false
                            onLivePreviewEq?.invoke(true, localBands.toList(), snapped, localVirt)
                            onBassBoostChange(snapped)
                        },
                        colors = SliderDefaults.colors(
                            thumbColor = colors.accent,
                            activeTrackColor = colors.accent,
                            inactiveTrackColor = colors.textPrimary.copy(alpha = 0.2f)
                        ),
                        modifier = Modifier.fillMaxWidth()
                    )
                }

                Column(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "Surround Virtualizer",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = if (localEnabled) colors.textPrimary else colors.textMuted
                        )
                        Text(
                            text = "${(localVirt * 100).roundToInt()}%",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold,
                            color = if (localVirt > 0f && localEnabled) colors.accent else colors.textSecondary
                        )
                    }
                    Slider(
                        value = localVirt,
                        onValueChange = { raw ->
                            draggingVirt = true
                            val clamped = if (raw < 0.02f) 0f else raw.coerceIn(0f, 1f)
                            localEnabled = true
                            localVirt = clamped
                            onLivePreviewEq?.invoke(true, localBands.toList(), localBass, clamped)
                        },
                        onValueChangeFinished = {
                            val snapped = (localVirt * 100f).roundToInt().coerceIn(0, 100) / 100f
                            localVirt = snapped
                            draggingVirt = false
                            onLivePreviewEq?.invoke(true, localBands.toList(), localBass, snapped)
                            onVirtualizerChange(snapped)
                        },
                        colors = SliderDefaults.colors(
                            thumbColor = colors.accent,
                            activeTrackColor = colors.accent,
                            inactiveTrackColor = colors.textPrimary.copy(alpha = 0.2f)
                        ),
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        }
    }
}
