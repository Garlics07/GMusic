package com.gmusic.app.ui.settings.sections

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.gmusic.app.R
import com.gmusic.app.data.local.EqualizerPreset
import com.gmusic.app.data.local.UserSettings
import com.gmusic.app.playback.equalizer.AudioEffectsSupport
import kotlin.math.roundToInt

private val BAND_LABELS = listOf("60 Hz", "230 Hz", "910 Hz", "3.6 kHz", "14 kHz")
private val EqCardShape = RoundedCornerShape(14.dp)
private val BandCardShape = RoundedCornerShape(12.dp)

@Composable
fun EqualizerSection(
    settings: UserSettings,
    support: AudioEffectsSupport,
    onEqEnabledChange: (Boolean) -> Unit,
    onSelectPreset: (EqualizerPreset) -> Unit,
    onBassBoostChange: (Int) -> Unit,
    onVirtualizerChange: (Int) -> Unit,
    onBandDbChange: (Int, Int) -> Unit,
    modifier: Modifier = Modifier
) {
    LazyColumn(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item(key = "eq_toggle") {
            Card(
                shape = EqCardShape,
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = stringResource(R.string.settings_equalizer),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Switch(
                        checked = settings.eqEnabled,
                        onCheckedChange = onEqEnabledChange
                    )
                }
            }
        }

        if (settings.eqEnabled) {
            item(key = "eq_presets") {
                Text(
                    text = stringResource(R.string.settings_eq_presets),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Spacer(modifier = Modifier.height(6.dp))
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(EqualizerPreset.ALL_PRESETS, key = { it.id }) { preset ->
                        FilterChip(
                            selected = settings.eqPresetId == preset.id,
                            onClick = { onSelectPreset(preset) },
                            label = { Text(stringResource(preset.nameRes)) }
                        )
                    }
                }
            }

            if (support.bassBoostSupported) {
                item(key = "eq_bass_boost") {
                    Card(
                        shape = EqCardShape,
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)
                    ) {
                        Column(modifier = Modifier.padding(14.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(text = stringResource(R.string.settings_bass_boost), style = MaterialTheme.typography.titleSmall)
                                Text(text = "${settings.bassBoostPercent}%", style = MaterialTheme.typography.bodySmall)
                            }
                            Slider(
                                value = settings.bassBoostPercent.toFloat(),
                                onValueChange = { onBassBoostChange(it.roundToInt()) },
                                valueRange = 0f..100f
                            )
                        }
                    }
                }
            }

            if (support.virtualizerSupported) {
                item(key = "eq_virtualizer") {
                    Card(
                        shape = EqCardShape,
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)
                    ) {
                        Column(modifier = Modifier.padding(14.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(text = stringResource(R.string.settings_virtualizer), style = MaterialTheme.typography.titleSmall)
                                Text(text = "${settings.virtualizerPercent}%", style = MaterialTheme.typography.bodySmall)
                            }
                            Slider(
                                value = settings.virtualizerPercent.toFloat(),
                                onValueChange = { onVirtualizerChange(it.roundToInt()) },
                                valueRange = 0f..100f
                            )
                        }
                    }
                }
            }

            item(key = "eq_bands_header") {
                Text(
                    text = stringResource(R.string.settings_frequency_bands),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }

            itemsIndexed(BAND_LABELS, key = { index, _ -> "eq_band_$index" }) { index, label ->
                val bandDb = settings.eqBandsDb.getOrNull(index) ?: 0
                Card(
                    shape = BandCardShape,
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)
                ) {
                    Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(text = label, style = MaterialTheme.typography.bodyMedium)
                            Text(text = "${bandDb} dB", style = MaterialTheme.typography.bodySmall)
                        }
                        Slider(
                            value = bandDb.toFloat(),
                            onValueChange = { onBandDbChange(index, it.roundToInt()) },
                            valueRange = -10f..10f,
                            steps = 19
                        )
                    }
                }
            }
        }
    }
}
