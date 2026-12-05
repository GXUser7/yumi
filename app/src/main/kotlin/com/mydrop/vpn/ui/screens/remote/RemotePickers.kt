package com.mydrop.vpn.ui.screens.remote

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.ToggleButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.mydrop.vpn.core.model.CustomRules
import com.mydrop.vpn.core.model.FailoverGroup
import com.mydrop.vpn.core.model.LatencyResult
import com.mydrop.vpn.core.model.SplitTunnelMode
import com.mydrop.vpn.remote.RemoteApp
import com.mydrop.vpn.remote.RemoteNode
import com.mydrop.vpn.shared.R
import com.mydrop.vpn.ui.components.LatencyChip
import com.mydrop.vpn.ui.components.ProtocolBadge
import com.mydrop.vpn.ui.components.TonalIconButton
import com.mydrop.vpn.ui.format.pluralServers
import com.mydrop.vpn.ui.screens.settings.ChoiceButton

internal const val REMOTE_MIN_MTU = 1280
internal const val REMOTE_MAX_MTU = 9000
internal const val REMOTE_MIN_PROBE_TIMEOUT_MILLIS = 1_000
internal const val REMOTE_MAX_PROBE_TIMEOUT_MILLIS = 30_000

internal fun isValidRemoteMtu(raw: String): Boolean =
    raw.trim().toIntOrNull() in REMOTE_MIN_MTU..REMOTE_MAX_MTU

internal fun isValidRemoteProbeTimeout(raw: String): Boolean =
    raw.trim().toIntOrNull() in REMOTE_MIN_PROBE_TIMEOUT_MILLIS..REMOTE_MAX_PROBE_TIMEOUT_MILLIS

internal fun filterRemoteApps(
    apps: List<RemoteApp>,
    query: String,
    showSystem: Boolean,
): List<RemoteApp> {
    val normalized = query.trim().lowercase()
    return apps
        .asSequence()
        .filter { showSystem || !it.system }
        .filter { app ->
            normalized.isEmpty() ||
                app.label.lowercase().contains(normalized) ||
                app.packageName.lowercase().contains(normalized)
        }
        .sortedWith(
            compareBy<RemoteApp> { it.system }
                .thenBy { it.label.lowercase() }
                .thenBy { it.packageName },
        )
        .toList()
}

internal fun effectiveSplitTunnelCount(
    selectedPackages: Set<String>,
    apps: List<RemoteApp>,
): Int {
    if (apps.isEmpty()) return selectedPackages.size
    val installed = apps.mapTo(HashSet(apps.size)) { it.packageName }
    return selectedPackages.count { it in installed }
}

internal fun filterRemoteFailoverNodes(
    nodes: List<RemoteNode>,
    query: String,
): List<RemoteNode> {
    val normalized = query.trim()
    if (normalized.isEmpty()) return nodes
    return nodes.filter { node ->
        node.name.contains(normalized, ignoreCase = true) ||
            node.group.contains(normalized, ignoreCase = true) ||
            node.protocol.label.contains(normalized, ignoreCase = true)
    }
}

internal fun effectiveFailoverPoolCount(
    selectedIds: Set<String>,
    nodes: List<RemoteNode>,
): Int {
    if (nodes.isEmpty()) return selectedIds.size
    val available = nodes.mapTo(HashSet(nodes.size)) { it.id }
    return selectedIds.count { it in available }
}

internal fun addRemoteCustomRule(
    rules: CustomRules,
    action: CustomRules.Action,
    raw: String,
): CustomRules? {
    val normalized = CustomRules.normalize(raw) ?: return null
    return rules.adding(action, normalized)
}

internal fun splitRemoteRuleEntry(entry: String): Pair<String?, String> {
    if (entry.startsWith("domain:")) return null to entry.removePrefix("domain:")
    val colon = entry.indexOf(':')
    if (colon in 1..10) {
        val prefix = entry.substring(0, colon)
        if (prefix in setOf("full", "keyword", "regexp", "geosite", "geoip")) {
            return prefix to entry.substring(colon + 1)
        }
    }
    return null to entry
}

/* ── TV Split Tunneling Apps Sheet ──────────────────────────────────────────────────────── */

@Composable
internal fun RemoteSplitTunnelAppsSheet(
    mode: SplitTunnelMode,
    apps: List<RemoteApp>,
    selectedPackages: Set<String>,
    online: Boolean,
    onApply: (SplitTunnelMode, Set<String>) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var query by rememberSaveable { mutableStateOf("") }
    var showSystem by rememberSaveable {
        mutableStateOf(apps.any { it.system && it.packageName in selectedPackages })
    }
    var draftMode by remember(mode) { mutableStateOf(mode) }
    var draftPackages by remember(selectedPackages) { mutableStateOf(selectedPackages) }

    val systemCount = remember(apps) { apps.count { it.system } }
    val filteredApps = remember(apps, query, showSystem) {
        filterRemoteApps(apps = apps, query = query, showSystem = showSystem)
    }
    val selectedCount = remember(draftPackages, apps) {
        effectiveSplitTunnelCount(draftPackages, apps)
    }
    val listEnabled = draftMode != SplitTunnelMode.Off

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        shape = RoundedCornerShape(topStart = 30.dp, topEnd = 30.dp),
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        dragHandle = { BottomSheetDefaults.DragHandle() },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .navigationBarsPadding()
                .imePadding(),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.remote_tv_apps_title),
                        style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                    )
                    Text(
                        text = stringResource(R.string.remote_tv_apps_selected_count, selectedCount),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (draftPackages.isNotEmpty() && listEnabled) {
                    TextButton(onClick = { draftPackages = emptySet() }) {
                        Text(stringResource(R.string.action_clear))
                    }
                }
            }

            Spacer(Modifier.height(10.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                SplitTunnelMode.entries.forEach { entry ->
                    ChoiceButton(
                        label = stringResource(entry.labelRes),
                        checked = draftMode == entry,
                        onClick = { draftMode = entry },
                    )
                }
            }

            Spacer(Modifier.height(6.dp))

            Text(
                text = stringResource(
                    when (draftMode) {
                        SplitTunnelMode.Off -> R.string.split_tunnel_off_hint
                        SplitTunnelMode.AllowList -> R.string.split_tunnel_allow_hint
                        SplitTunnelMode.BlockList -> R.string.split_tunnel_block_hint
                    },
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Spacer(Modifier.height(10.dp))

            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                modifier = Modifier.fillMaxWidth(),
                placeholder = { Text(stringResource(R.string.split_tunnel_search)) },
                leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                trailingIcon = {
                    if (query.isNotEmpty()) {
                        IconButton(onClick = { query = "" }) {
                            Icon(Icons.Rounded.Close, contentDescription = stringResource(R.string.action_clear))
                        }
                    }
                },
                singleLine = true,
                enabled = listEnabled && apps.isNotEmpty(),
                shape = RoundedCornerShape(16.dp),
            )

            if (systemCount > 0) {
                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    ToggleButton(
                        checked = showSystem,
                        onCheckedChange = { showSystem = it },
                        enabled = listEnabled,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    ) {
                        if (showSystem) {
                            Icon(
                                imageVector = Icons.Rounded.Check,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(Modifier.width(6.dp))
                        }
                        Text(
                            text = "${stringResource(R.string.remote_tv_apps_show_system)} · $systemCount",
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 1,
                        )
                    }
                }
            }

            Spacer(Modifier.height(10.dp))

            when {
                apps.isEmpty() -> {
                    Text(
                        text = stringResource(R.string.remote_tv_apps_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 28.dp, horizontal = 8.dp),
                    )
                }

                filteredApps.isEmpty() -> {
                    Text(
                        text = stringResource(R.string.remote_tv_apps_not_found, query.trim()),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 28.dp, horizontal = 8.dp),
                    )
                }

                else -> {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 360.dp)
                            .alpha(if (listEnabled) 1f else 0.55f),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                        contentPadding = PaddingValues(bottom = 8.dp),
                    ) {
                        items(filteredApps, key = { it.packageName }) { app ->
                            val checked = app.packageName in draftPackages
                            RemoteAppRow(
                                app = app,
                                checked = checked,
                                enabled = listEnabled,
                                onToggle = {
                                    draftPackages = if (checked) {
                                        draftPackages - app.packageName
                                    } else {
                                        draftPackages + app.packageName
                                    }
                                },
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.height(10.dp))

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 14.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = onDismiss) {
                    Text(stringResource(R.string.action_cancel))
                }
                Button(
                    onClick = {
                        if (draftMode != mode || draftPackages != selectedPackages) {
                            onApply(draftMode, draftPackages)
                        }
                        onDismiss()
                    },
                    enabled = online,
                    shape = RoundedCornerShape(24.dp),
                ) {
                    Text(stringResource(R.string.action_save))
                }
            }
        }
    }
}

@Composable
private fun RemoteAppRow(
    app: RemoteApp,
    checked: Boolean,
    enabled: Boolean,
    onToggle: () -> Unit,
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .clickable(enabled = enabled, onClick = onToggle),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (checked) {
                MaterialTheme.colorScheme.secondaryContainer
            } else {
                MaterialTheme.colorScheme.surfaceContainerHigh
            },
        ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 8.dp, top = 8.dp, bottom = 8.dp, end = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Checkbox(
                checked = checked,
                onCheckedChange = { onToggle() },
                enabled = enabled,
            )
            Column(Modifier.weight(1f)) {
                Text(
                    text = app.label,
                    style = MaterialTheme.typography.bodyLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = app.packageName,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (app.system) {
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHighest,
                ) {
                    Text(
                        text = stringResource(R.string.remote_tv_apps_system_badge),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                    )
                }
            }
        }
    }
}

/* ── TV Failover Pool Picker Sheet ──────────────────────────────────────────────────────── */

@Composable
internal fun RemoteFailoverPoolSheet(
    nodes: List<RemoteNode>,
    selectedIds: Set<String>,
    online: Boolean,
    onSave: (Set<String>) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var query by rememberSaveable { mutableStateOf("") }
    var draftIds by remember(selectedIds) { mutableStateOf(selectedIds) }

    val filteredNodes = remember(nodes, query) { filterRemoteFailoverNodes(nodes, query) }
    val selectedCount = remember(draftIds, nodes) { effectiveFailoverPoolCount(draftIds, nodes) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        shape = RoundedCornerShape(topStart = 30.dp, topEnd = 30.dp),
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        dragHandle = { BottomSheetDefaults.DragHandle() },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .navigationBarsPadding()
                .imePadding(),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.remote_failover_pool_title),
                        style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                    )
                    Text(
                        text = if (selectedCount == 0) {
                            stringResource(R.string.failover_automatic)
                        } else {
                            stringResource(R.string.failover_chosen, pluralServers(selectedCount))
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (draftIds.isNotEmpty()) {
                    TextButton(onClick = { draftIds = emptySet() }) {
                        Text(stringResource(R.string.action_clear))
                    }
                }
            }

            Spacer(Modifier.height(6.dp))

            Text(
                text = stringResource(R.string.failover_explanation, FailoverGroup.MAX_GROUP),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            if (nodes.isNotEmpty()) {
                Spacer(Modifier.height(10.dp))
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = { Text(stringResource(R.string.remote_failover_search)) },
                    leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                    trailingIcon = {
                        if (query.isNotEmpty()) {
                            IconButton(onClick = { query = "" }) {
                                Icon(Icons.Rounded.Close, contentDescription = stringResource(R.string.action_clear))
                            }
                        }
                    },
                    singleLine = true,
                    shape = RoundedCornerShape(16.dp),
                )
            }

            Spacer(Modifier.height(10.dp))

            when {
                nodes.isEmpty() -> {
                    Text(
                        text = stringResource(R.string.failover_no_servers),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 28.dp, horizontal = 8.dp),
                    )
                }

                filteredNodes.isEmpty() -> {
                    Text(
                        text = stringResource(R.string.servers_empty_filtered),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 28.dp, horizontal = 8.dp),
                    )
                }

                else -> {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 360.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                        contentPadding = PaddingValues(bottom = 8.dp),
                    ) {
                        items(filteredNodes, key = { it.id }) { node ->
                            val checked = node.id in draftIds
                            RemoteFailoverNodeRow(
                                node = node,
                                checked = checked,
                                onToggle = {
                                    draftIds = if (checked) draftIds - node.id else draftIds + node.id
                                },
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.height(10.dp))

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 14.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = onDismiss) {
                    Text(stringResource(R.string.action_cancel))
                }
                Button(
                    onClick = {
                        if (draftIds != selectedIds) {
                            onSave(draftIds)
                        }
                        onDismiss()
                    },
                    enabled = online,
                    shape = RoundedCornerShape(24.dp),
                ) {
                    Text(stringResource(R.string.action_save))
                }
            }
        }
    }
}

@Composable
private fun RemoteFailoverNodeRow(
    node: RemoteNode,
    checked: Boolean,
    onToggle: () -> Unit,
) {
    val millis = node.latencyMillis
    val latencyResult = remember(node.id, millis, node.latencyFailed) {
        when {
            node.latencyFailed -> LatencyResult(node.id, 0, 0L, failed = true)
            millis != null -> LatencyResult(node.id, millis, 0L, failed = false)
            else -> null
        }
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .clickable(onClick = onToggle),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (checked) {
                MaterialTheme.colorScheme.secondaryContainer
            } else {
                MaterialTheme.colorScheme.surfaceContainerHigh
            },
        ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 8.dp, top = 8.dp, bottom = 8.dp, end = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Checkbox(checked = checked, onCheckedChange = { onToggle() })
            Column(Modifier.weight(1f)) {
                Text(
                    text = node.name,
                    style = MaterialTheme.typography.bodyLarge,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(3.dp))
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ProtocolBadge(node.protocol)
                    if (node.group.isNotBlank()) {
                        Text(
                            text = node.group,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
            LatencyChip(
                result = latencyResult,
                isMeasuring = false,
                unmeasurableHint = node.protocol.isQuicBased,
            )
        }
    }
}

/* ── TV Custom Rules Editor Sheet ───────────────────────────────────────────────────────── */

@Composable
internal fun RemoteCustomRulesSheet(
    rules: CustomRules,
    online: Boolean,
    onUpdateRules: (CustomRules) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var selectedActionIndex by rememberSaveable { mutableIntStateOf(0) }
    var draft by rememberSaveable { mutableStateOf("") }
    var rejected by rememberSaveable { mutableStateOf(false) }
    var localRules by remember(rules) { mutableStateOf(rules) }

    val actions = CustomRules.Action.entries
    val selectedAction = actions[selectedActionIndex]
    val entries = localRules.of(selectedAction)

    fun submit() {
        if (!online) return
        if (draft.isBlank()) {
            rejected = false
            return
        }
        val next = addRemoteCustomRule(localRules, selectedAction, draft)
        if (next != null) {
            localRules = next
            draft = ""
            rejected = false
            onUpdateRules(next)
        } else {
            rejected = true
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        shape = RoundedCornerShape(topStart = 30.dp, topEnd = 30.dp),
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        dragHandle = { BottomSheetDefaults.DragHandle() },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .navigationBarsPadding()
                .imePadding(),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.custom_rules_title),
                        style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                    )
                    Text(
                        text = stringResource(R.string.custom_rules_subtitle),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                TonalIconButton(
                    icon = Icons.Rounded.Close,
                    contentDescription = stringResource(R.string.action_close),
                    onClick = onDismiss,
                )
            }

            Spacer(Modifier.height(12.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                actions.forEachIndexed { index, action ->
                    val count = localRules.of(action).size
                    val base = stringResource(action.remoteLabelRes())
                    val label = if (count > 0) "$base · $count" else base
                    ToggleButton(
                        checked = selectedActionIndex == index,
                        onCheckedChange = { selectedActionIndex = index },
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                    ) {
                        Text(
                            text = label,
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            Spacer(Modifier.height(10.dp))

            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                ),
            ) {
                Column(Modifier.padding(14.dp)) {
                    OutlinedTextField(
                        value = draft,
                        onValueChange = {
                            draft = it
                            rejected = false
                        },
                        label = { Text(stringResource(R.string.custom_rules_input_label)) },
                        supportingText = {
                            Text(
                                stringResource(
                                    if (rejected) R.string.custom_rules_input_error else R.string.custom_rules_input_hint,
                                ),
                            )
                        },
                        isError = rejected,
                        enabled = online,
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Uri,
                            imeAction = ImeAction.Done,
                        ),
                        keyboardActions = KeyboardActions(onDone = { submit() }),
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = stringResource(R.string.custom_rules_priority_note),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f),
                        )
                        Spacer(Modifier.width(10.dp))
                        FilledTonalButton(
                            onClick = ::submit,
                            enabled = online && draft.isNotBlank(),
                        ) {
                            Text(stringResource(R.string.action_add))
                        }
                    }
                }
            }

            Spacer(Modifier.height(10.dp))

            if (entries.isEmpty()) {
                Text(
                    text = stringResource(R.string.custom_rules_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 24.dp, horizontal = 8.dp),
                )
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 300.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                    contentPadding = PaddingValues(bottom = 16.dp),
                ) {
                    items(entries, key = { "${selectedAction.name}:$it" }) { entry ->
                        RemoteCustomRuleRow(
                            entry = entry,
                            enabled = online,
                            onRemove = {
                                val next = localRules.removing(selectedAction, entry)
                                localRules = next
                                onUpdateRules(next)
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun RemoteCustomRuleRow(
    entry: String,
    enabled: Boolean,
    onRemove: () -> Unit,
) {
    val (prefix, body) = remember(entry) { splitRemoteRuleEntry(entry) }
    val isIp = remember(entry) { CustomRules.isAddress(entry) && prefix == null }

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 14.dp, top = 8.dp, bottom = 8.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (prefix != null) {
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHighest,
                ) {
                    Text(
                        text = prefix,
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    )
                }
            }
            Text(
                text = body,
                style = MaterialTheme.typography.bodyLarge,
                fontFamily = if (isIp) FontFamily.Monospace else null,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            IconButton(onClick = onRemove, enabled = enabled) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = stringResource(R.string.action_delete),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

private fun CustomRules.Action.remoteLabelRes(): Int = when (this) {
    CustomRules.Action.Proxy -> R.string.custom_rules_action_proxy
    CustomRules.Action.Direct -> R.string.custom_rules_action_direct
    CustomRules.Action.Block -> R.string.custom_rules_action_block
}
