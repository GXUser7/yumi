package com.mydrop.vpn.tv

import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Autorenew
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.FilterList
import androidx.compose.material.icons.rounded.NetworkPing
import androidx.compose.material.icons.rounded.Public
import androidx.compose.material.icons.rounded.QrCode2
import androidx.compose.material.icons.rounded.Spa
import androidx.compose.material.icons.rounded.SwapVert
import androidx.compose.material.icons.rounded.SystemUpdateAlt
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.mydrop.vpn.core.format.daysUntil
import com.mydrop.vpn.core.model.AppLanguage
import com.mydrop.vpn.core.model.AppSettings
import com.mydrop.vpn.core.model.CountryFilterMode
import com.mydrop.vpn.core.model.CustomRules
import com.mydrop.vpn.core.model.FragmentMode
import com.mydrop.vpn.core.model.FragmentScope
import com.mydrop.vpn.core.model.LatencyResult
import com.mydrop.vpn.core.model.Palette
import com.mydrop.vpn.core.model.PingMode
import com.mydrop.vpn.core.model.Protocol
import com.mydrop.vpn.core.model.ProxyNode
import com.mydrop.vpn.core.model.RoutingMode
import com.mydrop.vpn.core.model.ServerSort
import com.mydrop.vpn.core.model.SettingsMode
import com.mydrop.vpn.core.model.SplitTunnelMode
import com.mydrop.vpn.core.model.Subscription
import com.mydrop.vpn.core.model.SubscriptionUserInfo
import com.mydrop.vpn.core.model.ThemeMode
import com.mydrop.vpn.core.model.TlsFingerprintOverride
import com.mydrop.vpn.core.model.UpdateState
import com.mydrop.vpn.core.model.Visualizer
import com.mydrop.vpn.pairing.PairingReceiverState
import com.mydrop.vpn.remote.RemoteInvite
import com.mydrop.vpn.remote.RemotePeer
import com.mydrop.vpn.shared.R as SharedR
import com.mydrop.vpn.ui.components.QrCode
import com.mydrop.vpn.ui.components.ShapeSpinner
import com.mydrop.vpn.ui.theme.LocalSemanticColors
import com.mydrop.vpn.ui.theme.MonoStyle
import com.mydrop.vpn.ui.theme.scheme

/**
 * Margin for the screens behind the navigation rail.
 *
 * These screens no longer reserve room for the bar at their bottom edge: it lives on the right
 * now and [YumiTvApp] insets the whole screen by its width. What that buys is the reason the rail
 * exists at all — the tabs used to sit on top of the last row of a two-hundred-server list, and
 * the only way to reach them with a D-pad was to scroll all the way through it.
 */
private val SectionInset = 32.dp

/**
 * Bottom margin for those screens, which is [ScreenInset] rather than [SectionInset].
 *
 * The rail is inset from the panel by that much, so anything else at the bottom stops short of it
 * and the two edges disagree by eight dp — small, and visible, because they sit side by side.
 */
private val SectionBottomInset = ScreenInset

/* ── Servers ──────────────────────────────────────────────────────────────────────────────── */

@Composable
fun TvServersScreen(
    state: TvUiState,
    pingingNodeIds: Set<String> = emptySet(),
    onSelect: (ProxyNode) -> Unit,
    onMeasure: () -> Unit,
    onCancelPing: () -> Unit = {},
    onCycleSort: () -> Unit = {},
    onToggleProtocol: (Protocol) -> Unit = {},
    onClearProtocols: () -> Unit = {},
    onToggleCountry: (String) -> Unit = {},
    onCountryModeChange: (CountryFilterMode) -> Unit = {},
    onClearCountries: () -> Unit = {},
    onResetFilters: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val activeId = state.vpnState.activeNodeId
    var showProtocolsDialog by rememberSaveable { mutableStateOf(false) }
    var showCountriesDialog by rememberSaveable { mutableStateOf(false) }

    val protocolFacets = remember(state.nodes) { TvServerFilter.extractProtocolFacets(state.nodes) }
    val countryFacets = remember(state.nodes) { TvServerFilter.extractCountryFacets(state.nodes) }
    val resolved = remember(
        state.nodes,
        state.settings.serverSort,
        state.settings.serverFilterProtocols,
        state.settings.serverFilterCountries,
        state.settings.serverFilterCountryMode,
    ) {
        TvServerFilter.resolve(state.nodes, state.settings)
    }
    val latencyKey = if (state.settings.serverSort == ServerSort.Latency) state.latencies else emptyMap()
    val displayedNodes = remember(
        state.nodes,
        latencyKey,
        state.settings.serverSort,
        state.settings.serverFilterProtocols,
        state.settings.serverFilterCountries,
        state.settings.serverFilterCountryMode,
    ) {
        TvServerFilter.apply(state.nodes, latencyKey, state.settings)
    }
    val isPinging = pingingNodeIds.isNotEmpty()

    Column(modifier.fillMaxSize().padding(SectionInset, SectionInset, SectionInset, SectionBottomInset)) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.tv_servers_title), style = MaterialTheme.typography.displayMedium)
                Spacer(Modifier.height(4.dp))
                val summary = if (resolved.activeProtocols.isNotEmpty() || resolved.activeCountries.isNotEmpty()) {
                    stringResource(R.string.tv_servers_filtered_summary, displayedNodes.size, state.nodes.size)
                } else {
                    stringResource(R.string.tv_servers_summary, state.nodes.size)
                }
                Text(
                    summary,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (isPinging) {
                TvControlChip(
                    label = stringResource(R.string.tv_measure_stop, pingingNodeIds.size),
                    selected = true,
                    onClick = onCancelPing,
                    leadingContent = {
                        ShapeSpinner(color = LocalContentColor.current, size = 18.dp)
                    },
                    modifier = Modifier.testTag("servers-ping-button"),
                )
            } else {
                TvControlChip(
                    label = stringResource(R.string.tv_measure),
                    icon = Icons.Rounded.NetworkPing,
                    onClick = onMeasure,
                    modifier = Modifier.testTag("servers-ping-button"),
                )
            }
        }

        if (state.nodes.isNotEmpty()) {
            Spacer(Modifier.height(14.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TvControlChip(
                    label = stringResource(
                        R.string.tv_sort_button,
                        stringResource(state.settings.serverSort.shortLabelRes),
                    ),
                    icon = Icons.Rounded.SwapVert,
                    selected = state.settings.serverSort != ServerSort.Default,
                    onClick = onCycleSort,
                    modifier = Modifier.testTag("servers-sort-chip"),
                )
                if (protocolFacets.isNotEmpty()) {
                    val protoCount = resolved.activeProtocols.size
                    TvControlChip(
                        label = if (protoCount > 0) {
                            stringResource(R.string.tv_filter_protocols_count, protoCount)
                        } else {
                            stringResource(R.string.tv_filter_protocols)
                        },
                        icon = Icons.Rounded.FilterList,
                        selected = protoCount > 0,
                        onClick = { showProtocolsDialog = true },
                        modifier = Modifier.testTag("servers-protocols-chip"),
                    )
                }
                if (countryFacets.isNotEmpty()) {
                    val countryCount = resolved.activeCountries.size
                    val exclude = state.settings.serverFilterCountryMode == CountryFilterMode.Exclude
                    TvControlChip(
                        label = when {
                            countryCount == 0 -> stringResource(R.string.tv_filter_countries)
                            exclude -> stringResource(R.string.tv_filter_countries_exclude_count, countryCount)
                            else -> stringResource(R.string.tv_filter_countries_include_count, countryCount)
                        },
                        icon = Icons.Rounded.Public,
                        selected = countryCount > 0,
                        danger = exclude && countryCount > 0,
                        onClick = { showCountriesDialog = true },
                        modifier = Modifier.testTag("servers-countries-chip"),
                    )
                }
                if (resolved.hasActiveFilters) {
                    TvControlChip(
                        label = stringResource(R.string.tv_filter_reset),
                        icon = Icons.Rounded.Close,
                        onClick = onResetFilters,
                        modifier = Modifier.testTag("servers-reset-chip"),
                    )
                }
            }
        }

        Spacer(Modifier.height(18.dp))
        // The card height is measured out of the space the grid actually got rather than being a
        // number chosen in advance. With a fixed 128 dp the viewport held two rows and a sliver,
        // so a D-pad step down left half a row hanging off the top and half off the bottom, and
        // neither one could be read. Three whole rows means a step scrolls by exactly one.
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            if (displayedNodes.isEmpty()) {
                Column(
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        text = stringResource(
                            if (state.nodes.isEmpty()) R.string.tv_servers_empty
                            else R.string.tv_servers_filter_empty,
                        ),
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (state.nodes.isNotEmpty() && resolved.hasActiveFilters) {
                        Spacer(Modifier.height(18.dp))
                        Button(onClick = onResetFilters) {
                            Text(stringResource(R.string.tv_servers_filter_reset_action))
                        }
                    }
                }
            } else {
                val cardHeight = ((maxHeight - CardGap * (ServerRows - 1)) / ServerRows).coerceAtLeast(88.dp)
                LazyVerticalGrid(
                    // Two columns rather than three. A server's name carries its country, its flag
                    // and whatever the provider tagged it with, and at three columns all of that
                    // ellipsised into "Германия #2 | Torr…" — the part that tells two servers apart
                    // is the part that was being cut off.
                    columns = GridCells.Fixed(2),
                    horizontalArrangement = Arrangement.spacedBy(CardGap),
                    verticalArrangement = Arrangement.spacedBy(CardGap),
                ) {
                    items(displayedNodes, key = { it.id }) { node ->
                        TvServerCard(
                            node = node,
                            latency = state.latencies[node.id],
                            measuring = node.id in pingingNodeIds,
                            selected = node.id == state.selectedNode?.id,
                            active = node.id == activeId,
                            height = cardHeight,
                            onClick = { onSelect(node) },
                        )
                    }
                }
            }
        }
    }

    if (showProtocolsDialog) {
        TvProtocolFilterDialog(
            facets = protocolFacets,
            selectedProtocols = resolved.activeProtocols,
            onToggleProtocol = onToggleProtocol,
            onClearProtocols = onClearProtocols,
            onDismiss = { showProtocolsDialog = false },
        )
    }

    if (showCountriesDialog) {
        TvCountryFilterDialog(
            facets = countryFacets,
            selectedCountries = resolved.activeCountries,
            countryMode = state.settings.serverFilterCountryMode,
            onToggleCountry = onToggleCountry,
            onCountryModeChange = onCountryModeChange,
            onClearCountries = onClearCountries,
            onDismiss = { showCountriesDialog = false },
        )
    }
}

/** Rows of servers on screen at once, and the gap between them. */
private const val ServerRows = 3
private val CardGap = 16.dp

/**
 * One server.
 *
 * Three things have to be told apart from across a room: what the D-pad is sitting on, what will
 * be used next, and what the tunnel is actually running through right now. Before this the only
 * mark of the chosen server was ten dp of extra corner radius, which nobody has ever noticed on a
 * television. So focus takes the accent fill, the chosen one takes a heavy outline and a tick,
 * and the live one says so in a word.
 */
@Composable
private fun TvServerCard(
    node: ProxyNode,
    latency: LatencyResult?,
    measuring: Boolean,
    selected: Boolean,
    active: Boolean,
    height: Dp,
    onClick: () -> Unit,
) {
    val semantic = LocalSemanticColors.current
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val scale by animateFloatAsState(if (focused) 1.04f else 1f, label = "server-focus")

    val stateLabel = when {
        active -> stringResource(R.string.tv_server_active)
        selected -> stringResource(R.string.tv_server_selected)
        else -> null
    }

    Surface(
        onClick = onClick,
        interactionSource = interaction,
        modifier = Modifier.height(height).scale(scale),
        shape = RoundedCornerShape(28.dp),
        color = when {
            focused -> MaterialTheme.colorScheme.primaryContainer
            selected -> MaterialTheme.colorScheme.surfaceContainerHighest
            else -> MaterialTheme.colorScheme.surfaceContainerHigh
        },
        border = when {
            focused -> BorderStroke(3.dp, MaterialTheme.colorScheme.primary)
            selected -> BorderStroke(3.dp, semantic.connected)
            else -> null
        },
    ) {
        Column(
            Modifier.fillMaxSize().padding(horizontal = 22.dp),
            verticalArrangement = Arrangement.Center,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (selected) {
                    Icon(
                        Icons.Rounded.CheckCircle,
                        contentDescription = stateLabel,
                        modifier = Modifier.size(26.dp),
                        tint = semantic.connected,
                    )
                    Spacer(Modifier.width(10.dp))
                }
                Text(
                    node.name,
                    style = MaterialTheme.typography.titleLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.height(4.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    listOfNotNull(node.protocol.label, stateLabel).joinToString(" · "),
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.bodyLarge,
                    color = if (active || selected) semantic.connected
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.width(12.dp))
                if (measuring) {
                    ShapeSpinner(color = MaterialTheme.colorScheme.primary, size = 18.dp)
                } else {
                    TvLatencyReadout(latency)
                }
            }
        }
    }
}

/**
 * Latency, in the phone's buckets: under 150 ms fast, under 400 usable, past that bad.
 *
 * Coarse on purpose, and the same numbers as [com.mydrop.vpn.ui.components.LatencyChip] on the
 * phone, because a finer scale would claim a precision a TCP handshake probe does not have.
 */
@Composable
private fun TvLatencyReadout(latency: LatencyResult?) {
    val semantic = LocalSemanticColors.current
    val (label, colour) = when {
        latency == null -> stringResource(R.string.tv_not_measured) to semantic.latencyDead
        latency.failed -> stringResource(R.string.tv_latency_failed) to semantic.latencySlow
        latency.millis < 150 -> "${latency.millis} ms" to semantic.latencyFast
        latency.millis < 400 -> "${latency.millis} ms" to semantic.latencyMedium
        else -> "${latency.millis} ms" to semantic.latencySlow
    }
    Text(label, style = MonoStyle, color = colour, maxLines = 1)
}

/* ── Subscriptions ────────────────────────────────────────────────────────────────────────── */

@Composable
fun TvSubscriptionsScreen(
    state: TvUiState,
    pairing: PairingReceiverState,
    /** Subscriptions being fetched right now, by id — manually or on the app's own schedule. */
    refreshing: Set<String>,
    onStartPairing: () -> Unit,
    onStopPairing: () -> Unit,
    onManualAdd: (String) -> Unit,
    onRefresh: (Subscription) -> Unit,
    onRemove: (Subscription) -> Unit,
    onEnabled: (Subscription, Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    var showPairing by rememberSaveable { mutableStateOf(state.subscriptions.isEmpty()) }
    var manual by rememberSaveable { mutableStateOf(false) }
    Box(modifier.fillMaxSize()) {
        if (showPairing) {
            DisposableEffect(Unit) {
                if (pairing is PairingReceiverState.Idle) onStartPairing()
                onDispose(onStopPairing)
            }
            TvPairingPanel(
                state = pairing,
                onRetry = onStartPairing,
                onManual = { manual = true },
                onClose = { if (state.subscriptions.isNotEmpty()) showPairing = false },
            )
        } else {
            Column(Modifier.fillMaxSize().padding(SectionInset, SectionInset, SectionInset, SectionBottomInset)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        stringResource(R.string.tv_subscriptions_title),
                        style = MaterialTheme.typography.displayMedium,
                    )
                    Spacer(Modifier.width(18.dp))
                    // The set refreshes its lists the moment it is opened, which is exactly when
                    // nobody is looking for a spinner — so the spinner comes to the title rather
                    // than hiding on a row, and leaves the width it took with it.
                    AnimatedVisibility(
                        visible = refreshing.isNotEmpty(),
                        enter = fadeIn() + expandHorizontally(),
                        exit = fadeOut() + shrinkHorizontally(),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            ShapeSpinner(MaterialTheme.colorScheme.primary, size = 26.dp)
                            Spacer(Modifier.width(12.dp))
                            Text(
                                stringResource(R.string.tv_refreshing),
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                    Spacer(Modifier.weight(1f))
                    Button(onClick = { showPairing = true; onStartPairing() }) {
                        Icon(Icons.Rounded.Add, null)
                        Spacer(Modifier.width(10.dp))
                        Text(stringResource(R.string.tv_add_subscription))
                    }
                }
                Spacer(Modifier.height(22.dp))
                LazyColumn(
                    contentPadding = PaddingValues(bottom = SectionInset),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    items(state.subscriptions, key = { it.id }) { subscription ->
                        TvSubscriptionRow(
                            subscription = subscription,
                            busy = subscription.id in refreshing,
                            onRefresh = onRefresh,
                            onRemove = onRemove,
                            onEnabled = onEnabled,
                        )
                    }
                }
            }
        }
    }

    if (manual) {
        ManualUrlDialog(
            onDismiss = { manual = false },
            onAdd = { onManualAdd(it); manual = false; showPairing = false },
        )
    }
}

@Composable
private fun TvPairingPanel(
    state: PairingReceiverState,
    onRetry: () -> Unit,
    onManual: () -> Unit,
    onClose: () -> Unit,
) {
    Row(
        Modifier.fillMaxSize().padding(SectionInset),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(48.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(18.dp)) {
            Text(stringResource(R.string.tv_pair_title), style = MaterialTheme.typography.displayMedium)
            Text(
                stringResource(R.string.tv_pair_hint),
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            val status = when (state) {
                PairingReceiverState.Idle -> stringResource(R.string.tv_pair_waiting)
                is PairingReceiverState.Waiting -> stringResource(R.string.tv_pair_waiting)
                PairingReceiverState.Receiving -> stringResource(R.string.tv_pair_receiving)
                is PairingReceiverState.Complete -> stringResource(R.string.tv_pair_complete)
                is PairingReceiverState.Failed -> stringResource(R.string.tv_pair_failed)
            }
            Text(status, style = MaterialTheme.typography.titleMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                OutlinedButton(onClick = onManual) { Text(stringResource(R.string.tv_manual)) }
                if (state is PairingReceiverState.Failed) {
                    Button(onClick = onRetry) { Text(stringResource(R.string.tv_pair_retry)) }
                }
                if (state is PairingReceiverState.Complete) {
                    Button(onClick = onClose) { Text(stringResource(R.string.tv_nav_subscriptions)) }
                }
            }
        }
        Box(Modifier.size(300.dp), contentAlignment = Alignment.Center) {
            val invite = (state as? PairingReceiverState.Waiting)?.invite
            if (invite != null) {
                QrCode(invite.encode(), Modifier.fillMaxSize().clip(RoundedCornerShape(28.dp)))
            } else {
                Icon(
                    if (state is PairingReceiverState.Complete) Icons.Rounded.CheckCircle else Icons.Rounded.QrCode2,
                    null,
                    Modifier.size(96.dp),
                )
            }
        }
    }
}

@Composable
private fun TvSubscriptionRow(
    subscription: Subscription,
    busy: Boolean,
    onRefresh: (Subscription) -> Unit,
    onRemove: (Subscription) -> Unit,
    onEnabled: (Subscription, Boolean) -> Unit,
) {
    // A plain surface, not a focusable one. The row used to be a single click target wrapping
    // the switch and both buttons, and a D-pad cannot step inside a thing that is itself the
    // target: the only reachable action was the whole row, which refreshed. Now each control is
    // its own stop and the row is just the card they sit on.
    Surface(
        modifier = Modifier.fillMaxWidth().heightIn(min = 128.dp),
        shape = RoundedCornerShape(28.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        Row(
            Modifier.fillMaxWidth().padding(start = 22.dp, top = 16.dp, end = 16.dp, bottom = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    subscription.remoteTitle ?: subscription.name,
                    style = MaterialTheme.typography.titleLarge,
                    color = if (subscription.enabled) MaterialTheme.colorScheme.onSurface
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    subscription.url,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                subscription.userInfo?.let { info ->
                    TvSubscriptionUserInfoBar(info = info)
                }
                subscription.lastError?.let {
                    Text(it, color = MaterialTheme.colorScheme.error, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            TvRowAction(onClick = { onEnabled(subscription, !subscription.enabled) }) {
                Switch(subscription.enabled, onCheckedChange = null)
            }
            TvRowAction(onClick = { onRefresh(subscription) }) {
                // The button becomes the progress rather than growing a second indicator beside
                // it: the thing that was pressed is the thing that is working, and the row keeps
                // exactly the three stops the D-pad already knows about.
                if (busy) ShapeSpinner(MaterialTheme.colorScheme.primary, size = 26.dp)
                else Icon(Icons.Rounded.Autorenew, stringResource(R.string.tv_refresh))
            }
            TvRowAction(onClick = { onRemove(subscription) }) {
                Icon(Icons.Rounded.Delete, stringResource(R.string.tv_delete))
            }
        }
    }
}

@Composable
private fun TvSubscriptionUserInfoBar(info: SubscriptionUserInfo) {
    val used = info.usedBytes
    val total = info.totalBytes?.takeIf { it > 0 }
    val fraction = info.usedFraction
    val daysLeft = daysUntil(info.expiresAtEpochSeconds)

    if (used == null && daysLeft == null) return

    Column(
        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (fraction != null) {
            LinearProgressIndicator(
                progress = { fraction },
                modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)),
                color = if (fraction >= 0.9f) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (used != null) {
                val quotaLabel = if (total != null) {
                    stringResource(
                        SharedR.string.subscriptions_used_of,
                        tvFormatBytes(used),
                        tvFormatBytes(total),
                    )
                } else {
                    tvFormatBytes(used)
                }
                Text(
                    text = quotaLabel,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            } else {
                Spacer(Modifier.weight(1f))
            }
            if (daysLeft != null) {
                Text(
                    text = if (daysLeft > 0) {
                        stringResource(SharedR.string.subscriptions_days_left, daysLeft)
                    } else {
                        stringResource(SharedR.string.subscriptions_expired)
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (daysLeft > 3) {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    } else {
                        MaterialTheme.colorScheme.error
                    },
                    maxLines = 1,
                )
            }
        }
    }
}

/** One D-pad stop inside a row: square, focusable, and lit the same way as everything else. */
@Composable
private fun TvRowAction(onClick: () -> Unit, content: @Composable () -> Unit) {
    TvFocusedSurface(onClick, Modifier.size(96.dp), shape = RoundedCornerShape(24.dp)) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { content() }
    }
}

@Composable
private fun ManualUrlDialog(onDismiss: () -> Unit, onAdd: (String) -> Unit) {
    var value by rememberSaveable { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.tv_manual_title)) },
        text = {
            OutlinedTextField(
                value = value,
                onValueChange = { value = it },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = { Button(onClick = { onAdd(value) }, enabled = value.isNotBlank()) { Text(stringResource(R.string.tv_add)) } },
        dismissButton = { OutlinedButton(onClick = onDismiss) { Text(stringResource(R.string.tv_cancel)) } },
    )
}

/* ── Settings ─────────────────────────────────────────────────────────────────────────────── */

@Composable
fun TvSettingsScreen(
    state: TvUiState,
    updates: UpdateState,
    appsRevision: Long = 0L,
    remoteInvite: RemoteInvite?,
    remotePeers: List<RemotePeer>,
    onUpdateSettings: ((AppSettings) -> AppSettings) -> Unit,
    onCheckUpdate: () -> Unit,
    onDownloadUpdate: () -> Unit,
    onInstallUpdate: (android.content.Context) -> Unit,
    onDismissUpdate: () -> Unit,
    onStartRemotePairing: () -> Unit,
    onStopRemotePairing: () -> Unit,
    onForgetRemote: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    var editing by rememberSaveable { mutableStateOf<EditableSetting?>(null) }
    var editedValue by rememberSaveable { mutableStateOf("") }
    var showRemote by rememberSaveable { mutableStateOf(false) }
    var showFailoverPool by rememberSaveable { mutableStateOf(false) }
    var showSplitTunnel by rememberSaveable { mutableStateOf(false) }
    var showCustomRules by rememberSaveable { mutableStateOf(false) }

    val settings = state.settings
    val advanced = settings.settingsMode == SettingsMode.Advanced
    val splitTunnelSummary = when (settings.splitTunnelMode) {
        SplitTunnelMode.Off -> stringResource(R.string.tv_split_tunnel_all)
        SplitTunnelMode.AllowList ->
            stringResource(R.string.tv_split_tunnel_allow_count, settings.splitTunnelPackages.size)
        SplitTunnelMode.BlockList ->
            stringResource(R.string.tv_split_tunnel_block_count, settings.splitTunnelPackages.size)
    }

    Column(modifier.fillMaxSize().padding(SectionInset, SectionInset, SectionInset, SectionBottomInset)) {
        Text(stringResource(R.string.tv_settings_title), style = MaterialTheme.typography.displayMedium)
        Spacer(Modifier.height(18.dp))
        LazyVerticalGrid(
            columns = GridCells.Fixed(2),
            contentPadding = PaddingValues(bottom = SectionInset),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            item(key = "settings-mode", span = { GridItemSpan(maxLineSpan) }) {
                TvSettingsModeCard(
                    mode = settings.settingsMode,
                    onSelect = { chosen -> onUpdateSettings { it.copy(settingsMode = chosen) } },
                )
            }

            sectionHeader(R.string.tv_section_appearance)
            item {
                CycleSetting(stringResource(R.string.tv_visualizer), visualizerName(settings.visualizer)) {
                    onUpdateSettings {
                        it.copy(visualizer = if (it.visualizer == Visualizer.Planet) Visualizer.Waves else Visualizer.Planet)
                    }
                }
            }
            item {
                CycleSetting(stringResource(R.string.tv_theme), stringResource(settings.themeMode.labelRes)) {
                    onUpdateSettings { it.copy(themeMode = it.themeMode.next()) }
                }
            }
            item {
                ToggleSetting(stringResource(R.string.tv_amoled), settings.amoled) {
                    onUpdateSettings { s -> s.copy(amoled = !s.amoled) }
                }
            }
            item {
                CycleSetting(stringResource(R.string.tv_language), stringResource(settings.language.labelRes)) {
                    onUpdateSettings { it.copy(language = it.language.next()) }
                }
            }
            item(span = { GridItemSpan(maxLineSpan) }) {
                TvPaletteRow(
                    selected = settings.palette,
                    dark = when (settings.themeMode) {
                        ThemeMode.System -> isSystemInDarkTheme()
                        ThemeMode.Dark -> true
                        ThemeMode.Light -> false
                    },
                    onSelect = { chosen -> onUpdateSettings { it.copy(palette = chosen) } },
                )
            }

            sectionHeader(R.string.tv_section_behaviour)
            item {
                ToggleSetting(stringResource(R.string.tv_auto_connect), settings.autoConnectOnBoot) {
                    onUpdateSettings { s -> s.copy(autoConnectOnBoot = !s.autoConnectOnBoot) }
                }
            }
            item {
                ToggleSetting(stringResource(R.string.tv_auto_fastest), settings.autoSelectFastest) {
                    onUpdateSettings { s -> s.copy(autoSelectFastest = !s.autoSelectFastest) }
                }
            }
            if (!advanced) {
                item {
                    ToggleSetting(stringResource(R.string.tv_auto_failover), settings.autoFailover) {
                        onUpdateSettings { s -> s.copy(autoFailover = !s.autoFailover) }
                    }
                }
            }
            item {
                ToggleSetting(
                    stringResource(R.string.tv_auto_subscriptions),
                    if (advanced) settings.subscriptionAutoUpdate else settings.simpleAutoUpdateEnabled,
                ) {
                    onUpdateSettings { s ->
                        if (advanced) s.copy(subscriptionAutoUpdate = !s.subscriptionAutoUpdate)
                        else s.withSimpleAutoUpdate(!s.simpleAutoUpdateEnabled)
                    }
                }
            }
            if (advanced) {
                item {
                    ToggleSetting(
                        stringResource(R.string.tv_subscription_on_start),
                        settings.subscriptionUpdateOnStart,
                    ) {
                        onUpdateSettings { s -> s.copy(subscriptionUpdateOnStart = !s.subscriptionUpdateOnStart) }
                    }
                }
                item {
                    CycleSetting(
                        stringResource(R.string.tv_subscription_interval),
                        updateIntervalLabel(settings.subscriptionUpdateMinutes),
                    ) {
                        onUpdateSettings { s ->
                            s.copy(subscriptionUpdateMinutes = s.subscriptionUpdateMinutes.nextUpdateInterval())
                        }
                    }
                }
            }

            if (advanced) {
                sectionHeader(R.string.tv_section_failover)
                item {
                    ToggleSetting(stringResource(R.string.tv_auto_failover), settings.autoFailover) {
                        onUpdateSettings { s -> s.copy(autoFailover = !s.autoFailover) }
                    }
                }
                item {
                    ToggleSetting(stringResource(R.string.tv_return_home), settings.returnHome) {
                        onUpdateSettings { s -> s.copy(returnHome = !s.returnHome) }
                    }
                }
                item {
                    ValueSetting(
                        title = stringResource(R.string.tv_failover_pool),
                        value = if (settings.failoverNodeIds.isEmpty()) {
                            stringResource(R.string.tv_failover_pool_auto)
                        } else {
                            stringResource(R.string.tv_failover_pool_selected, settings.failoverNodeIds.size)
                        },
                    ) { showFailoverPool = true }
                }

                sectionHeader(R.string.tv_section_apps_rules)
                item {
                    CycleSetting(
                        title = stringResource(R.string.tv_split_tunnel_mode),
                        value = stringResource(settings.splitTunnelMode.labelRes),
                    ) {
                        onUpdateSettings { s -> s.copy(splitTunnelMode = s.splitTunnelMode.next()) }
                    }
                }
                item {
                    ValueSetting(
                        title = stringResource(R.string.tv_split_tunnel_apps),
                        value = splitTunnelSummary,
                    ) { showSplitTunnel = true }
                }
                item {
                    ValueSetting(
                        title = stringResource(R.string.tv_custom_rules),
                        value = if (settings.customRules.isEmpty) {
                            stringResource(R.string.tv_custom_rules_none)
                        } else {
                            stringResource(
                                R.string.tv_custom_rules_summary,
                                settings.customRules.direct.size,
                                settings.customRules.proxy.size,
                                settings.customRules.block.size,
                            )
                        },
                    ) { showCustomRules = true }
                }
            } else {
                sectionHeader(R.string.tv_section_apps_rules)
                item {
                    ValueSetting(
                        title = stringResource(R.string.tv_split_tunnel),
                        value = splitTunnelSummary,
                    ) { showSplitTunnel = true }
                }
            }

            sectionHeader(R.string.tv_section_remote)
            item {
                ValueSetting(
                    stringResource(R.string.tv_remote),
                    if (remotePeers.isEmpty()) stringResource(R.string.tv_remote_none)
                    else stringResource(R.string.tv_remote_paired, remotePeers.size),
                ) { showRemote = true }
            }

            if (advanced) {
                sectionHeader(R.string.tv_section_network)
                item {
                    CycleSetting(stringResource(R.string.tv_routing), stringResource(settings.routingMode.labelRes)) {
                        onUpdateSettings { it.copy(routingMode = it.routingMode.next()) }
                    }
                }
                item {
                    ToggleSetting(stringResource(R.string.tv_provider_routing), settings.providerRouting) {
                        onUpdateSettings { s -> s.copy(providerRouting = !s.providerRouting) }
                    }
                }
                item {
                    ToggleSetting(stringResource(R.string.tv_bypass_lan), settings.bypassLan) {
                        onUpdateSettings { s -> s.copy(bypassLan = !s.bypassLan) }
                    }
                }
                item {
                    ToggleSetting(stringResource(R.string.tv_block_ads), settings.blockAds) {
                        onUpdateSettings { s -> s.copy(blockAds = !s.blockAds) }
                    }
                }
                item {
                    ToggleSetting(stringResource(R.string.tv_block_quic), settings.blockQuic) {
                        onUpdateSettings { s -> s.copy(blockQuic = !s.blockQuic) }
                    }
                }
                item {
                    ToggleSetting(stringResource(R.string.tv_ipv6), settings.enableIpv6) {
                        onUpdateSettings { s -> s.copy(enableIpv6 = !s.enableIpv6) }
                    }
                }
                item {
                    ToggleSetting(stringResource(R.string.tv_hijack_dns), settings.hijackDns) {
                        onUpdateSettings { s -> s.copy(hijackDns = !s.hijackDns) }
                    }
                }
                item {
                    ToggleSetting(stringResource(R.string.tv_dns_fallback), settings.dnsFallback) {
                        onUpdateSettings { s -> s.copy(dnsFallback = !s.dnsFallback) }
                    }
                }
                item {
                    ToggleSetting(stringResource(R.string.tv_resolve_doh), settings.resolveServerAddress) {
                        onUpdateSettings { s -> s.copy(resolveServerAddress = !s.resolveServerAddress) }
                    }
                }
                if (settings.resolveServerAddress) {
                    item {
                        ValueSetting(stringResource(R.string.tv_resolve_doh_url), settings.resolveDohUrl) {
                            editing = EditableSetting.ResolveDohUrl
                            editedValue = settings.resolveDohUrl
                        }
                    }
                }
                item {
                    ValueSetting(stringResource(R.string.tv_remote_dns), settings.remoteDns) {
                        editing = EditableSetting.RemoteDns
                        editedValue = settings.remoteDns
                    }
                }
                item {
                    ValueSetting(stringResource(R.string.tv_direct_dns), settings.directDns) {
                        editing = EditableSetting.DirectDns
                        editedValue = settings.directDns
                    }
                }
                item {
                    ValueSetting(stringResource(R.string.tv_mtu), settings.mtu.toString()) {
                        editing = EditableSetting.Mtu
                        editedValue = settings.mtu.toString()
                    }
                }
                item {
                    CycleSetting(
                        stringResource(R.string.tv_tls_fingerprint),
                        stringResource(settings.tlsFingerprint.labelRes),
                    ) {
                        onUpdateSettings { it.copy(tlsFingerprint = it.tlsFingerprint.next()) }
                    }
                }
                item {
                    CycleSetting(
                        stringResource(R.string.tv_fragment_mode),
                        stringResource(settings.fragmentMode.labelRes),
                    ) {
                        onUpdateSettings { it.copy(fragmentMode = it.fragmentMode.next()) }
                    }
                }
                if (settings.fragmentMode != FragmentMode.Off) {
                    item {
                        CycleSetting(
                            stringResource(R.string.tv_fragment_scope),
                            stringResource(settings.fragmentScope.labelRes),
                        ) {
                            onUpdateSettings { it.copy(fragmentScope = it.fragmentScope.next()) }
                        }
                    }
                    item {
                        ValueSetting(stringResource(R.string.tv_fragment_length), settings.fragmentLength) {
                            editing = EditableSetting.FragmentLength
                            editedValue = settings.fragmentLength
                        }
                    }
                    item {
                        ValueSetting(stringResource(R.string.tv_fragment_interval), settings.fragmentInterval) {
                            editing = EditableSetting.FragmentInterval
                            editedValue = settings.fragmentInterval
                        }
                    }
                    item {
                        ValueSetting(
                            stringResource(R.string.tv_fragment_max_split),
                            settings.fragmentMaxChunks.ifBlank { stringResource(R.string.tv_fragment_max_split_unlimited) },
                        ) {
                            editing = EditableSetting.FragmentMaxChunks
                            editedValue = settings.fragmentMaxChunks
                        }
                    }
                }

                sectionHeader(R.string.tv_section_probe)
                item {
                    CycleSetting(
                        stringResource(R.string.tv_ping_mode),
                        stringResource(settings.pingMode.labelRes),
                    ) {
                        onUpdateSettings { it.copy(pingMode = it.pingMode.next()) }
                    }
                }
                item {
                    ValueSetting(stringResource(R.string.tv_probe_url), settings.probeUrl) {
                        editing = EditableSetting.ProbeUrl
                        editedValue = settings.probeUrl
                    }
                }
                item {
                    ValueSetting(
                        stringResource(R.string.tv_probe_timeout),
                        stringResource(R.string.tv_probe_timeout_value, settings.probeTimeoutMillis),
                    ) {
                        editing = EditableSetting.ProbeTimeout
                        editedValue = settings.probeTimeoutMillis.toString()
                    }
                }
            }

            sectionHeader(R.string.tv_section_updates)
            item(span = { GridItemSpan(maxLineSpan) }) {
                TvUpdatePanel(
                    state = updates,
                    onCheck = onCheckUpdate,
                    onDownload = onDownloadUpdate,
                    onInstall = { onInstallUpdate(context) },
                    onDismiss = onDismissUpdate,
                )
            }

            if (!advanced) {
                item(key = "simple-open-advanced", span = { GridItemSpan(maxLineSpan) }) {
                    TvOpenAdvancedCard(
                        onClick = { onUpdateSettings { it.copy(settingsMode = SettingsMode.Advanced) } },
                    )
                }
            }
        }
    }

    if (showRemote) {
        TvRemoteDialog(
            invite = remoteInvite,
            peers = remotePeers,
            onShowCode = onStartRemotePairing,
            onForget = onForgetRemote,
            onClose = { showRemote = false; onStopRemotePairing() },
        )
    }

    if (showFailoverPool) {
        TvFailoverPoolDialog(
            nodes = state.nodes,
            latencies = state.latencies,
            selectedIds = settings.failoverNodeIds,
            onToggleNode = { nodeId ->
                onUpdateSettings { current ->
                    val updated = if (nodeId in current.failoverNodeIds) {
                        current.failoverNodeIds - nodeId
                    } else {
                        current.failoverNodeIds + nodeId
                    }
                    current.copy(failoverNodeIds = updated)
                }
            },
            onClear = { onUpdateSettings { it.copy(failoverNodeIds = emptySet()) } },
            onDismiss = { showFailoverPool = false },
        )
    }

    if (showSplitTunnel) {
        TvSplitTunnelDialog(
            settings = settings,
            appsRevision = appsRevision,
            onModeChange = { mode -> onUpdateSettings { it.copy(splitTunnelMode = mode) } },
            onTogglePackage = { pkg ->
                onUpdateSettings { current ->
                    val updated = if (pkg in current.splitTunnelPackages) {
                        current.splitTunnelPackages - pkg
                    } else {
                        current.splitTunnelPackages + pkg
                    }
                    current.copy(splitTunnelPackages = updated)
                }
            },
            onClearPackages = { onUpdateSettings { it.copy(splitTunnelPackages = emptySet()) } },
            onDismiss = { showSplitTunnel = false },
        )
    }

    if (showCustomRules) {
        TvCustomRulesDialog(
            rules = settings.customRules,
            onClearAll = { onUpdateSettings { it.copy(customRules = CustomRules()) } },
            onDismiss = { showCustomRules = false },
        )
    }

    editing?.let { field ->
        TvEditSettingDialog(
            field = field,
            value = editedValue,
            onValueChange = { editedValue = it },
            onDismiss = { editing = null },
            onConfirm = { raw ->
                when (field) {
                    EditableSetting.RemoteDns -> if (TvSettingsValidation.isValidDns(raw)) {
                        onUpdateSettings { it.copy(remoteDns = raw.trim()) }
                    }
                    EditableSetting.DirectDns -> if (TvSettingsValidation.isValidDns(raw)) {
                        onUpdateSettings { it.copy(directDns = raw.trim()) }
                    }
                    EditableSetting.Mtu -> TvSettingsValidation.parseMtu(raw)?.let { mtu ->
                        onUpdateSettings { it.copy(mtu = mtu) }
                    }
                    EditableSetting.ResolveDohUrl -> if (TvSettingsValidation.isValidDohUrl(raw)) {
                        onUpdateSettings { it.copy(resolveDohUrl = raw.trim()) }
                    }
                    EditableSetting.ProbeUrl -> if (TvSettingsValidation.isValidProbeUrl(raw)) {
                        onUpdateSettings { it.copy(probeUrl = raw.trim()) }
                    }
                    EditableSetting.ProbeTimeout -> TvSettingsValidation.parseProbeTimeoutMillis(raw)?.let { ms ->
                        onUpdateSettings { it.copy(probeTimeoutMillis = ms) }
                    }
                    EditableSetting.FragmentLength -> AppSettings.normalizeRange(
                        raw,
                        AppSettings.MIN_FRAGMENT_LENGTH,
                        AppSettings.MAX_FRAGMENT_LENGTH,
                    )?.let { length ->
                        onUpdateSettings { it.copy(fragmentLength = length) }
                    }
                    EditableSetting.FragmentInterval -> AppSettings.normalizeRange(
                        raw,
                        AppSettings.MIN_FRAGMENT_INTERVAL,
                        AppSettings.MAX_FRAGMENT_INTERVAL,
                    )?.let { interval ->
                        onUpdateSettings { it.copy(fragmentInterval = interval) }
                    }
                    EditableSetting.FragmentMaxChunks -> {
                        val normalized = if (raw.isBlank()) {
                            ""
                        } else {
                            AppSettings.normalizeRange(
                                raw,
                                AppSettings.MIN_FRAGMENT_MAX_CHUNKS,
                                AppSettings.MAX_FRAGMENT_MAX_CHUNKS,
                            )
                        }
                        normalized?.let { maxChunks ->
                            onUpdateSettings { it.copy(fragmentMaxChunks = maxChunks) }
                        }
                    }
                }
                editing = null
            },
        )
    }
}

@Composable
private fun TvSettingsModeCard(
    mode: SettingsMode,
    onSelect: (SettingsMode) -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(28.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(22.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                SettingsMode.entries.forEach { entry ->
                    TvControlChip(
                        label = stringResource(entry.labelRes),
                        icon = if (entry == SettingsMode.Simple) Icons.Rounded.Spa else Icons.Rounded.Tune,
                        selected = mode == entry,
                        onClick = { onSelect(entry) },
                        modifier = Modifier.weight(1f).testTag("settings-mode-${entry.name.lowercase()}"),
                    )
                }
            }
            Text(
                text = stringResource(
                    if (mode == SettingsMode.Simple) R.string.tv_settings_mode_simple_desc
                    else R.string.tv_settings_mode_advanced_desc,
                ),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun TvOpenAdvancedCard(onClick: () -> Unit) {
    TvFocusedSurface(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth().height(98.dp).testTag("open-advanced-settings"),
        shape = RoundedCornerShape(28.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxSize().padding(horizontal = 24.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.Tune,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(30.dp),
            )
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = stringResource(R.string.tv_settings_simple_more_title),
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = stringResource(R.string.tv_settings_simple_more_subtitle),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/**
 * The palettes, shown as what they are.
 *
 * Named tiles would make somebody read seven words with a D-pad and then guess which one is the
 * pale green. A swatch answers the question it is asked, and each one is painted in its own
 * scheme's accent rather than in the current one — the row is the choice, not a label for it.
 *
 * Across both columns rather than inside one, because a row of seven circles is one control and
 * chopping it in half would make it two. The focused swatch grows and takes a ring in the
 * foreground colour: on a television the one thing that must never be in doubt is where the
 * cursor is, and the chosen swatch already spends the tick on saying it is chosen.
 */
@Composable
private fun TvPaletteRow(selected: Palette, dark: Boolean, onSelect: (Palette) -> Unit) {
    Column(Modifier.padding(start = 8.dp, top = 6.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(
            stringResource(R.string.tv_palette) + " · " + stringResource(selected.labelRes),
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            Palette.entries.forEach { option ->
                val scheme = remember(option, dark) { option.scheme(dark) }
                TvPaletteSwatch(
                    accent = scheme.primary,
                    tick = scheme.onPrimary,
                    chosen = option == selected,
                    label = stringResource(option.labelRes),
                    onClick = { onSelect(option) },
                )
            }
        }
    }
}

@Composable
private fun TvPaletteSwatch(
    accent: Color,
    tick: Color,
    chosen: Boolean,
    label: String,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val scale by animateFloatAsState(if (focused) 1.14f else 1f, label = "palette-focus")
    Surface(
        onClick = onClick,
        interactionSource = interaction,
        modifier = Modifier.size(56.dp).scale(scale).testTag("palette-$label"),
        shape = CircleShape,
        color = accent,
        contentColor = tick,
        border = when {
            focused -> BorderStroke(3.dp, MaterialTheme.colorScheme.onSurface)
            chosen -> BorderStroke(2.dp, MaterialTheme.colorScheme.onSurfaceVariant)
            else -> null
        },
    ) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            if (chosen) Icon(Icons.Rounded.Check, label, Modifier.size(24.dp))
        }
    }
}

/**
 * The remote, set up once.
 *
 * Its own dialog rather than an [AlertDialog], and that is not a stylistic preference. A Material
 * dialog takes a phone's width wherever it is shown, and on a television that width is a column
 * about a fifth of the screen: the explanation came out two words to a line over thirteen of them,
 * the code shrank to the size of an icon, and "Показать код" broke in the middle of the word. The
 * platform default is sized for the device Material had in mind, and this is not that device.
 *
 * Laid out like the subscription transfer panel next door — words on the left, code on the right,
 * both large enough to be read and scanned from a sofa.
 */
@Composable
private fun TvRemoteDialog(
    invite: RemoteInvite?,
    peers: List<RemotePeer>,
    onShowCode: () -> Unit,
    onForget: (String) -> Unit,
    onClose: () -> Unit,
) {
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(
            modifier = Modifier.fillMaxWidth(0.84f).fillMaxHeight(0.8f),
            shape = RoundedCornerShape(40.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
        ) {
            Row(
                Modifier.fillMaxSize().padding(48.dp),
                horizontalArrangement = Arrangement.spacedBy(44.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    Text(
                        stringResource(R.string.tv_remote_title),
                        style = MaterialTheme.typography.headlineMedium,
                    )
                    Text(
                        stringResource(R.string.tv_remote_hint),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (invite != null) {
                        Text(
                            stringResource(R.string.tv_remote_waiting),
                            style = MaterialTheme.typography.titleLarge,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                    peers.take(2).forEach { peer ->
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(16.dp),
                        ) {
                            Text(
                                peer.name,
                                Modifier.weight(1f),
                                style = MaterialTheme.typography.titleMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            OutlinedButton(onClick = { onForget(peer.id) }) {
                                Text(stringResource(R.string.tv_remote_forget))
                            }
                        }
                    }
                    if (peers.isEmpty() && invite == null) {
                        Text(
                            stringResource(R.string.tv_remote_empty),
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(Modifier.weight(1f))
                    Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        if (invite == null) {
                            Button(onClick = onShowCode) {
                                Text(stringResource(R.string.tv_remote_show), maxLines = 1)
                            }
                        }
                        OutlinedButton(onClick = onClose) {
                            Text(stringResource(R.string.tv_cancel), maxLines = 1)
                        }
                    }
                }
                Box(Modifier.size(320.dp), contentAlignment = Alignment.Center) {
                    if (invite != null) {
                        QrCode(invite.encode(), Modifier.fillMaxSize().clip(RoundedCornerShape(28.dp)))
                    } else {
                        Icon(Icons.Rounded.QrCode2, null, Modifier.size(120.dp))
                    }
                }
            }
        }
    }
}

/**
 * How often subscriptions are re-read, as a value to step through rather than a number to type.
 *
 * Half an hour to a day, which is the whole range anybody has a use for: below it the provider is
 * being asked more often than it changes, above it the list is older than the evening it is being
 * used in.
 */
private val UpdateIntervals = listOf(30, 60, 180, 360, 720, 1440)

private fun Int.nextUpdateInterval(): Int {
    val at = UpdateIntervals.indexOfFirst { it >= this }.takeIf { it >= 0 } ?: UpdateIntervals.lastIndex
    return UpdateIntervals[(at + 1) % UpdateIntervals.size]
}

@Composable
private fun updateIntervalLabel(minutes: Int): String = when {
    minutes % 60 == 0 -> stringResource(R.string.tv_every_hours, minutes / 60)
    else -> stringResource(R.string.tv_every_minutes, minutes)
}

/**
 * Updating the television, with the same six states the phone has.
 */
@Composable
private fun TvUpdatePanel(
    state: UpdateState,
    onCheck: () -> Unit,
    onDownload: () -> Unit,
    onInstall: () -> Unit,
    onDismiss: () -> Unit,
) {
    val busy = state is UpdateState.Checking || state is UpdateState.Downloading
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(28.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        Column(
            Modifier.fillMaxWidth().padding(26.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    stringResource(R.string.tv_updates),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    when (state) {
                        is UpdateState.Available -> stringResource(R.string.tv_update_available, state.release.version)
                        is UpdateState.Checking -> stringResource(R.string.tv_update_checking)
                        is UpdateState.Downloading -> stringResource(R.string.tv_update_downloading, state.release.version)
                        is UpdateState.Ready -> stringResource(R.string.tv_update_ready, state.release.version)
                        is UpdateState.UpToDate -> stringResource(R.string.tv_update_uptodate, state.version)
                        is UpdateState.Failed -> stringResource(R.string.tv_update_failed)
                        UpdateState.Idle -> stringResource(R.string.tv_update_idle)
                    },
                    style = MaterialTheme.typography.titleMedium,
                    color = if (state is UpdateState.Failed) MaterialTheme.colorScheme.error
                    else MaterialTheme.colorScheme.onSurface,
                )
                when (state) {
                    is UpdateState.Available -> if (state.release.notes.isNotBlank()) Text(
                        state.release.notes,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 4,
                        overflow = TextOverflow.Ellipsis,
                    )

                    is UpdateState.Failed -> Text(
                        state.message,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )

                    is UpdateState.Downloading -> {
                        if (state.total > 0) {
                            LinearProgressIndicator(
                                progress = { (state.downloaded.toFloat() / state.total).coerceIn(0f, 1f) },
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Text(
                                stringResource(
                                    R.string.tv_update_progress,
                                    megabytes(state.downloaded),
                                    megabytes(state.total),
                                ),
                                style = MonoStyle,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        } else {
                            LinearProgressIndicator(Modifier.fillMaxWidth())
                        }
                    }

                    else -> Unit
                }
            }

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                TvFocusedSurface(
                    onClick = {
                        when (state) {
                            is UpdateState.Available -> onDownload()
                            is UpdateState.Ready -> onInstall()
                            else -> onCheck()
                        }
                    },
                    modifier = Modifier.weight(1f).height(96.dp).testTag("update-action"),
                    shape = RoundedCornerShape(24.dp),
                ) {
                    Row(
                        Modifier.fillMaxSize().padding(horizontal = 20.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center,
                    ) {
                        if (busy) {
                            ShapeSpinner(MaterialTheme.colorScheme.primary, size = 26.dp)
                        } else {
                            Icon(
                                when (state) {
                                    is UpdateState.Available -> Icons.Rounded.Download
                                    is UpdateState.Ready -> Icons.Rounded.SystemUpdateAlt
                                    is UpdateState.Failed -> Icons.Rounded.ErrorOutline
                                    else -> Icons.Rounded.Autorenew
                                },
                                null,
                                Modifier.size(26.dp),
                            )
                        }
                        Spacer(Modifier.width(12.dp))
                        Text(
                            when (state) {
                                is UpdateState.Available -> if (state.release.sizeBytes > 0) {
                                    stringResource(R.string.tv_update_download_sized, megabytes(state.release.sizeBytes))
                                } else {
                                    stringResource(R.string.tv_download)
                                }

                                is UpdateState.Checking -> stringResource(R.string.tv_update_checking)
                                is UpdateState.Downloading -> stringResource(R.string.tv_download)
                                is UpdateState.Ready -> stringResource(R.string.tv_install)
                                is UpdateState.Failed -> stringResource(R.string.tv_update_retry)
                                else -> stringResource(R.string.tv_check_update)
                            },
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (state is UpdateState.Available) {
                    TvFocusedSurface(
                        onClick = onDismiss,
                        modifier = Modifier.width(240.dp).height(96.dp),
                        shape = RoundedCornerShape(24.dp),
                    ) {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Text(stringResource(R.string.tv_update_later), style = MaterialTheme.typography.titleMedium)
                        }
                    }
                }
            }
        }
    }
}

private fun megabytes(bytes: Long): String = ((bytes * 10 / (1024 * 1024)) / 10.0).toString()

/** A heading across the full width of the settings grid. Not focusable: there is nothing to do. */
private fun LazyGridScope.sectionHeader(@StringRes title: Int) {
    item(span = { GridItemSpan(maxLineSpan) }) {
        Text(
            stringResource(title),
            style = MaterialTheme.typography.titleLarge,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(start = 8.dp, top = 14.dp),
        )
    }
}

@Composable
private fun ToggleSetting(title: String, checked: Boolean, onClick: () -> Unit) {
    TvFocusedSurface(onClick, Modifier.fillMaxWidth().height(96.dp)) {
        Row(Modifier.fillMaxSize().padding(horizontal = 22.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                title,
                Modifier.weight(1f),
                style = MaterialTheme.typography.titleMedium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.width(12.dp))
            Switch(checked, onCheckedChange = null)
        }
    }
}

/**
 * A setting whose value is a word rather than a switch.
 *
 * The value is set in the accent and one step larger than the label, because on a television the
 * thing being read is the current value — the label is only there to say what it belongs to.
 */
@Composable
private fun CycleSetting(title: String, value: String, onClick: () -> Unit) {
    TvFocusedSurface(onClick, Modifier.fillMaxWidth().height(96.dp)) {
        Column(
            Modifier.fillMaxSize().padding(horizontal = 22.dp),
            verticalArrangement = Arrangement.Center,
        ) {
            Text(
                title,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                value,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.primary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun ValueSetting(title: String, value: String, onClick: () -> Unit) =
    CycleSetting(title, value, onClick)

@Composable
private fun visualizerName(value: Visualizer): String = stringResource(
    if (value == Visualizer.Planet) R.string.tv_visualizer_planet else R.string.tv_visualizer_waves,
)

private fun ThemeMode.next(): ThemeMode = ThemeMode.entries[(ordinal + 1) % ThemeMode.entries.size]
private fun AppLanguage.next(): AppLanguage = AppLanguage.entries[(ordinal + 1) % AppLanguage.entries.size]
private fun RoutingMode.next(): RoutingMode = RoutingMode.entries[(ordinal + 1) % RoutingMode.entries.size]
private fun SplitTunnelMode.next(): SplitTunnelMode =
    SplitTunnelMode.entries[(ordinal + 1) % SplitTunnelMode.entries.size]
private fun PingMode.next(): PingMode = PingMode.entries[(ordinal + 1) % PingMode.entries.size]
private fun TlsFingerprintOverride.next(): TlsFingerprintOverride =
    TlsFingerprintOverride.entries[(ordinal + 1) % TlsFingerprintOverride.entries.size]
private fun FragmentMode.next(): FragmentMode = FragmentMode.entries[(ordinal + 1) % FragmentMode.entries.size]
private fun FragmentScope.next(): FragmentScope = FragmentScope.entries[(ordinal + 1) % FragmentScope.entries.size]
