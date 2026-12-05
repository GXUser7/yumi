package com.mydrop.vpn.tv

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.NetworkPing
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.mydrop.vpn.core.format.ByteScale
import com.mydrop.vpn.core.format.ValueAndUnit
import com.mydrop.vpn.core.format.megabitsValue
import com.mydrop.vpn.core.format.scaleBytes
import com.mydrop.vpn.core.model.SpeedPhase
import com.mydrop.vpn.core.model.SpeedTestState
import com.mydrop.vpn.core.model.VpnState
import com.mydrop.vpn.shared.R as SharedR
import com.mydrop.vpn.ui.components.ShapeSpinner
import com.mydrop.vpn.ui.theme.LocalSemanticColors
import com.mydrop.vpn.ui.theme.MonoStyle

@Composable
@ReadOnlyComposable
internal fun tvFormatBytes(bytes: Long): String {
    val scaled = scaleBytes(bytes)
    val unit = stringResource(
        when (scaled.scale) {
            ByteScale.Bytes -> SharedR.string.unit_bytes
            ByteScale.Kilo -> SharedR.string.unit_kibibytes
            ByteScale.Mega -> SharedR.string.unit_mebibytes
            ByteScale.Giga -> SharedR.string.unit_gibibytes
            ByteScale.Tera -> SharedR.string.unit_tebibytes
            ByteScale.Peta -> SharedR.string.unit_pebibytes
        },
    )
    return "${scaled.value} $unit"
}

@Composable
@ReadOnlyComposable
internal fun tvFormatMegabits(bytesPerSecond: Long): ValueAndUnit = ValueAndUnit(
    value = megabitsValue(bytesPerSecond),
    unit = stringResource(SharedR.string.unit_megabits_per_second),
)

@Composable
fun TvSpeedScreen(
    uiState: TvUiState,
    speedState: SpeedTestState,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onReset: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val semantic = LocalSemanticColors.current
    val primaryFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { primaryFocus.requestFocus() } }

    val accent = when (speedState.phase) {
        SpeedPhase.Upload -> semantic.upload
        SpeedPhase.Failed -> MaterialTheme.colorScheme.error
        else -> semantic.download
    }

    val subtitle = when {
        speedState.phase == SpeedPhase.Failed ->
            speedState.message ?: stringResource(SharedR.string.speed_phase_failed)
        speedState.running || speedState.hasResult -> when {
            speedState.throughTunnel && speedState.serverName != null ->
                stringResource(SharedR.string.speed_through_server, speedState.serverName.orEmpty())
            speedState.throughTunnel ->
                stringResource(SharedR.string.speed_through_tunnel)
            else ->
                stringResource(R.string.tv_speed_direct_live)
        }
        uiState.vpnState is VpnState.Connected && uiState.selectedNode != null ->
            stringResource(R.string.tv_speed_active_server, uiState.selectedNode.name)
        else ->
            stringResource(R.string.tv_speed_direct_idle)
    }

    val shownDownload = if (speedState.phase == SpeedPhase.Download) {
        speedState.liveBytesPerSecond
    } else {
        speedState.downloadBytesPerSecond
    }
    val shownUpload = if (speedState.phase == SpeedPhase.Upload) {
        speedState.liveBytesPerSecond
    } else {
        speedState.uploadBytesPerSecond
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(32.dp, 32.dp, 32.dp, ScreenInset),
    ) {
        Text(
            text = stringResource(R.string.tv_speed_title),
            style = MaterialTheme.typography.displayMedium,
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = subtitle,
            style = MaterialTheme.typography.titleMedium,
            color = if (speedState.phase == SpeedPhase.Failed) MaterialTheme.colorScheme.error
            else MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )

        Spacer(Modifier.height(22.dp))

        Row(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            Column(
                modifier = Modifier.weight(1.35f).fillMaxHeight(),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                TvSpeedHeroCard(
                    speedState = speedState,
                    accent = accent,
                    modifier = Modifier.weight(1.15f).fillMaxWidth(),
                )

                Row(
                    modifier = Modifier.weight(0.85f).fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    val downloadRate = tvFormatMegabits(shownDownload)
                    val uploadRate = tvFormatMegabits(shownUpload)

                    TvSpeedMetricCard(
                        title = stringResource(R.string.tv_speed_download),
                        value = if (shownDownload > 0L) downloadRate.value else "—",
                        unit = if (shownDownload > 0L) downloadRate.unit else "",
                        icon = Icons.Rounded.ArrowDownward,
                        accent = semantic.download,
                        active = speedState.phase == SpeedPhase.Download,
                        modifier = Modifier.weight(1f).fillMaxHeight(),
                    )
                    TvSpeedMetricCard(
                        title = stringResource(R.string.tv_speed_upload),
                        value = if (shownUpload > 0L) uploadRate.value else "—",
                        unit = if (shownUpload > 0L) uploadRate.unit else "",
                        icon = Icons.Rounded.ArrowUpward,
                        accent = semantic.upload,
                        active = speedState.phase == SpeedPhase.Upload,
                        modifier = Modifier.weight(1f).fillMaxHeight(),
                    )
                    TvSpeedMetricCard(
                        title = stringResource(R.string.tv_speed_latency),
                        value = if (speedState.latencyMillis > 0) "${speedState.latencyMillis}" else "—",
                        unit = if (speedState.latencyMillis > 0) stringResource(SharedR.string.unit_millis) else "",
                        footnote = if (speedState.latencyMillis > 0) {
                            stringResource(R.string.tv_speed_jitter, speedState.jitterMillis)
                        } else {
                            null
                        },
                        icon = Icons.Rounded.NetworkPing,
                        accent = MaterialTheme.colorScheme.primary,
                        active = speedState.phase == SpeedPhase.Latency,
                        modifier = Modifier.weight(1f).fillMaxHeight(),
                    )
                }
            }

            Column(
                modifier = Modifier.weight(0.75f).fillMaxHeight(),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                TvSpeedActionButton(
                    running = speedState.running,
                    hasResult = speedState.hasResult,
                    onClick = { if (speedState.running) onStop() else onStart() },
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .testTag("speed-action-button")
                        .focusRequester(primaryFocus),
                )

                if (!speedState.running && (speedState.hasResult || speedState.phase == SpeedPhase.Failed)) {
                    TvFocusedSurface(
                        onClick = onReset,
                        modifier = Modifier.fillMaxWidth().height(76.dp).testTag("speed-reset-button"),
                        shape = RoundedCornerShape(24.dp),
                    ) {
                        Row(
                            Modifier.fillMaxSize().padding(horizontal = 20.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.Center,
                        ) {
                            Text(
                                text = stringResource(R.string.tv_speed_reset),
                                style = MaterialTheme.typography.titleMedium,
                                maxLines = 1,
                            )
                        }
                    }
                }

                TvSpeedPathCard(
                    uiState = uiState,
                    speedState = speedState,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

@Composable
private fun TvSpeedHeroCard(
    speedState: SpeedTestState,
    accent: Color,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(36.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(
            modifier = Modifier.fillMaxSize().padding(28.dp),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                when {
                    speedState.running -> ShapeSpinner(color = accent, size = 26.dp)
                    speedState.phase == SpeedPhase.Failed -> Icon(
                        Icons.Rounded.ErrorOutline,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(26.dp),
                    )
                    else -> Icon(
                        Icons.Rounded.Speed,
                        contentDescription = null,
                        tint = accent,
                        modifier = Modifier.size(26.dp),
                    )
                }
                Text(
                    text = stringResource(speedState.phase.labelRes),
                    style = MaterialTheme.typography.titleLarge,
                    color = if (speedState.phase == SpeedPhase.Failed) MaterialTheme.colorScheme.error
                    else MaterialTheme.colorScheme.onSurface,
                )
            }

            when {
                speedState.running && (speedState.phase == SpeedPhase.Download || speedState.phase == SpeedPhase.Upload) -> {
                    val live = tvFormatMegabits(speedState.liveBytesPerSecond)
                    Row(
                        verticalAlignment = Alignment.Bottom,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            text = live.value,
                            style = MaterialTheme.typography.displayLarge.copy(fontFeatureSettings = "tnum"),
                            color = accent,
                            maxLines = 1,
                        )
                        Text(
                            text = live.unit,
                            style = MaterialTheme.typography.headlineSmall,
                            color = accent.copy(alpha = 0.82f),
                            modifier = Modifier.padding(bottom = 8.dp),
                        )
                    }
                }
                speedState.phase == SpeedPhase.Latency -> {
                    Text(
                        text = stringResource(SharedR.string.speed_phase_latency) + "…",
                        style = MaterialTheme.typography.headlineMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                speedState.phase == SpeedPhase.Failed -> {
                    Text(
                        text = speedState.message ?: stringResource(SharedR.string.speed_phase_failed),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.error,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                speedState.hasResult -> {
                    val down = tvFormatMegabits(speedState.downloadBytesPerSecond)
                    val up = tvFormatMegabits(speedState.uploadBytesPerSecond)
                    Text(
                        text = "↓ ${down.value} ${down.unit}    ↑ ${up.value} ${up.unit}",
                        style = MonoStyle.copy(fontSize = MaterialTheme.typography.headlineSmall.fontSize),
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                else -> {
                    Text(
                        text = stringResource(R.string.tv_speed_idle_hint),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                    )
                }
            }

            if (speedState.running) {
                if (speedState.phase == SpeedPhase.Latency) {
                    LinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(4.dp)),
                        color = accent,
                    )
                } else {
                    LinearProgressIndicator(
                        progress = { speedState.phaseProgress.coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(4.dp)),
                        color = accent,
                    )
                }
            } else {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(8.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .background(
                            if (speedState.phase == SpeedPhase.Done) accent.copy(alpha = 0.45f)
                            else MaterialTheme.colorScheme.surfaceContainerHighest,
                        ),
                )
            }
        }
    }
}

@Composable
private fun TvSpeedMetricCard(
    title: String,
    value: String,
    unit: String,
    icon: ImageVector,
    accent: Color,
    active: Boolean,
    modifier: Modifier = Modifier,
    footnote: String? = null,
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(28.dp),
        color = if (active) MaterialTheme.colorScheme.surfaceContainerHighest
        else MaterialTheme.colorScheme.surfaceContainerHigh,
        border = if (active) BorderStroke(2.dp, accent) else null,
    ) {
        Column(
            modifier = Modifier.fillMaxSize().padding(18.dp),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(
                    modifier = Modifier
                        .size(28.dp)
                        .clip(CircleShape)
                        .background(accent.copy(alpha = 0.16f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(icon, contentDescription = null, tint = accent, modifier = Modifier.size(16.dp))
                }
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            Column {
                Row(
                    verticalAlignment = Alignment.Bottom,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Text(
                        text = value,
                        style = MaterialTheme.typography.headlineLarge.copy(fontFeatureSettings = "tnum"),
                        color = if (value == "—") MaterialTheme.colorScheme.onSurfaceVariant else accent,
                        maxLines = 1,
                    )
                    if (unit.isNotEmpty()) {
                        Text(
                            text = unit,
                            style = MaterialTheme.typography.labelLarge,
                            color = accent.copy(alpha = 0.8f),
                            modifier = Modifier.padding(bottom = 4.dp),
                            maxLines = 1,
                        )
                    }
                }
                if (footnote != null) {
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = footnote,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun TvSpeedActionButton(
    running: Boolean,
    hasResult: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val scale by animateFloatAsState(if (focused) 1.03f else 1f, label = "speed-btn-focus")

    val container by animateColorAsState(
        targetValue = if (running) MaterialTheme.colorScheme.surfaceContainerHighest
        else MaterialTheme.colorScheme.primary,
        label = "speed-btn-bg",
    )
    val content by animateColorAsState(
        targetValue = if (running) MaterialTheme.colorScheme.primary
        else MaterialTheme.colorScheme.onPrimary,
        label = "speed-btn-fg",
    )

    Button(
        onClick = onClick,
        interactionSource = interaction,
        modifier = modifier.scale(scale),
        shape = if (running) RoundedCornerShape(34.dp) else RoundedCornerShape(percent = 50),
        colors = ButtonDefaults.buttonColors(containerColor = container, contentColor = content),
        border = when {
            running -> BorderStroke(3.dp, MaterialTheme.colorScheme.primary)
            focused -> BorderStroke(3.dp, MaterialTheme.colorScheme.onPrimary)
            else -> null
        },
        contentPadding = PaddingValues(20.dp),
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Icon(
                imageVector = when {
                    running -> Icons.Rounded.Stop
                    hasResult -> Icons.Rounded.Refresh
                    else -> Icons.Rounded.PlayArrow
                },
                contentDescription = null,
                modifier = Modifier.size(48.dp),
            )
            Spacer(Modifier.height(10.dp))
            Text(
                text = stringResource(
                    when {
                        running -> R.string.tv_speed_stop
                        hasResult -> R.string.tv_speed_again
                        else -> R.string.tv_speed_start
                    },
                ),
                style = MaterialTheme.typography.headlineSmall,
                textAlign = TextAlign.Center,
                maxLines = 2,
            )
        }
    }
}

@Composable
private fun TvSpeedPathCard(
    uiState: TvUiState,
    speedState: SpeedTestState,
    modifier: Modifier = Modifier,
) {
    val connected = uiState.vpnState is VpnState.Connected
    val label = when {
        speedState.running || speedState.hasResult -> {
            if (speedState.throughTunnel) speedState.serverName ?: stringResource(SharedR.string.speed_through_tunnel)
            else stringResource(R.string.tv_speed_path_direct)
        }
        connected -> uiState.selectedNode?.name ?: stringResource(SharedR.string.speed_through_tunnel)
        else -> stringResource(R.string.tv_speed_path_direct)
    }

    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                text = stringResource(R.string.tv_speed_path_label),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
            Text(
                text = label,
                style = MaterialTheme.typography.titleMedium,
                color = if (connected || speedState.throughTunnel) LocalSemanticColors.current.connected
                else MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
