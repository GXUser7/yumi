package com.mydrop.vpn.ui.screens.remote

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.AltRoute
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.LinkOff
import androidx.compose.material.icons.rounded.NetworkPing
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Router
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Spa
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.Tv
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.ToggleButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.mydrop.vpn.core.model.AppLanguage
import com.mydrop.vpn.core.model.FragmentMode
import com.mydrop.vpn.core.model.Palette
import com.mydrop.vpn.core.model.PingMode
import com.mydrop.vpn.core.model.ProbeTargets
import com.mydrop.vpn.core.model.RoutingMode
import com.mydrop.vpn.core.model.SettingsMode
import com.mydrop.vpn.core.model.SplitTunnelMode
import com.mydrop.vpn.core.model.ThemeMode
import com.mydrop.vpn.core.model.Visualizer
import com.mydrop.vpn.data.RemoteConsoleState
import com.mydrop.vpn.data.RemoteLinkState
import com.mydrop.vpn.data.ServerAddressResolver
import com.mydrop.vpn.remote.RemoteApp
import com.mydrop.vpn.remote.RemoteNode
import com.mydrop.vpn.remote.RemoteSettings
import com.mydrop.vpn.remote.RemoteSettingsPatch
import com.mydrop.vpn.shared.R
import com.mydrop.vpn.ui.components.ScreenHeader
import com.mydrop.vpn.ui.components.TonalIconButton
import com.mydrop.vpn.ui.screens.settings.ChoiceButton
import com.mydrop.vpn.ui.screens.settings.DependentGroup
import com.mydrop.vpn.ui.screens.settings.FragmentPreset
import com.mydrop.vpn.ui.screens.settings.FragmentationSettings
import com.mydrop.vpn.ui.screens.settings.GroupDivider
import com.mydrop.vpn.ui.screens.settings.LocalShowRecommendedBadges
import com.mydrop.vpn.ui.screens.settings.NavigationRow
import com.mydrop.vpn.ui.screens.settings.SettingsSection
import com.mydrop.vpn.ui.screens.settings.SwitchRow
import com.mydrop.vpn.ui.screens.settings.TlsFingerprintSetting
import com.mydrop.vpn.ui.screens.settings.ValidatedField
import com.mydrop.vpn.ui.theme.scheme

private val REMOTE_UPDATE_INTERVALS = listOf(
    30 to R.string.settings_interval_30m,
    60 to R.string.settings_interval_1h,
    180 to R.string.settings_interval_3h,
    360 to R.string.settings_interval_6h,
    720 to R.string.settings_interval_12h,
    1440 to R.string.settings_interval_1d,
)

@Composable
internal fun RemoteSettingsTab(
    state: RemoteConsoleState,
    nodes: List<RemoteNode>,
    apps: List<RemoteApp>,
    darkTheme: Boolean,
    onBack: () -> Unit,
    onReconnect: () -> Unit,
    onOpenRename: () -> Unit,
    onOpenForget: () -> Unit,
    onPatchSettings: (RemoteSettingsPatch) -> Unit,
    contentPadding: PaddingValues,
    modifier: Modifier = Modifier,
    showRecommendedBadges: Boolean = true,
) {
    val bond = state.active ?: return
    val online = state.link is RemoteLinkState.Online
    val tvSettings = state.snapshot?.settings

    var showAppsSheet by rememberSaveable { mutableStateOf(false) }
    var showFailoverSheet by rememberSaveable { mutableStateOf(false) }
    var showCustomRulesSheet by rememberSaveable { mutableStateOf(false) }

    val activeAppCount = remember(tvSettings?.splitTunnelPackages, apps) {
        tvSettings?.let { effectiveSplitTunnelCount(it.splitTunnelPackages, apps) } ?: 0
    }
    val activeFailoverCount = remember(tvSettings?.failoverNodeIds, nodes) {
        tvSettings?.let { effectiveFailoverPoolCount(it.failoverNodeIds, nodes) } ?: 0
    }

    CompositionLocalProvider(LocalShowRecommendedBadges provides showRecommendedBadges) {
        LazyColumn(
            modifier = modifier.fillMaxSize(),
            contentPadding = contentPadding,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item(key = "header") {
                ScreenHeader(
                    title = stringResource(R.string.settings_title),
                    subtitle = bond.displayName,
                    modifier = Modifier.padding(bottom = 8.dp),
                    actions = {
                        TonalIconButton(Icons.Rounded.Close, stringResource(R.string.action_back), onBack)
                    },
                )
            }

            item(key = "link") {
                LinkBanner(
                    link = state.link,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            }

            item(key = "tv-management") {
                SettingsSection(
                    title = stringResource(R.string.remote_section_tv),
                    icon = Icons.Rounded.Tv,
                ) {
                    NavigationRow(
                        title = stringResource(R.string.remote_tv_alias),
                        subtitle = bond.displayName,
                        icon = Icons.Rounded.Tv,
                        onClick = onOpenRename,
                    )
                    GroupDivider()
                    NavigationRow(
                        title = stringResource(R.string.remote_tv_address),
                        subtitle = if (bond.lastHost.isNotEmpty()) {
                            "${bond.lastHost}:${bond.lastPort}"
                        } else {
                            stringResource(R.string.remote_tv_address_unknown)
                        },
                        icon = Icons.Rounded.Refresh,
                        onClick = onReconnect,
                    )
                    GroupDivider()
                    NavigationRow(
                        title = stringResource(R.string.remote_forget),
                        subtitle = bond.hostName,
                        icon = Icons.Rounded.LinkOff,
                        onClick = onOpenForget,
                    )
                }
            }

            if (tvSettings == null) {
                item(key = "legacy-settings") {
                    Card(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                        ),
                    ) {
                        Text(
                            text = stringResource(
                                if (online) R.string.remote_legacy_tv_hint else R.string.remote_offline,
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(16.dp),
                        )
                    }
                }
            } else {
                item(key = "settings-mode") {
                    Column(Modifier.alpha(if (online) 1f else 0.58f)) {
                        RemoteSettingsModeCard(
                            mode = tvSettings.settingsMode,
                            onSelect = { mode ->
                                if (online && tvSettings.settingsMode != mode) {
                                    onPatchSettings(RemoteSettingsPatch(settingsMode = mode))
                                }
                            },
                        )
                    }
                }

                if (tvSettings.settingsMode == SettingsMode.Simple) {
                    item(key = "simple-vpn") {
                        Column(Modifier.alpha(if (online) 1f else 0.58f)) {
                            SettingsSection(
                                title = stringResource(R.string.settings_simple_vpn_section),
                                icon = Icons.Rounded.Shield,
                            ) {
                                Text(
                                    text = stringResource(R.string.settings_simple_routing_label),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Spacer(Modifier.height(8.dp))
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    listOf(RoutingMode.Rules, RoutingMode.Global, RoutingMode.Direct).forEach { mode ->
                                        ChoiceButton(
                                            label = stringResource(
                                                when (mode) {
                                                    RoutingMode.Rules -> R.string.settings_simple_routing_rules
                                                    RoutingMode.Global -> R.string.settings_simple_routing_global
                                                    RoutingMode.Direct -> R.string.settings_simple_routing_direct
                                                },
                                            ),
                                            checked = tvSettings.routingMode == mode,
                                            onClick = {
                                                if (online && tvSettings.routingMode != mode) {
                                                    onPatchSettings(RemoteSettingsPatch(routingMode = mode))
                                                }
                                            },
                                        )
                                    }
                                }
                                Spacer(Modifier.height(8.dp))
                                Text(
                                    text = stringResource(
                                        when (tvSettings.routingMode) {
                                            RoutingMode.Rules -> R.string.settings_simple_routing_rules_desc
                                            RoutingMode.Global -> R.string.settings_simple_routing_global_desc
                                            RoutingMode.Direct -> R.string.settings_simple_routing_direct_desc
                                        },
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Spacer(Modifier.height(8.dp))
                                SwitchRow(
                                    title = stringResource(R.string.settings_simple_block_ads),
                                    subtitle = stringResource(R.string.settings_simple_block_ads_subtitle),
                                    checked = tvSettings.blockAds,
                                    onCheckedChange = {
                                        if (online) onPatchSettings(RemoteSettingsPatch(blockAds = it))
                                    },
                                )
                                NavigationRow(
                                    title = stringResource(R.string.settings_simple_apps),
                                    subtitle = when (tvSettings.splitTunnelMode) {
                                        SplitTunnelMode.Off -> stringResource(R.string.settings_simple_apps_all)
                                        SplitTunnelMode.AllowList ->
                                            stringResource(R.string.settings_simple_apps_allow, activeAppCount)
                                        SplitTunnelMode.BlockList ->
                                            stringResource(R.string.settings_simple_apps_block, activeAppCount)
                                    },
                                    icon = Icons.Rounded.Apps,
                                    onClick = { showAppsSheet = true },
                                )
                            }
                        }
                    }

                    item(key = "simple-auto") {
                        Column(Modifier.alpha(if (online) 1f else 0.58f)) {
                            SettingsSection(
                                title = stringResource(R.string.settings_simple_auto_section),
                                icon = Icons.Rounded.Bolt,
                            ) {
                                SwitchRow(
                                    title = stringResource(R.string.settings_simple_fastest),
                                    subtitle = stringResource(R.string.settings_simple_fastest_subtitle),
                                    checked = tvSettings.autoSelectFastest,
                                    onCheckedChange = {
                                        if (online) onPatchSettings(RemoteSettingsPatch(autoSelectFastest = it))
                                    },
                                )
                                SwitchRow(
                                    title = stringResource(R.string.settings_simple_failover),
                                    subtitle = stringResource(R.string.settings_simple_failover_subtitle),
                                    checked = tvSettings.autoFailover,
                                    onCheckedChange = {
                                        if (online) onPatchSettings(RemoteSettingsPatch(autoFailover = it))
                                    },
                                )
                                AnimatedVisibility(visible = tvSettings.autoFailover) {
                                    DependentGroup {
                                        NavigationRow(
                                            title = stringResource(R.string.settings_failover_servers),
                                            subtitle = if (activeFailoverCount == 0) {
                                                stringResource(R.string.settings_failover_auto)
                                            } else {
                                                stringResource(R.string.settings_failover_manual, activeFailoverCount)
                                            },
                                            icon = Icons.Rounded.Dns,
                                            onClick = { showFailoverSheet = true },
                                        )
                                        GroupDivider()
                                        SwitchRow(
                                            title = stringResource(R.string.settings_return_home),
                                            subtitle = stringResource(R.string.settings_return_home_subtitle),
                                            checked = tvSettings.returnHome,
                                            onCheckedChange = {
                                                if (online) onPatchSettings(RemoteSettingsPatch(returnHome = it))
                                            },
                                            recommended = true,
                                        )
                                    }
                                }
                                SwitchRow(
                                    title = stringResource(R.string.settings_simple_bypass),
                                    subtitle = stringResource(R.string.settings_simple_bypass_subtitle),
                                    checked = tvSettings.fragmentMode != FragmentMode.Off,
                                    onCheckedChange = { enabled ->
                                        if (online) {
                                            val nextMode = if (enabled) FragmentMode.TcpSegments else FragmentMode.Off
                                            onPatchSettings(RemoteSettingsPatch(fragmentMode = nextMode))
                                        }
                                    },
                                )
                                SwitchRow(
                                    title = stringResource(R.string.settings_simple_auto_update),
                                    subtitle = stringResource(R.string.settings_simple_auto_update_subtitle),
                                    checked = tvSettings.subscriptionAutoUpdate || tvSettings.subscriptionUpdateOnStart,
                                    onCheckedChange = { enabled ->
                                        if (online) {
                                            onPatchSettings(
                                                RemoteSettingsPatch(
                                                    subscriptionAutoUpdate = enabled,
                                                    subscriptionUpdateOnStart = enabled,
                                                ),
                                            )
                                        }
                                    },
                                    recommended = true,
                                )
                                SwitchRow(
                                    title = stringResource(R.string.settings_simple_boot),
                                    subtitle = stringResource(R.string.remote_simple_boot_subtitle),
                                    checked = tvSettings.autoConnectOnBoot,
                                    onCheckedChange = {
                                        if (online) onPatchSettings(RemoteSettingsPatch(autoConnectOnBoot = it))
                                    },
                                )
                            }
                        }
                    }

                    item(key = "simple-appearance") {
                        Column(Modifier.alpha(if (online) 1f else 0.58f)) {
                            RemoteAppearanceSection(
                                tvSettings = tvSettings,
                                darkTheme = darkTheme,
                                online = online,
                                onPatchSettings = onPatchSettings,
                            )
                        }
                    }

                    item(key = "simple-more") {
                        Column(Modifier.alpha(if (online) 1f else 0.58f)) {
                            RemoteSimpleMoreCard(
                                onClick = {
                                    if (online) {
                                        onPatchSettings(RemoteSettingsPatch(settingsMode = SettingsMode.Advanced))
                                    }
                                },
                            )
                        }
                    }
                } else {
                    item(key = "appearance") {
                        Column(Modifier.alpha(if (online) 1f else 0.58f)) {
                            RemoteAppearanceSection(
                                tvSettings = tvSettings,
                                darkTheme = darkTheme,
                                online = online,
                                onPatchSettings = onPatchSettings,
                            )
                        }
                    }

                    item(key = "routing") {
                        Column(Modifier.alpha(if (online) 1f else 0.58f)) {
                            SettingsSection(
                                title = stringResource(R.string.settings_routing),
                                icon = Icons.Rounded.Router,
                            ) {
                                Text(
                                    text = stringResource(R.string.remote_routing_title),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Spacer(Modifier.height(8.dp))
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    RoutingMode.entries.forEach { mode ->
                                        ChoiceButton(
                                            label = stringResource(mode.labelRes),
                                            checked = tvSettings.routingMode == mode,
                                            onClick = {
                                                if (online && tvSettings.routingMode != mode) {
                                                    onPatchSettings(RemoteSettingsPatch(routingMode = mode))
                                                }
                                            },
                                        )
                                    }
                                }
                                Spacer(Modifier.height(6.dp))
                                Text(
                                    text = stringResource(tvSettings.routingMode.descriptionRes),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )

                                Spacer(Modifier.height(6.dp))

                                SwitchRow(
                                    title = stringResource(R.string.settings_provider_routing),
                                    subtitle = stringResource(R.string.settings_provider_routing_subtitle),
                                    checked = tvSettings.providerRouting,
                                    onCheckedChange = {
                                        if (online) onPatchSettings(RemoteSettingsPatch(providerRouting = it))
                                    },
                                    recommended = true,
                                )
                                SwitchRow(
                                    title = stringResource(R.string.settings_bypass_lan),
                                    subtitle = stringResource(R.string.settings_bypass_lan_subtitle),
                                    checked = tvSettings.bypassLan,
                                    onCheckedChange = {
                                        if (online) onPatchSettings(RemoteSettingsPatch(bypassLan = it))
                                    },
                                    recommended = true,
                                )
                                SwitchRow(
                                    title = stringResource(R.string.settings_block_ads),
                                    subtitle = stringResource(R.string.settings_block_ads_subtitle),
                                    checked = tvSettings.blockAds,
                                    onCheckedChange = {
                                        if (online) onPatchSettings(RemoteSettingsPatch(blockAds = it))
                                    },
                                )
                                SwitchRow(
                                    title = stringResource(R.string.settings_block_quic),
                                    subtitle = stringResource(R.string.settings_block_quic_subtitle),
                                    checked = tvSettings.blockQuic,
                                    onCheckedChange = {
                                        if (online) onPatchSettings(RemoteSettingsPatch(blockQuic = it))
                                    },
                                    recommended = true,
                                )

                                Spacer(Modifier.height(8.dp))
                                GroupDivider()
                                Spacer(Modifier.height(10.dp))

                                Text(
                                    text = stringResource(R.string.settings_split_tunnel),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Spacer(Modifier.height(8.dp))
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    SplitTunnelMode.entries.forEach { mode ->
                                        ChoiceButton(
                                            label = stringResource(mode.labelRes),
                                            checked = tvSettings.splitTunnelMode == mode,
                                            onClick = {
                                                if (online && tvSettings.splitTunnelMode != mode) {
                                                    onPatchSettings(RemoteSettingsPatch(splitTunnelMode = mode))
                                                }
                                            },
                                        )
                                    }
                                }
                                Spacer(Modifier.height(6.dp))
                                Text(
                                    text = stringResource(
                                        when (tvSettings.splitTunnelMode) {
                                            SplitTunnelMode.Off -> R.string.split_tunnel_off_hint
                                            SplitTunnelMode.AllowList -> R.string.split_tunnel_allow_hint
                                            SplitTunnelMode.BlockList -> R.string.split_tunnel_block_hint
                                        },
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Spacer(Modifier.height(4.dp))
                                NavigationRow(
                                    title = stringResource(R.string.remote_tv_apps_title),
                                    subtitle = when (tvSettings.splitTunnelMode) {
                                        SplitTunnelMode.Off -> stringResource(R.string.settings_split_tunnel_off)
                                        SplitTunnelMode.AllowList ->
                                            stringResource(R.string.settings_split_tunnel_allow, activeAppCount)
                                        SplitTunnelMode.BlockList ->
                                            stringResource(R.string.settings_split_tunnel_block, activeAppCount)
                                    },
                                    icon = Icons.Rounded.Apps,
                                    onClick = { showAppsSheet = true },
                                )

                                GroupDivider()

                                NavigationRow(
                                    title = stringResource(R.string.settings_custom_rules),
                                    subtitle = if (tvSettings.customRules.isEmpty) {
                                        stringResource(R.string.settings_custom_rules_off)
                                    } else {
                                        stringResource(
                                            R.string.remote_custom_rules_summary,
                                            tvSettings.customRules.proxy.size,
                                            tvSettings.customRules.direct.size,
                                            tvSettings.customRules.block.size,
                                        )
                                    },
                                    icon = Icons.AutoMirrored.Rounded.AltRoute,
                                    onClick = { showCustomRulesSheet = true },
                                )
                            }
                        }
                    }

                    item(key = "tunnel") {
                        Column(Modifier.alpha(if (online) 1f else 0.58f)) {
                            SettingsSection(
                                title = stringResource(R.string.settings_tunnel),
                                icon = Icons.Rounded.Shield,
                            ) {
                                SwitchRow(
                                    title = "IPv6",
                                    subtitle = stringResource(R.string.settings_ipv6_subtitle),
                                    checked = tvSettings.enableIpv6,
                                    onCheckedChange = {
                                        if (online) onPatchSettings(RemoteSettingsPatch(enableIpv6 = it))
                                    },
                                )
                                SwitchRow(
                                    title = stringResource(R.string.settings_hijack_dns),
                                    subtitle = stringResource(R.string.settings_hijack_dns_subtitle),
                                    checked = tvSettings.hijackDns,
                                    onCheckedChange = {
                                        if (online) onPatchSettings(RemoteSettingsPatch(hijackDns = it))
                                    },
                                    recommended = true,
                                )

                                Spacer(Modifier.height(8.dp))

                                key(bond.hostId) {
                                    ValidatedField(
                                        initial = tvSettings.mtu.toString(),
                                        label = "MTU",
                                        hint = stringResource(R.string.settings_mtu_hint),
                                        error = stringResource(R.string.settings_mtu_error),
                                        isValid = ::isValidRemoteMtu,
                                        onCommit = { raw ->
                                            val mtu = raw.trim().toIntOrNull() ?: return@ValidatedField
                                            if (online && mtu != tvSettings.mtu) {
                                                onPatchSettings(RemoteSettingsPatch(mtu = mtu))
                                            }
                                        },
                                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                    )
                                }
                                Spacer(Modifier.height(16.dp))
                                TlsFingerprintSetting(
                                    selected = tvSettings.tlsFingerprint,
                                    onSelect = { fp ->
                                        if (online && tvSettings.tlsFingerprint != fp) {
                                            onPatchSettings(RemoteSettingsPatch(tlsFingerprint = fp))
                                        }
                                    },
                                )
                                Spacer(Modifier.height(16.dp))
                                var presetEpoch by remember(bond.hostId) { mutableIntStateOf(0) }
                                var pendingPreset by remember(bond.hostId) { mutableStateOf<FragmentPreset?>(null) }
                                LaunchedEffect(
                                    tvSettings.fragmentLength,
                                    tvSettings.fragmentInterval,
                                    tvSettings.fragmentMaxChunks,
                                ) {
                                    val activePreset = pendingPreset
                                    if (activePreset != null &&
                                        tvSettings.fragmentLength == activePreset.length &&
                                        tvSettings.fragmentInterval == activePreset.interval &&
                                        tvSettings.fragmentMaxChunks == activePreset.maxChunks
                                    ) {
                                        pendingPreset = null
                                    }
                                }
                                FragmentationSettings(
                                    mode = tvSettings.fragmentMode,
                                    scope = tvSettings.fragmentScope,
                                    length = pendingPreset?.length ?: tvSettings.fragmentLength,
                                    interval = pendingPreset?.interval ?: tvSettings.fragmentInterval,
                                    maxChunks = pendingPreset?.maxChunks ?: tvSettings.fragmentMaxChunks,
                                    resetKey = Pair(bond.hostId, presetEpoch),
                                    onModeChange = { mode ->
                                        if (online && tvSettings.fragmentMode != mode) {
                                            onPatchSettings(RemoteSettingsPatch(fragmentMode = mode))
                                        }
                                    },
                                    onScopeChange = { scope ->
                                        if (online && tvSettings.fragmentScope != scope) {
                                            onPatchSettings(RemoteSettingsPatch(fragmentScope = scope))
                                        }
                                    },
                                    onPresetSelect = { preset ->
                                        if (online) {
                                            pendingPreset = preset
                                            presetEpoch++
                                            onPatchSettings(
                                                RemoteSettingsPatch(
                                                    fragmentLength = preset.length,
                                                    fragmentInterval = preset.interval,
                                                    fragmentMaxChunks = preset.maxChunks,
                                                ),
                                            )
                                        }
                                    },
                                    onLengthCommit = { value ->
                                        if (online) {
                                            pendingPreset = null
                                            if (value != tvSettings.fragmentLength) {
                                                onPatchSettings(RemoteSettingsPatch(fragmentLength = value))
                                            }
                                        }
                                    },
                                    onIntervalCommit = { value ->
                                        if (online) {
                                            pendingPreset = null
                                            if (value != tvSettings.fragmentInterval) {
                                                onPatchSettings(RemoteSettingsPatch(fragmentInterval = value))
                                            }
                                        }
                                    },
                                    onMaxChunksCommit = { value ->
                                        if (online) {
                                            pendingPreset = null
                                            if (value != tvSettings.fragmentMaxChunks) {
                                                onPatchSettings(RemoteSettingsPatch(fragmentMaxChunks = value))
                                            }
                                        }
                                    },
                                )
                            }
                        }
                    }

                    item(key = "dns") {
                        Column(Modifier.alpha(if (online) 1f else 0.58f)) {
                            SettingsSection(
                                title = stringResource(R.string.settings_dns),
                                icon = Icons.Rounded.Dns,
                            ) {
                                if (tvSettings.providerRouting) {
                                    Text(
                                        text = stringResource(R.string.settings_dns_provider_note),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    Spacer(Modifier.height(8.dp))
                                }
                                key(bond.hostId) {
                                    ValidatedField(
                                        initial = tvSettings.remoteDns,
                                        label = stringResource(R.string.settings_remote_dns),
                                        hint = stringResource(R.string.settings_remote_dns_hint),
                                        error = stringResource(R.string.settings_dns_empty_error),
                                        isValid = { it.isNotBlank() },
                                        onCommit = { value ->
                                            val clean = value.trim()
                                            if (online && clean != tvSettings.remoteDns) {
                                                onPatchSettings(RemoteSettingsPatch(remoteDns = clean))
                                            }
                                        },
                                    )
                                    Spacer(Modifier.height(8.dp))
                                    ValidatedField(
                                        initial = tvSettings.directDns,
                                        label = stringResource(R.string.settings_direct_dns),
                                        hint = stringResource(R.string.settings_direct_dns_hint),
                                        error = stringResource(R.string.settings_dns_empty_error),
                                        isValid = { it.isNotBlank() },
                                        onCommit = { value ->
                                            val clean = value.trim()
                                            if (online && clean != tvSettings.directDns) {
                                                onPatchSettings(RemoteSettingsPatch(directDns = clean))
                                            }
                                        },
                                    )
                                }
                                Spacer(Modifier.height(8.dp))
                                SwitchRow(
                                    title = stringResource(R.string.settings_dns_fallback),
                                    subtitle = stringResource(R.string.settings_dns_fallback_subtitle),
                                    checked = tvSettings.dnsFallback,
                                    onCheckedChange = {
                                        if (online) onPatchSettings(RemoteSettingsPatch(dnsFallback = it))
                                    },
                                    recommended = true,
                                )
                                SwitchRow(
                                    title = stringResource(R.string.settings_resolve_server_doh),
                                    subtitle = stringResource(R.string.settings_resolve_server_doh_subtitle),
                                    checked = tvSettings.resolveServerAddress,
                                    onCheckedChange = {
                                        if (online) onPatchSettings(RemoteSettingsPatch(resolveServerAddress = it))
                                    },
                                    recommended = true,
                                )
                                AnimatedVisibility(visible = tvSettings.resolveServerAddress) {
                                    DependentGroup {
                                        Column(Modifier.padding(vertical = 10.dp)) {
                                            key(bond.hostId) {
                                                ValidatedField(
                                                    initial = tvSettings.resolveDohUrl,
                                                    label = stringResource(R.string.settings_resolve_doh_url),
                                                    hint = stringResource(R.string.settings_resolve_doh_url_hint),
                                                    error = stringResource(R.string.settings_resolve_doh_url_error),
                                                    isValid = ServerAddressResolver::isValidDohUrl,
                                                    onCommit = { value ->
                                                        val clean = value.trim()
                                                        if (online && clean != tvSettings.resolveDohUrl) {
                                                            onPatchSettings(RemoteSettingsPatch(resolveDohUrl = clean))
                                                        }
                                                    },
                                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    item(key = "ping") {
                        Column(Modifier.alpha(if (online) 1f else 0.58f)) {
                            SettingsSection(
                                title = stringResource(R.string.settings_latency),
                                icon = Icons.Rounded.NetworkPing,
                            ) {
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    PingMode.entries.forEach { mode ->
                                        ChoiceButton(
                                            label = stringResource(mode.labelRes),
                                            checked = tvSettings.pingMode == mode,
                                            onClick = {
                                                if (online && tvSettings.pingMode != mode) {
                                                    onPatchSettings(RemoteSettingsPatch(pingMode = mode))
                                                }
                                            },
                                        )
                                    }
                                }
                                Spacer(Modifier.height(8.dp))
                                Text(
                                    text = stringResource(tvSettings.pingMode.descriptionRes),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Spacer(Modifier.height(8.dp))
                                Text(
                                    text = stringResource(R.string.settings_quic_note),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Spacer(Modifier.height(12.dp))
                                key(bond.hostId) {
                                    ValidatedField(
                                        initial = tvSettings.probeUrl,
                                        label = stringResource(R.string.settings_probe_url),
                                        hint = stringResource(R.string.settings_probe_url_hint),
                                        error = stringResource(R.string.settings_probe_url_error),
                                        isValid = ProbeTargets::isValidProbeUrl,
                                        onCommit = { value ->
                                            val clean = value.trim()
                                            if (online && clean != tvSettings.probeUrl) {
                                                onPatchSettings(RemoteSettingsPatch(probeUrl = clean))
                                            }
                                        },
                                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                                    )
                                    Spacer(Modifier.height(8.dp))
                                    ValidatedField(
                                        initial = tvSettings.probeTimeoutMillis.toString(),
                                        label = stringResource(R.string.settings_probe_timeout),
                                        hint = stringResource(R.string.remote_probe_timeout_hint),
                                        error = stringResource(R.string.remote_probe_timeout_error),
                                        isValid = ::isValidRemoteProbeTimeout,
                                        onCommit = { raw ->
                                            val timeout = raw.trim().toIntOrNull() ?: return@ValidatedField
                                            if (online && timeout != tvSettings.probeTimeoutMillis) {
                                                onPatchSettings(RemoteSettingsPatch(probeTimeoutMillis = timeout))
                                            }
                                        },
                                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                    )
                                }
                            }
                        }
                    }

                    item(key = "behaviour") {
                        Column(Modifier.alpha(if (online) 1f else 0.58f)) {
                            SettingsSection(
                                title = stringResource(R.string.settings_behaviour),
                                icon = Icons.Rounded.Bolt,
                            ) {
                                SwitchRow(
                                    title = stringResource(R.string.settings_boot),
                                    subtitle = stringResource(R.string.remote_boot_subtitle),
                                    checked = tvSettings.autoConnectOnBoot,
                                    onCheckedChange = {
                                        if (online) onPatchSettings(RemoteSettingsPatch(autoConnectOnBoot = it))
                                    },
                                )
                                SwitchRow(
                                    title = stringResource(R.string.settings_fastest),
                                    subtitle = stringResource(R.string.settings_fastest_subtitle),
                                    checked = tvSettings.autoSelectFastest,
                                    onCheckedChange = {
                                        if (online) onPatchSettings(RemoteSettingsPatch(autoSelectFastest = it))
                                    },
                                )
                                SwitchRow(
                                    title = stringResource(R.string.settings_auto_update),
                                    subtitle = stringResource(R.string.settings_auto_update_subtitle),
                                    checked = tvSettings.subscriptionAutoUpdate,
                                    onCheckedChange = {
                                        if (online) onPatchSettings(RemoteSettingsPatch(subscriptionAutoUpdate = it))
                                    },
                                    recommended = true,
                                )
                                SwitchRow(
                                    title = stringResource(R.string.settings_auto_update_on_start),
                                    subtitle = stringResource(R.string.settings_auto_update_on_start_subtitle),
                                    checked = tvSettings.subscriptionUpdateOnStart,
                                    onCheckedChange = {
                                        if (online) onPatchSettings(RemoteSettingsPatch(subscriptionUpdateOnStart = it))
                                    },
                                    recommended = true,
                                )

                                AnimatedVisibility(visible = tvSettings.subscriptionAutoUpdate) {
                                    DependentGroup {
                                        Column(Modifier.padding(vertical = 8.dp)) {
                                            Text(
                                                text = stringResource(R.string.settings_interval),
                                                style = MaterialTheme.typography.labelMedium,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                            Spacer(Modifier.height(8.dp))
                                            Row(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .horizontalScroll(rememberScrollState()),
                                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                            ) {
                                                REMOTE_UPDATE_INTERVALS.forEach { (minutes, labelRes) ->
                                                    ToggleButton(
                                                        checked = tvSettings.subscriptionUpdateMinutes == minutes,
                                                        onCheckedChange = {
                                                            if (online && tvSettings.subscriptionUpdateMinutes != minutes) {
                                                                onPatchSettings(
                                                                    RemoteSettingsPatch(
                                                                        subscriptionUpdateMinutes = minutes,
                                                                    ),
                                                                )
                                                            }
                                                        },
                                                    ) {
                                                        Text(
                                                            text = stringResource(labelRes),
                                                            style = MaterialTheme.typography.labelMedium,
                                                        )
                                                    }
                                                }
                                            }
                                            Text(
                                                text = stringResource(R.string.settings_interval_note),
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                modifier = Modifier.padding(top = 8.dp),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    item(key = "failover") {
                        Column(Modifier.alpha(if (online) 1f else 0.58f)) {
                            SettingsSection(
                                title = stringResource(R.string.settings_failover_section),
                                icon = Icons.Rounded.SwapHoriz,
                            ) {
                                SwitchRow(
                                    title = stringResource(R.string.settings_failover),
                                    subtitle = stringResource(R.string.settings_failover_subtitle),
                                    checked = tvSettings.autoFailover,
                                    onCheckedChange = {
                                        if (online) onPatchSettings(RemoteSettingsPatch(autoFailover = it))
                                    },
                                )
                                AnimatedVisibility(visible = tvSettings.autoFailover) {
                                    DependentGroup {
                                        NavigationRow(
                                            title = stringResource(R.string.settings_failover_servers),
                                            subtitle = if (activeFailoverCount == 0) {
                                                stringResource(R.string.settings_failover_auto)
                                            } else {
                                                stringResource(R.string.settings_failover_manual, activeFailoverCount)
                                            },
                                            icon = Icons.Rounded.Dns,
                                            onClick = { showFailoverSheet = true },
                                        )
                                        GroupDivider()
                                        SwitchRow(
                                            title = stringResource(R.string.settings_return_home),
                                            subtitle = stringResource(R.string.settings_return_home_subtitle),
                                            checked = tvSettings.returnHome,
                                            onCheckedChange = {
                                                if (online) onPatchSettings(RemoteSettingsPatch(returnHome = it))
                                            },
                                            recommended = true,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            item(key = "tail") { Spacer(Modifier.height(88.dp)) }
        }
    }

    if (tvSettings != null && showAppsSheet) {
        RemoteSplitTunnelAppsSheet(
            mode = tvSettings.splitTunnelMode,
            apps = apps,
            selectedPackages = tvSettings.splitTunnelPackages,
            online = online,
            onApply = { nextMode, nextPackages ->
                if (online) {
                    onPatchSettings(
                        RemoteSettingsPatch(
                            splitTunnelMode = nextMode.takeIf { it != tvSettings.splitTunnelMode },
                            splitTunnelPackages = nextPackages.takeIf { it != tvSettings.splitTunnelPackages },
                        ),
                    )
                }
            },
            onDismiss = { showAppsSheet = false },
        )
    }

    if (tvSettings != null && showFailoverSheet) {
        RemoteFailoverPoolSheet(
            nodes = nodes,
            selectedIds = tvSettings.failoverNodeIds,
            online = online,
            onSave = { nextIds ->
                if (online) {
                    onPatchSettings(RemoteSettingsPatch(failoverNodeIds = nextIds))
                }
            },
            onDismiss = { showFailoverSheet = false },
        )
    }

    if (tvSettings != null && showCustomRulesSheet) {
        RemoteCustomRulesSheet(
            rules = tvSettings.customRules,
            online = online,
            onUpdateRules = { nextRules ->
                if (online) {
                    onPatchSettings(RemoteSettingsPatch(customRules = nextRules))
                }
            },
            onDismiss = { showCustomRulesSheet = false },
        )
    }
}

@Composable
private fun RemoteSettingsModeCard(
    mode: SettingsMode,
    onSelect: (SettingsMode) -> Unit,
) {
    SettingsSection(
        title = stringResource(R.string.settings_mode_title),
        icon = Icons.Rounded.Tune,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(24.dp))
                .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                .padding(4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            SettingsMode.entries.forEach { entry ->
                val selected = mode == entry
                val containerColor by animateColorAsState(
                    targetValue = if (selected) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.surfaceContainerHigh
                    },
                    label = "remote-settings-mode-bg-${entry.name}",
                )
                val contentColor by animateColorAsState(
                    targetValue = if (selected) {
                        MaterialTheme.colorScheme.onPrimary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    label = "remote-settings-mode-fg-${entry.name}",
                )
                val icon = if (entry == SettingsMode.Simple) {
                    Icons.Rounded.Spa
                } else {
                    Icons.Rounded.Tune
                }
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .height(44.dp)
                        .clip(RoundedCornerShape(20.dp))
                        .background(containerColor)
                        .clickable { onSelect(entry) }
                        .padding(horizontal = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = contentColor,
                        modifier = Modifier.size(18.dp),
                    )
                    Text(
                        text = stringResource(entry.labelRes),
                        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                        color = contentColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        Spacer(Modifier.height(10.dp))
        Text(
            text = stringResource(mode.descriptionRes),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun RemoteAppearanceSection(
    tvSettings: RemoteSettings,
    darkTheme: Boolean,
    online: Boolean,
    onPatchSettings: (RemoteSettingsPatch) -> Unit,
) {
    SettingsSection(
        title = stringResource(R.string.settings_appearance),
        icon = Icons.Rounded.Palette,
    ) {
        Text(
            text = stringResource(R.string.settings_theme),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ThemeMode.entries.forEach { mode ->
                ChoiceButton(
                    label = stringResource(mode.labelRes),
                    checked = tvSettings.themeMode == mode,
                    onClick = {
                        if (online && tvSettings.themeMode != mode) {
                            onPatchSettings(RemoteSettingsPatch(themeMode = mode))
                        }
                    },
                )
            }
        }

        Spacer(Modifier.height(12.dp))

        Text(
            text = stringResource(R.string.settings_language),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            AppLanguage.entries.forEach { language ->
                ChoiceButton(
                    label = stringResource(language.labelRes),
                    checked = tvSettings.language == language,
                    onClick = {
                        if (online && tvSettings.language != language) {
                            onPatchSettings(RemoteSettingsPatch(language = language))
                        }
                    },
                )
            }
        }

        Spacer(Modifier.height(12.dp))

        Text(
            text = stringResource(R.string.settings_visualizer),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Visualizer.entries.forEach { visualizer ->
                ChoiceButton(
                    label = stringResource(visualizer.labelRes),
                    checked = tvSettings.visualizer == visualizer,
                    onClick = {
                        if (online && tvSettings.visualizer != visualizer) {
                            onPatchSettings(RemoteSettingsPatch(visualizer = visualizer))
                        }
                    },
                )
            }
        }

        Spacer(Modifier.height(14.dp))

        Text(
            text = "${stringResource(R.string.remote_palette_title)} · ${
                stringResource(tvSettings.palette.labelRes)
            }",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(8.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Palette.entries.forEach { option ->
                val swatchScheme = remember(option, darkTheme) { option.scheme(darkTheme) }
                val chosen = option == tvSettings.palette
                val label = stringResource(option.labelRes)
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .clip(CircleShape)
                        .background(swatchScheme.primary)
                        .then(
                            if (chosen) {
                                Modifier.border(2.5.dp, MaterialTheme.colorScheme.onSurface, CircleShape)
                            } else {
                                Modifier
                            },
                        )
                        .semantics {
                            contentDescription = label
                            selected = chosen
                        }
                        .clickable(role = Role.RadioButton) {
                            if (online && !chosen) {
                                onPatchSettings(RemoteSettingsPatch(palette = option))
                            }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    if (chosen) {
                        Icon(
                            imageVector = Icons.Rounded.Check,
                            contentDescription = null,
                            tint = swatchScheme.onPrimary,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(8.dp))

        SwitchRow(
            title = stringResource(R.string.settings_amoled),
            subtitle = stringResource(R.string.settings_amoled_subtitle),
            checked = tvSettings.amoled,
            onCheckedChange = {
                if (online) onPatchSettings(RemoteSettingsPatch(amoled = it))
            },
        )
    }
}

@Composable
private fun RemoteSimpleMoreCard(onClick: () -> Unit) {
    Card(
        onClick = onClick,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(MaterialTheme.colorScheme.secondaryContainer),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Rounded.Tune,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSecondaryContainer,
                    modifier = Modifier.size(20.dp),
                )
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = stringResource(R.string.settings_simple_more_title),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = stringResource(R.string.remote_simple_more_subtitle),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Icon(
                imageVector = Icons.Rounded.ChevronRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
