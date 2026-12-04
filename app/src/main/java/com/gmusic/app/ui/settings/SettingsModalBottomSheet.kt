package com.gmusic.app.ui.settings

import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.HighQuality
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.gmusic.app.R
import com.gmusic.app.ui.settings.sections.AboutInfoSection
import com.gmusic.app.ui.settings.sections.AudioQualitySection
import com.gmusic.app.ui.settings.sections.CacheSection
import com.gmusic.app.ui.settings.sections.EqualizerSection
import com.gmusic.app.ui.settings.sections.SettingsMainSection

private val ModalCardShape = RoundedCornerShape(24.dp)

enum class SettingsSubSection(
    @StringRes val titleRes: Int,
    val icon: ImageVector
) {
    AUDIO_QUALITY(R.string.settings_audio_quality, Icons.Filled.HighQuality),
    EQUALIZER(R.string.settings_equalizer, Icons.Filled.Tune),
    CACHE(R.string.settings_cache, Icons.Filled.Storage),
    INFO(R.string.settings_about, Icons.Filled.Info)
}

@Composable
fun SettingsModalBottomSheet(
    onDismiss: () -> Unit,
    onOpenWebLogin: () -> Unit,
    accountAvatarUrl: String? = null,
    initialSubSection: SettingsSubSection? = null,
    modifier: Modifier = Modifier,
    viewModel: SettingsViewModel = hiltViewModel()
) {
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val support by viewModel.effectsSupport.collectAsStateWithLifecycle()
    val cacheSizeMb by viewModel.cacheSizeMb.collectAsStateWithLifecycle()
    val playbackCacheSizeMb by viewModel.playbackCacheSizeMb.collectAsStateWithLifecycle()
    val downloadCacheSizeMb by viewModel.downloadCacheSizeMb.collectAsStateWithLifecycle()
    val ramQueueSizeMb by viewModel.ramQueueSizeMb.collectAsStateWithLifecycle()
    val ramQueueTrackCount by viewModel.ramQueueTrackCount.collectAsStateWithLifecycle()
    val isLoggedIn by viewModel.isLoggedIn.collectAsStateWithLifecycle()
    val accountAvatarFromVm by viewModel.accountAvatarUrl.collectAsStateWithLifecycle()
    val accountName by viewModel.accountName.collectAsStateWithLifecycle()
    val effectiveAvatar = accountAvatarUrl ?: accountAvatarFromVm

    var currentSection by remember(initialSubSection) { mutableStateOf<SettingsSubSection?>(initialSubSection) }
    var showInstancesDialog by remember { mutableStateOf(false) }

    if (showInstancesDialog) {
        InstancesConfigDialog(
            initialPipedCsv = settings.pipedInstancesCsv,
            initialInvidiousCsv = settings.invidiousInstancesCsv,
            onConfirm = { piped, invidious ->
                viewModel.saveInstances(piped, invidious)
                showInstancesDialog = false
            },
            onDismiss = { showInstancesDialog = false }
        )
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnBackPress = true,
            dismissOnClickOutside = true
        )
    ) {
        Box(
            modifier = modifier
                .fillMaxSize()
                .padding(horizontal = 16.dp, vertical = 44.dp),
            contentAlignment = Alignment.Center
        ) {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 360.dp, max = 640.dp),
                shape = ModalCardShape,
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                elevation = CardDefaults.cardElevation(defaultElevation = 8.dp)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 16.dp)
                ) {
                    // Top bar del modal: se siamo in una sottosezione mostriamo freccia indietro, altrimenti logo, titolo e chiudi
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        val activeSection = currentSection
                        if (activeSection != null) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                IconButton(onClick = { currentSection = null }) {
                                    Icon(
                                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                        contentDescription = stringResource(R.string.action_cancel)
                                    )
                                }
                                Text(
                                    text = stringResource(activeSection.titleRes),
                                    style = MaterialTheme.typography.titleLarge,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                            }
                        } else {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Image(
                                    painter = painterResource(R.drawable.ic_gmusic_logo),
                                    contentDescription = null,
                                    modifier = Modifier
                                        .size(30.dp)
                                        .clip(CircleShape)
                                )
                                Spacer(modifier = Modifier.width(10.dp))
                                Text(
                                    text = stringResource(R.string.settings_title),
                                    style = MaterialTheme.typography.titleLarge,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                            }
                        }
                        IconButton(onClick = onDismiss) {
                            Icon(imageVector = Icons.Filled.Close, contentDescription = null)
                        }
                    }

                    Spacer(modifier = Modifier.height(12.dp))

                    AnimatedContent(
                        targetState = currentSection,
                        transitionSpec = {
                            if (targetState != null) {
                                (slideInHorizontally { width -> width } + fadeIn()).togetherWith(
                                    slideOutHorizontally { width -> -width } + fadeOut()
                                )
                            } else {
                                (slideInHorizontally { width -> -width } + fadeIn()).togetherWith(
                                    slideOutHorizontally { width -> width } + fadeOut()
                                )
                            }
                        },
                        label = "settingsSubSectionAnim"
                    ) { section ->
                        when (section) {
                            null -> SettingsMainSection(
                                isLoggedIn = isLoggedIn,
                                effectiveAvatar = effectiveAvatar,
                                accountName = accountName,
                                settings = settings,
                                cacheSizeMb = cacheSizeMb,
                                onOpenWebLogin = onOpenWebLogin,
                                onLogout = viewModel::logout,
                                onSyncPlaybackChange = viewModel::setSyncPlaybackToYouTube,
                                onSelectSubSection = { currentSection = it }
                            )
                            SettingsSubSection.AUDIO_QUALITY -> AudioQualitySection(
                                settings = settings,
                                onHighAudioQualityChange = viewModel::setHighAudioQuality,
                                onCrossfadeSecondsChange = viewModel::setCrossfadeSeconds,
                                onOpenInstancesDialog = { showInstancesDialog = true }
                            )
                            SettingsSubSection.EQUALIZER -> EqualizerSection(
                                settings = settings,
                                support = support,
                                onEqEnabledChange = viewModel::setEqEnabled,
                                onSelectPreset = viewModel::selectEqPreset,
                                onBassBoostChange = viewModel::setBassBoostPercent,
                                onVirtualizerChange = viewModel::setVirtualizerPercent,
                                onBandDbChange = viewModel::setEqBandDb
                            )
                            SettingsSubSection.CACHE -> CacheSection(
                                playbackCacheSizeMb = playbackCacheSizeMb,
                                downloadCacheSizeMb = downloadCacheSizeMb,
                                ramQueueSizeMb = ramQueueSizeMb,
                                ramQueueTrackCount = ramQueueTrackCount,
                                queuePreCacheCount = settings.queuePreCacheCount,
                                onSelectQueuePreCacheCount = viewModel::setQueuePreCacheCount,
                                onRefreshCacheSize = viewModel::refreshCacheSize,
                                onClearAudioCache = viewModel::clearAudioCache,
                                onDeleteAllDownloads = viewModel::deleteAllDownloads
                            )
                            SettingsSubSection.INFO -> AboutInfoSection()
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun InstancesConfigDialog(
    initialPipedCsv: String,
    initialInvidiousCsv: String,
    onConfirm: (String, String) -> Unit,
    onDismiss: () -> Unit
) {
    var pipedInput by remember(initialPipedCsv) { mutableStateOf(initialPipedCsv) }
    var invidiousInput by remember(initialInvidiousCsv) { mutableStateOf(initialInvidiousCsv) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.settings_instances)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = pipedInput,
                    onValueChange = { pipedInput = it },
                    label = { Text(stringResource(R.string.settings_instances_piped_csv)) },
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = invidiousInput,
                    onValueChange = { invidiousInput = it },
                    label = { Text(stringResource(R.string.settings_instances_invidious_csv)) },
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(pipedInput, invidiousInput) }) {
                Text(stringResource(R.string.action_confirm))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.action_cancel))
            }
        }
    )
}
