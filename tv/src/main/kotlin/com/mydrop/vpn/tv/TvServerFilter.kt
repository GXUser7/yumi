package com.mydrop.vpn.tv

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.mydrop.vpn.core.model.AppSettings
import com.mydrop.vpn.core.model.CountryFilterMode
import com.mydrop.vpn.core.model.LatencyResult
import com.mydrop.vpn.core.model.ProbeTargets
import com.mydrop.vpn.core.model.Protocol
import com.mydrop.vpn.core.model.ProxyNode
import com.mydrop.vpn.core.model.ServerFilter
import com.mydrop.vpn.core.model.ServerSort
import com.mydrop.vpn.core.model.WorldMap
import com.mydrop.vpn.data.ServerAddressResolver
import com.mydrop.vpn.shared.R as SharedR
import java.text.Collator
import java.util.Locale

internal data class TvProtocolFacet(
    val protocol: Protocol,
    val count: Int,
)

internal data class TvCountryFacet(
    val code: String,
    val flag: String,
    val count: Int,
)

internal data class TvResolvedServerFilters(
    val activeProtocols: Set<Protocol>,
    val activeCountries: Set<String>,
    val hasActiveFilters: Boolean,
)

/**
 * Pure server filtering, sorting, facet extraction, and settings validation helpers for TV.
 *
 * Delegates protocol/country eligibility directly to `:shared`'s [ServerFilter] so the TV list,
 * TV ping sweep, and [com.mydrop.vpn.data.TunnelLauncher] always agree on the same server subset.
 */
internal object TvServerFilter {

    fun resolve(nodes: List<ProxyNode>, settings: AppSettings): TvResolvedServerFilters {
        val activeProtocols = ServerFilter.resolveProtocols(nodes, settings.serverFilterProtocols)
        val activeCountries = ServerFilter.resolveCountries(nodes, settings.serverFilterCountries)
        val hasActive = activeProtocols.isNotEmpty() ||
            activeCountries.isNotEmpty() ||
            settings.serverSort != ServerSort.Default
        return TvResolvedServerFilters(
            activeProtocols = activeProtocols,
            activeCountries = activeCountries,
            hasActiveFilters = hasActive,
        )
    }

    fun apply(
        nodes: List<ProxyNode>,
        latencies: Map<String, LatencyResult>,
        settings: AppSettings,
    ): List<ProxyNode> {
        val filtered = ServerFilter.filterNodes(nodes, settings)
        return sortNodes(filtered, latencies, settings.serverSort)
    }

    fun sortNodes(
        nodes: List<ProxyNode>,
        latencies: Map<String, LatencyResult>,
        sort: ServerSort,
    ): List<ProxyNode> = when (sort) {
        ServerSort.Default -> nodes
        ServerSort.Name -> nodes.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.name })
        ServerSort.Protocol -> nodes.sortedBy { it.protocol.label }
        ServerSort.Latency -> nodes.sortedBy { node ->
            val result = latencies[node.id]
            when {
                result == null -> Int.MAX_VALUE - 1
                result.failed -> Int.MAX_VALUE
                else -> result.millis
            }
        }
    }

    /** Cycles TV sort order: Default -> Latency -> Name -> Default. */
    fun nextSort(current: ServerSort): ServerSort = when (current) {
        ServerSort.Default -> ServerSort.Latency
        ServerSort.Latency -> ServerSort.Name
        ServerSort.Name, ServerSort.Protocol -> ServerSort.Default
    }

    fun extractProtocolFacets(nodes: List<ProxyNode>): List<TvProtocolFacet> {
        if (nodes.isEmpty()) return emptyList()
        val counts = IntArray(Protocol.entries.size)
        val lastSeenNode = IntArray(Protocol.entries.size) { -1 }

        nodes.forEachIndexed { nodeIndex, node ->
            val primaryOrdinal = node.protocol.ordinal
            lastSeenNode[primaryOrdinal] = nodeIndex
            counts[primaryOrdinal]++

            val members = node.group?.members
            if (!members.isNullOrEmpty()) {
                for (i in members.indices) {
                    val memberOrdinal = members[i].protocol.ordinal
                    if (lastSeenNode[memberOrdinal] != nodeIndex) {
                        lastSeenNode[memberOrdinal] = nodeIndex
                        counts[memberOrdinal]++
                    }
                }
            }
        }

        return buildList {
            for (protocol in Protocol.entries) {
                val count = counts[protocol.ordinal]
                if (count > 0) add(TvProtocolFacet(protocol = protocol, count = count))
            }
        }
    }

    fun extractCountryFacets(nodes: List<ProxyNode>): List<TvCountryFacet> {
        if (nodes.isEmpty()) return emptyList()
        val counts = LinkedHashMap<String, Int>()
        for (node in nodes) {
            if (node.subscriptionId == null) continue
            val code = WorldMap.countryCodeOf(node.name) ?: continue
            counts[code] = (counts[code] ?: 0) + 1
        }
        if (counts.isEmpty()) return emptyList()
        return counts.entries
            .map { (code, count) ->
                TvCountryFacet(
                    code = code,
                    flag = WorldMap.flagOf(code).orEmpty(),
                    count = count,
                )
            }
            .sortedWith(compareByDescending<TvCountryFacet> { it.count }.thenBy { it.code })
    }

    fun countryDisplayName(code: String, locale: Locale): String = runCatching {
        Locale.Builder().setRegion(code).build().getDisplayCountry(locale)
    }.getOrNull().orEmpty().ifBlank { code }
}

/** Pure input validators shared between TV settings edit dialogs and unit tests. */
internal object TvSettingsValidation {
    const val MIN_MTU = 1280
    const val MAX_MTU = 9_000
    const val MIN_PROBE_TIMEOUT_MILLIS = 1_000
    const val MAX_PROBE_TIMEOUT_MILLIS = 30_000

    fun parseMtu(raw: String): Int? =
        raw.trim().toIntOrNull()?.takeIf { it in MIN_MTU..MAX_MTU }

    fun parseProbeTimeoutMillis(raw: String): Int? =
        raw.trim().toIntOrNull()?.takeIf { it in MIN_PROBE_TIMEOUT_MILLIS..MAX_PROBE_TIMEOUT_MILLIS }

    fun isValidDns(raw: String): Boolean = raw.isNotBlank()

    fun isValidDohUrl(raw: String): Boolean = ServerAddressResolver.isValidDohUrl(raw)

    fun isValidProbeUrl(raw: String): Boolean = ProbeTargets.isValidProbeUrl(raw)
}

/**
 * Compact D-pad chip used in server filter bars and dialog headers.
 *
 * Distinct appearance for focused, selected/active, and idle states so cursor position is always
 * unmistakable from across the room.
 */
@Composable
internal fun TvControlChip(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    selected: Boolean = false,
    danger: Boolean = false,
    leadingContent: (@Composable () -> Unit)? = null,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val scale by animateFloatAsState(if (focused) 1.06f else 1f, label = "chip-focus")

    val containerColor: Color = when {
        focused && danger -> MaterialTheme.colorScheme.error
        focused -> MaterialTheme.colorScheme.primary
        selected && danger -> MaterialTheme.colorScheme.errorContainer
        selected -> MaterialTheme.colorScheme.primaryContainer
        else -> MaterialTheme.colorScheme.surfaceContainerHigh
    }
    val contentColor: Color = when {
        focused && danger -> MaterialTheme.colorScheme.onError
        focused -> MaterialTheme.colorScheme.onPrimary
        selected && danger -> MaterialTheme.colorScheme.onErrorContainer
        selected -> MaterialTheme.colorScheme.onPrimaryContainer
        else -> MaterialTheme.colorScheme.onSurface
    }
    val border: BorderStroke? = when {
        focused -> BorderStroke(2.dp, if (danger) MaterialTheme.colorScheme.onError else MaterialTheme.colorScheme.onPrimary)
        selected -> BorderStroke(1.5.dp, if (danger) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
        else -> null
    }

    Surface(
        onClick = onClick,
        interactionSource = interaction,
        modifier = modifier.height(52.dp).scale(scale),
        shape = RoundedCornerShape(18.dp),
        color = containerColor,
        contentColor = contentColor,
        border = border,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 18.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
        ) {
            if (leadingContent != null) {
                leadingContent()
            } else if (icon != null) {
                Icon(icon, contentDescription = null, modifier = Modifier.size(20.dp))
            }
            Text(
                text = label,
                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
internal fun TvSelectableCard(
    title: String,
    subtitle: String? = null,
    selected: Boolean,
    dangerWhenSelected: Boolean = false,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    leading: (@Composable () -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val scale by animateFloatAsState(if (focused) 1.035f else 1f, label = "select-card-focus")

    val container = when {
        focused -> MaterialTheme.colorScheme.primaryContainer
        selected && dangerWhenSelected -> MaterialTheme.colorScheme.errorContainer
        selected -> MaterialTheme.colorScheme.secondaryContainer
        else -> MaterialTheme.colorScheme.surfaceContainerHighest
    }
    val border = when {
        focused -> BorderStroke(3.dp, MaterialTheme.colorScheme.primary)
        selected && dangerWhenSelected -> BorderStroke(2.dp, MaterialTheme.colorScheme.error)
        selected -> BorderStroke(2.dp, MaterialTheme.colorScheme.primary)
        else -> null
    }

    Surface(
        onClick = onClick,
        interactionSource = interaction,
        modifier = modifier.fillMaxWidth().scale(scale),
        shape = RoundedCornerShape(22.dp),
        color = container,
        border = border,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (leading != null) {
                leading()
            }
            Column(Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!subtitle.isNullOrBlank()) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (trailing != null) {
                trailing()
            } else if (selected) {
                Icon(
                    imageVector = Icons.Rounded.Check,
                    contentDescription = null,
                    tint = if (dangerWhenSelected) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(22.dp),
                )
            }
        }
    }
}

@Composable
internal fun TvProtocolFilterDialog(
    facets: List<TvProtocolFacet>,
    selectedProtocols: Set<Protocol>,
    onToggleProtocol: (Protocol) -> Unit,
    onClearProtocols: () -> Unit,
    onDismiss: () -> Unit,
) {
    val firstFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { firstFocus.requestFocus() } }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(
            modifier = Modifier.fillMaxWidth(0.76f).fillMaxHeight(0.76f),
            shape = RoundedCornerShape(40.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
        ) {
            Column(Modifier.fillMaxSize().padding(36.dp), verticalArrangement = Arrangement.spacedBy(20.dp)) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        text = stringResource(R.string.tv_filter_protocols_title),
                        style = MaterialTheme.typography.headlineMedium,
                        modifier = Modifier.weight(1f),
                    )
                    if (selectedProtocols.isNotEmpty()) {
                        OutlinedButton(onClick = onClearProtocols) {
                            Text(stringResource(R.string.tv_filter_all), maxLines = 1)
                        }
                    }
                    Button(
                        onClick = onDismiss,
                        modifier = Modifier.focusRequester(firstFocus),
                    ) {
                        Text(stringResource(R.string.tv_filter_done), maxLines = 1)
                    }
                }

                LazyVerticalGrid(
                    columns = GridCells.Fixed(2),
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    contentPadding = PaddingValues(vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    items(facets, key = { it.protocol.name }) { facet ->
                        TvSelectableCard(
                            title = facet.protocol.label,
                            subtitle = stringResource(R.string.tv_servers_summary, facet.count),
                            selected = facet.protocol in selectedProtocols,
                            onClick = { onToggleProtocol(facet.protocol) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun TvCountryFilterDialog(
    facets: List<TvCountryFacet>,
    selectedCountries: Set<String>,
    countryMode: CountryFilterMode,
    onToggleCountry: (String) -> Unit,
    onCountryModeChange: (CountryFilterMode) -> Unit,
    onClearCountries: () -> Unit,
    onDismiss: () -> Unit,
) {
    val config = LocalConfiguration.current
    val displayLocale = remember(config) {
        config.locales.takeIf { !it.isEmpty }?.get(0) ?: Locale.getDefault()
    }
    val localized = remember(facets, displayLocale) {
        val collator = Collator.getInstance(displayLocale)
        facets
            .map { facet -> facet to TvServerFilter.countryDisplayName(facet.code, displayLocale) }
            .sortedWith { a, b -> collator.compare(a.second, b.second) }
    }
    val excludeMode = countryMode == CountryFilterMode.Exclude
    val firstFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { firstFocus.requestFocus() } }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(
            modifier = Modifier.fillMaxWidth(0.86f).fillMaxHeight(0.84f),
            shape = RoundedCornerShape(40.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
        ) {
            Column(Modifier.fillMaxSize().padding(36.dp), verticalArrangement = Arrangement.spacedBy(18.dp)) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        text = stringResource(R.string.tv_filter_countries_title),
                        style = MaterialTheme.typography.headlineMedium,
                        modifier = Modifier.weight(1f),
                    )
                    if (selectedCountries.isNotEmpty()) {
                        OutlinedButton(onClick = onClearCountries) {
                            Text(stringResource(R.string.tv_filter_reset), maxLines = 1)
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
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    TvControlChip(
                        label = stringResource(SharedR.string.servers_filter_country_mode_include),
                        selected = countryMode == CountryFilterMode.Include,
                        onClick = { onCountryModeChange(CountryFilterMode.Include) },
                        modifier = Modifier.weight(1f),
                    )
                    TvControlChip(
                        label = stringResource(SharedR.string.servers_filter_country_mode_exclude),
                        selected = countryMode == CountryFilterMode.Exclude,
                        danger = true,
                        onClick = { onCountryModeChange(CountryFilterMode.Exclude) },
                        modifier = Modifier.weight(1f),
                    )
                }

                LazyVerticalGrid(
                    columns = GridCells.Fixed(3),
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    contentPadding = PaddingValues(vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    items(localized, key = { (facet, _) -> facet.code }) { (facet, name) ->
                        TvSelectableCard(
                            title = if (facet.flag.isNotEmpty()) "${facet.flag} $name" else name,
                            subtitle = "${facet.code} · ${facet.count}",
                            selected = facet.code in selectedCountries,
                            dangerWhenSelected = excludeMode,
                            onClick = { onToggleCountry(facet.code) },
                        )
                    }
                }
            }
        }
    }
}
