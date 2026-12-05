package com.mydrop.vpn.tv

import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.focusable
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.SettingsRemote
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.graphics.drawable.toBitmap
import com.mydrop.vpn.core.model.AppSettings
import com.mydrop.vpn.core.model.CustomRules
import com.mydrop.vpn.core.model.FailoverGroup
import com.mydrop.vpn.core.model.LatencyResult
import com.mydrop.vpn.core.model.ProxyNode
import com.mydrop.vpn.core.model.ProxySettings
import com.mydrop.vpn.core.model.SplitTunnelMode
import com.mydrop.vpn.shared.R as SharedR
import com.mydrop.vpn.ui.components.ShapeSpinner
import com.mydrop.vpn.ui.theme.LocalSemanticColors
import com.mydrop.vpn.ui.theme.MonoStyle
import com.mydrop.vpn.vpn.SplitTunnelUidPolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal data class TvInstalledApp(
    val packageName: String,
    val label: String,
    val isSystem: Boolean,
)

internal fun isTvSplitTunnelSelectable(packageName: String, ownPackageName: String): Boolean =
    packageName != ownPackageName && packageName !in SplitTunnelUidPolicy.ALWAYS_OUTSIDE_PACKAGES

internal fun filterVisibleTvApps(
    apps: List<TvInstalledApp>,
    showSystem: Boolean,
    selectedPackages: Set<String>,
): List<TvInstalledApp> = if (showSystem) {
    apps
} else {
    // Always keep already-selected system apps visible so selections from Phone Remote can be unchecked.
    apps.filter { !it.isSystem || it.packageName in selectedPackages }
}

internal fun loadTvInstalledApps(
    packageManager: PackageManager,
    ownPackageName: String,
): List<TvInstalledApp> {
    val installed = packageManager.getInstalledApplications(0)
    return installed
        .asSequence()
        .filter { info -> isTvSplitTunnelSelectable(info.packageName, ownPackageName) }
        .filter { info ->
            packageManager.checkPermission(
                android.Manifest.permission.INTERNET,
                info.packageName,
            ) == PackageManager.PERMISSION_GRANTED
        }
        .map { info ->
            TvInstalledApp(
                packageName = info.packageName,
                label = packageManager.getApplicationLabel(info).toString(),
                isSystem = (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0,
            )
        }
        .sortedWith(compareBy({ it.isSystem }, { it.label.lowercase() }))
        .toList()
}

@Composable
internal fun TvFailoverPoolDialog(
    nodes: List<ProxyNode>,
    latencies: Map<String, LatencyResult>,
    selectedIds: Set<String>,
    onToggleNode: (String) -> Unit,
    onClear: () -> Unit,
    onDismiss: () -> Unit,
) {
    val candidates = remember(nodes) { nodes.filter { it.settings != ProxySettings.Direct } }
    val firstFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { firstFocus.requestFocus() } }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(
            modifier = Modifier.fillMaxWidth(0.86f).fillMaxHeight(0.84f),
            shape = RoundedCornerShape(40.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
        ) {
            Column(Modifier.fillMaxSize().padding(36.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.tv_failover_pool_title),
                            style = MaterialTheme.typography.headlineMedium,
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = if (selectedIds.isEmpty()) {
                                stringResource(R.string.tv_failover_pool_hint, FailoverGroup.MAX_GROUP)
                            } else {
                                stringResource(R.string.tv_failover_pool_selected, selectedIds.size)
                            },
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                        )
                    }
                    if (selectedIds.isNotEmpty()) {
                        OutlinedButton(onClick = onClear) {
                            Text(stringResource(R.string.tv_failover_pool_clear), maxLines = 1)
                        }
                    }
                    Button(
                        onClick = onDismiss,
                        modifier = Modifier.focusRequester(firstFocus),
                    ) {
                        Text(stringResource(R.string.tv_filter_done), maxLines = 1)
                    }
                }

                if (candidates.isEmpty()) {
                    Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                        Text(
                            text = stringResource(R.string.tv_failover_pool_empty),
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                } else {
                    LazyVerticalGrid(
                        columns = GridCells.Fixed(2),
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                        contentPadding = PaddingValues(vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        items(candidates, key = { it.id }) { node ->
                            val checked = node.id in selectedIds
                            val latency = latencies[node.id]
                            TvSelectableCard(
                                title = node.name,
                                subtitle = node.protocol.label,
                                selected = checked,
                                onClick = { onToggleNode(node.id) },
                                leading = { Checkbox(checked = checked, onCheckedChange = null) },
                                trailing = {
                                    val semantic = LocalSemanticColors.current
                                    val (text, color) = when {
                                        latency == null -> "—" to semantic.latencyDead
                                        latency.failed -> stringResource(R.string.tv_latency_failed) to semantic.latencySlow
                                        latency.millis < 150 -> "${latency.millis} ms" to semantic.latencyFast
                                        latency.millis < 400 -> "${latency.millis} ms" to semantic.latencyMedium
                                        else -> "${latency.millis} ms" to semantic.latencySlow
                                    }
                                    Text(text, style = MonoStyle, color = color, maxLines = 1)
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun TvSplitTunnelDialog(
    settings: AppSettings,
    appsRevision: Long,
    onModeChange: (SplitTunnelMode) -> Unit,
    onTogglePackage: (String) -> Unit,
    onClearPackages: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    var showSystem by rememberSaveable { mutableStateOf(false) }
    val firstFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { firstFocus.requestFocus() } }

    val apps by produceState<List<TvInstalledApp>?>(
        initialValue = null,
        key1 = context,
        key2 = appsRevision,
    ) {
        value = withContext(Dispatchers.IO) {
            loadTvInstalledApps(context.packageManager, context.packageName)
        }
    }

    val visibleApps = remember(apps, showSystem, settings.splitTunnelPackages) {
        apps?.let { filterVisibleTvApps(it, showSystem, settings.splitTunnelPackages) }
    }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(
            modifier = Modifier.fillMaxWidth(0.88f).fillMaxHeight(0.86f),
            shape = RoundedCornerShape(40.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
        ) {
            Column(Modifier.fillMaxSize().padding(34.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.tv_split_tunnel),
                            style = MaterialTheme.typography.headlineMedium,
                        )
                        Spacer(Modifier.height(2.dp))
                        val modeHint = stringResource(
                            when (settings.splitTunnelMode) {
                                SplitTunnelMode.Off -> SharedR.string.split_tunnel_off_hint
                                SplitTunnelMode.AllowList -> SharedR.string.split_tunnel_allow_hint
                                SplitTunnelMode.BlockList -> SharedR.string.split_tunnel_block_hint
                            },
                        )
                        val countNote = stringResource(
                            R.string.tv_split_tunnel_selected_count,
                            settings.splitTunnelPackages.size,
                        )
                        Text(
                            text = "$modeHint · $countNote",
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    TvControlChip(
                        label = stringResource(R.string.tv_split_tunnel_system_apps),
                        selected = showSystem,
                        onClick = { showSystem = !showSystem },
                    )
                    if (settings.splitTunnelPackages.isNotEmpty()) {
                        OutlinedButton(onClick = onClearPackages) {
                            Text(stringResource(R.string.tv_split_tunnel_clear), maxLines = 1)
                        }
                    }
                    Button(
                        onClick = onDismiss,
                        modifier = Modifier.focusRequester(firstFocus),
                    ) {
                        Text(stringResource(R.string.tv_filter_done), maxLines = 1)
                    }
                }

                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    SplitTunnelMode.entries.forEach { mode ->
                        TvControlChip(
                            label = stringResource(mode.labelRes),
                            selected = settings.splitTunnelMode == mode,
                            onClick = { onModeChange(mode) },
                            modifier = Modifier.weight(1f),
                        )
                    }
                }

                when {
                    visibleApps == null -> {
                        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(14.dp),
                            ) {
                                ShapeSpinner(color = MaterialTheme.colorScheme.primary, size = 30.dp)
                                Text(
                                    text = stringResource(R.string.tv_split_tunnel_loading),
                                    style = MaterialTheme.typography.titleMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                    visibleApps.isEmpty() -> {
                        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                            Text(
                                text = stringResource(R.string.tv_split_tunnel_empty),
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    else -> {
                        LazyVerticalGrid(
                            columns = GridCells.Fixed(2),
                            modifier = Modifier.weight(1f).fillMaxWidth(),
                            contentPadding = PaddingValues(vertical = 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            items(visibleApps, key = { it.packageName }) { app ->
                                val checked = app.packageName in settings.splitTunnelPackages
                                val subtitle = if (app.isSystem) {
                                    "${app.packageName} · ${stringResource(R.string.tv_split_tunnel_system_tag)}"
                                } else {
                                    app.packageName
                                }
                                TvSelectableCard(
                                    title = app.label,
                                    subtitle = subtitle,
                                    selected = checked,
                                    onClick = {
                                        if (isTvSplitTunnelSelectable(app.packageName, context.packageName)) {
                                            onTogglePackage(app.packageName)
                                        }
                                    },
                                    leading = { TvAppIcon(app.packageName) },
                                    trailing = { Checkbox(checked = checked, onCheckedChange = null) },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TvAppIcon(packageName: String) {
    val context = LocalContext.current
    val painter by produceState<BitmapPainter?>(initialValue = null, packageName) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                BitmapPainter(
                    context.packageManager.getApplicationIcon(packageName)
                        .toBitmap(72, 72)
                        .asImageBitmap(),
                )
            }.getOrNull()
        }
    }
    val current = painter
    if (current != null) {
        Image(painter = current, contentDescription = null, modifier = Modifier.size(34.dp))
    } else {
        Spacer(Modifier.size(34.dp))
    }
}

@Composable
internal fun TvCustomRulesDialog(
    rules: CustomRules,
    onClearAll: () -> Unit,
    onDismiss: () -> Unit,
) {
    val firstFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { firstFocus.requestFocus() } }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(
            modifier = Modifier.fillMaxWidth(0.84f).fillMaxHeight(0.84f),
            shape = RoundedCornerShape(40.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
        ) {
            Column(Modifier.fillMaxSize().padding(36.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.tv_custom_rules_title),
                            style = MaterialTheme.typography.headlineMedium,
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = stringResource(
                                R.string.tv_custom_rules_summary,
                                rules.direct.size,
                                rules.proxy.size,
                                rules.block.size,
                            ),
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (!rules.isEmpty) {
                        OutlinedButton(onClick = onClearAll) {
                            Text(stringResource(R.string.tv_custom_rules_clear_all), maxLines = 1)
                        }
                    }
                    Button(
                        onClick = onDismiss,
                        modifier = Modifier.focusRequester(firstFocus),
                    ) {
                        Text(stringResource(R.string.tv_close), maxLines = 1)
                    }
                }

                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(22.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHighest,
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.SettingsRemote,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(26.dp),
                        )
                        Text(
                            text = stringResource(R.string.tv_custom_rules_phone_hint),
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                if (rules.isEmpty) {
                    Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                        Text(
                            text = stringResource(R.string.tv_custom_rules_empty),
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                } else {
                    val semantic = LocalSemanticColors.current
                    LazyColumn(
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        contentPadding = PaddingValues(vertical = 4.dp),
                    ) {
                        if (rules.proxy.isNotEmpty()) {
                            item(key = "hdr-proxy") {
                                Text(
                                    text = stringResource(R.string.tv_custom_rules_bucket_proxy, rules.proxy.size),
                                    style = MaterialTheme.typography.titleMedium,
                                    color = semantic.connected,
                                    modifier = Modifier.padding(top = 6.dp, start = 4.dp),
                                )
                            }
                            items(rules.proxy, key = { "proxy:$it" }) { entry ->
                                TvReadOnlyRuleRow(entry = entry, badgeColor = semantic.connected)
                            }
                        }
                        if (rules.direct.isNotEmpty()) {
                            item(key = "hdr-direct") {
                                Text(
                                    text = stringResource(R.string.tv_custom_rules_bucket_direct, rules.direct.size),
                                    style = MaterialTheme.typography.titleMedium,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.padding(top = 6.dp, start = 4.dp),
                                )
                            }
                            items(rules.direct, key = { "direct:$it" }) { entry ->
                                TvReadOnlyRuleRow(entry = entry, badgeColor = MaterialTheme.colorScheme.primary)
                            }
                        }
                        if (rules.block.isNotEmpty()) {
                            item(key = "hdr-block") {
                                Text(
                                    text = stringResource(R.string.tv_custom_rules_bucket_block, rules.block.size),
                                    style = MaterialTheme.typography.titleMedium,
                                    color = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.padding(top = 6.dp, start = 4.dp),
                                )
                            }
                            items(rules.block, key = { "block:$it" }) { entry ->
                                TvReadOnlyRuleRow(entry = entry, badgeColor = MaterialTheme.colorScheme.error)
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Focusable read-only row so long rule lists remain smoothly scrollable with a TV D-pad. */
@Composable
private fun TvReadOnlyRuleRow(
    entry: String,
    badgeColor: androidx.compose.ui.graphics.Color,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    Surface(
        modifier = Modifier.fillMaxWidth().focusable(interactionSource = interaction),
        shape = RoundedCornerShape(18.dp),
        color = if (focused) MaterialTheme.colorScheme.primaryContainer
        else MaterialTheme.colorScheme.surfaceContainerLow,
        border = if (focused) BorderStroke(2.dp, MaterialTheme.colorScheme.primary) else null,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = "•",
                style = MaterialTheme.typography.titleMedium,
                color = badgeColor,
            )
            Text(
                text = entry.removePrefix("domain:"),
                style = MaterialTheme.typography.bodyLarge,
                fontFamily = FontFamily.Monospace,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

internal enum class EditableSetting {
    RemoteDns,
    DirectDns,
    Mtu,
    ResolveDohUrl,
    ProbeUrl,
    ProbeTimeout,
    FragmentLength,
    FragmentInterval,
    FragmentMaxChunks,
}

@Composable
internal fun TvEditSettingDialog(
    field: EditableSetting,
    value: String,
    onValueChange: (String) -> Unit,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    val titleRes = when (field) {
        EditableSetting.RemoteDns -> R.string.tv_remote_dns
        EditableSetting.DirectDns -> R.string.tv_direct_dns
        EditableSetting.Mtu -> R.string.tv_mtu
        EditableSetting.ResolveDohUrl -> R.string.tv_resolve_doh_url
        EditableSetting.ProbeUrl -> R.string.tv_probe_url
        EditableSetting.ProbeTimeout -> R.string.tv_probe_timeout
        EditableSetting.FragmentLength -> R.string.tv_fragment_length
        EditableSetting.FragmentInterval -> R.string.tv_fragment_interval
        EditableSetting.FragmentMaxChunks -> R.string.tv_fragment_max_split
    }
    val hint = when (field) {
        EditableSetting.RemoteDns -> stringResource(SharedR.string.settings_remote_dns_hint)
        EditableSetting.DirectDns -> stringResource(SharedR.string.settings_direct_dns_hint)
        EditableSetting.Mtu -> stringResource(R.string.tv_mtu_hint)
        EditableSetting.ResolveDohUrl -> stringResource(SharedR.string.settings_resolve_doh_url_hint)
        EditableSetting.ProbeUrl -> stringResource(SharedR.string.settings_probe_url_hint)
        EditableSetting.ProbeTimeout -> stringResource(R.string.tv_probe_timeout_hint)
        EditableSetting.FragmentLength -> stringResource(SharedR.string.settings_fragment_length_hint)
        EditableSetting.FragmentInterval -> stringResource(SharedR.string.settings_fragment_interval_hint)
        EditableSetting.FragmentMaxChunks -> stringResource(SharedR.string.settings_fragment_max_split_hint)
    }
    val errorText = when (field) {
        EditableSetting.RemoteDns, EditableSetting.DirectDns ->
            stringResource(SharedR.string.settings_dns_empty_error)
        EditableSetting.Mtu -> stringResource(R.string.tv_mtu_error)
        EditableSetting.ResolveDohUrl -> stringResource(SharedR.string.settings_resolve_doh_url_error)
        EditableSetting.ProbeUrl -> stringResource(SharedR.string.settings_probe_url_error)
        EditableSetting.ProbeTimeout -> stringResource(R.string.tv_probe_timeout_error)
        EditableSetting.FragmentLength -> stringResource(SharedR.string.settings_fragment_length_error)
        EditableSetting.FragmentInterval -> stringResource(SharedR.string.settings_fragment_interval_error)
        EditableSetting.FragmentMaxChunks -> stringResource(SharedR.string.settings_fragment_max_split_error)
    }
    val valid = when (field) {
        EditableSetting.RemoteDns, EditableSetting.DirectDns -> TvSettingsValidation.isValidDns(value)
        EditableSetting.Mtu -> TvSettingsValidation.parseMtu(value) != null
        EditableSetting.ResolveDohUrl -> TvSettingsValidation.isValidDohUrl(value)
        EditableSetting.ProbeUrl -> TvSettingsValidation.isValidProbeUrl(value)
        EditableSetting.ProbeTimeout -> TvSettingsValidation.parseProbeTimeoutMillis(value) != null
        EditableSetting.FragmentLength -> AppSettings.isValidFragmentLength(value)
        EditableSetting.FragmentInterval -> AppSettings.isValidFragmentInterval(value)
        EditableSetting.FragmentMaxChunks -> AppSettings.isValidFragmentMaxChunks(value)
    }
    val keyboardType = when (field) {
        EditableSetting.Mtu, EditableSetting.ProbeTimeout -> KeyboardType.Number
        EditableSetting.ResolveDohUrl, EditableSetting.ProbeUrl,
        EditableSetting.RemoteDns, EditableSetting.DirectDns,
        -> KeyboardType.Uri
        else -> KeyboardType.Ascii
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(titleRes)) },
        text = {
            OutlinedTextField(
                value = value,
                onValueChange = onValueChange,
                singleLine = true,
                isError = !valid,
                supportingText = { Text(if (valid) hint else errorText) },
                keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(value) },
                enabled = valid,
            ) { Text(stringResource(R.string.tv_save)) }
        },
        dismissButton = {
            OutlinedButton(onClick = onDismiss) { Text(stringResource(R.string.tv_cancel)) }
        },
    )
}
