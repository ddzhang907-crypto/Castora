package app.castora.receiver

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import app.castora.core.*
import app.castora.receiver.design.*

internal enum class HomeStatus(val label: Int, val hint: Int) {
    Off(R.string.cast_off, R.string.cast_off_help),
    Permission(R.string.cast_denied, R.string.cast_denied_help),
    Network(R.string.cast_wait, R.string.cast_network_help),
    Starting(R.string.cast_start, R.string.cast_start_help),
    Failed(R.string.cast_failed, R.string.cast_failed_help),
    Dlna(R.string.cast_partial_dlna, R.string.cast_dlna_only),
    Air(R.string.cast_partial_air, R.string.cast_air_only),
    Ready(R.string.reception_ready, R.string.cast_ready_help),
    Busy(R.string.cast_busy, R.string.session_help),
}

internal fun homeStatus(
    selected: Set<CastProtocol>,
    permitted: Boolean,
    lan: Boolean,
    reception: Reception,
    protocols: Map<CastProtocol, ListenerState>,
): HomeStatus {
    if (!permitted) return HomeStatus.Permission
    if (selected.isEmpty()) return HomeStatus.Off
    if (!lan) return HomeStatus.Network
    if (reception == Reception.Active || reception == Reception.Connecting) return HomeStatus.Busy
    val ready = selected.filter { protocols[it] == ListenerState.Listening }
    return when {
        ready.size == 2 && reception == Reception.Ready -> HomeStatus.Ready
        ready.size == 1 ->
            if (ready.single() == CastProtocol.Dlna) HomeStatus.Dlna else HomeStatus.Air
        selected.all { protocols[it] == ListenerState.Failed } -> HomeStatus.Failed
        else -> HomeStatus.Starting
    }
}

@Composable
internal fun ReceiverHome(
    name: String,
    status: HomeStatus,
    network: NetworkLink,
    tv: Boolean,
    page: HomePage,
    open: (HomePage) -> Unit,
    openNetwork: () -> Unit,
    checked: Boolean,
    toggle: () -> Unit,
) {
    var origin by rememberSaveable { mutableStateOf("guide") }
    val alternateFocus = remember { FocusRequester() }
    val guide = remember { FocusRequester() }
    val settings = remember { FocusRequester() }
    val net = remember { FocusRequester() }
    val back = { open(HomePage.Home) }
    BackHandler(page != HomePage.Home, onBack = back)
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val width = maxWidth
        val height = maxHeight
        val wide = width > height
        val scaledWidth = width / LocalDensity.current.fontScale
        val wideType = height < 380.dp && LocalDensity.current.fontScale >= 1.3f
        val gutter =
            if (wide && width >= 730.dp) width * .056f else if (width < 480.dp) 21.dp else 28.dp
        Column(
            Modifier.fillMaxSize()
                .then(
                    if (page == HomePage.Home)
                        Modifier.background(
                            Brush.linearGradient(listOf(Color(0xFFFAF9F6), Color(0xFFEAF0F6)))
                        )
                    else Modifier
                )
                .padding(horizontal = gutter)
        ) {
            Row(
                Modifier.fillMaxWidth().padding(top = if (height < 360.dp) 6.dp else 18.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Brand()
                if (page == HomePage.Home)
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (wide)
                            NetworkPill(
                                network,
                                {
                                    origin = "network"
                                    openNetwork()
                                },
                                Modifier.focusRequester(net),
                                tv,
                            )
                        Pill(
                            stringResource(R.string.settings),
                            {
                                origin = "settings"
                                open(HomePage.Settings)
                            },
                            Modifier.focusRequester(settings),
                            icon = R.drawable.cast_settings,
                            iconOnly =
                                (!wide && scaledWidth < 520.dp) || (wide && scaledWidth < 660.dp),
                            small = true,
                            tv = tv,
                        )
                    }
                else
                    Pill(
                        stringResource(R.string.back),
                        back,
                        icon = R.drawable.cast_left,
                        small = true,
                        tv = tv,
                    )
            }
            when (page) {
                HomePage.Settings -> ReceiverSettings(status, checked, toggle, tv)
                HomePage.Guide -> CastingGuide(name, tv, back)
                HomePage.Home -> {
                    val connect = {
                        origin = "network"
                        openNetwork()
                    }
                    val actions: @Composable (Modifier) -> Unit = { mod ->
                        val target =
                            when (status) {
                                HomeStatus.Off,
                                HomeStatus.Failed,
                                HomeStatus.Permission -> HomePage.Settings
                                HomeStatus.Network -> null
                                else -> HomePage.Guide
                            }
                        val label =
                            when (target) {
                                HomePage.Settings -> R.string.settings
                                null -> R.string.cast_check_network
                                else -> R.string.guide
                            }
                        FlowRow(
                            mod,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            Pill(
                                stringResource(label),
                                {
                                    origin = "guide"
                                    if (target == null) openNetwork() else open(target)
                                },
                                Modifier.focusRequester(guide)
                                    .then(
                                        if (!wide && target == HomePage.Guide)
                                            Modifier.fillMaxWidth()
                                        else Modifier
                                    ),
                                PillTone.Primary,
                                tail = R.drawable.cast_arrow,
                                tv = tv,
                            )
                            if (target != HomePage.Guide)
                                Pill(
                                    stringResource(R.string.guide),
                                    {
                                        origin = "alternate"
                                        open(HomePage.Guide)
                                    },
                                    tv = tv,
                                    modifier = Modifier.focusRequester(alternateFocus),
                                )
                        }
                    }
                    if (wide) {
                        Row(
                            Modifier.fillMaxSize()
                                .padding(bottom = if (height < 360.dp) 8.dp else 30.dp),
                            horizontalArrangement = Arrangement.spacedBy(13.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (height < 380.dp) {
                                Column(
                                    Modifier.weight(if (wideType) 1.26f else .87f)
                                        .padding(vertical = 2.dp)
                                ) {
                                    Column(
                                        Modifier.weight(1f, fill = false)
                                            .verticalScroll(rememberScrollState())
                                    ) {
                                        HomeIdentity(name, status, network, 27, compact = true)
                                    }
                                    actions(Modifier.padding(4.dp))
                                }
                            } else {
                                Column(
                                    Modifier.weight(.87f)
                                        .verticalScroll(rememberScrollState())
                                        .padding(vertical = 8.dp)
                                ) {
                                    HomeIdentity(
                                        name,
                                        status,
                                        network,
                                        if (width >= 730.dp) 55 else 36,
                                    )
                                    Spacer(Modifier.height(19.dp))
                                    actions(Modifier.padding(4.dp))
                                }
                            }
                            ReceiverArtwork(
                                Modifier.weight(if (wideType) .74f else 1.13f).fillMaxHeight()
                            )
                        }
                    } else {
                        val compact = height.value / LocalDensity.current.fontScale < 660
                        Column(Modifier.fillMaxSize().padding(bottom = 8.dp)) {
                            Column(
                                Modifier.weight(1f)
                                    .fillMaxWidth()
                                    .verticalScroll(rememberScrollState())
                                    .padding(vertical = if (compact) 10.dp else 24.dp),
                                verticalArrangement =
                                    Arrangement.spacedBy(if (compact) 4.dp else 10.dp),
                            ) {
                                HomeIdentity(
                                    name,
                                    status,
                                    network,
                                    if (width >= 600.dp) 52 else if (compact) 35 else 42,
                                )
                                NetworkPill(network, connect, Modifier.focusRequester(net), tv)
                                ReceiverArtwork(
                                    Modifier.align(Alignment.CenterHorizontally)
                                        .widthIn(max = 520.dp)
                                        .fillMaxWidth()
                                        .height(
                                            (height * if (compact) .25f else .34f).coerceIn(
                                                108.dp,
                                                316.dp,
                                            )
                                        )
                                )
                            }
                            actions(Modifier.fillMaxWidth().padding(4.dp))
                        }
                    }
                    val initial =
                        when (origin) {
                            "network" -> net
                            "settings" -> settings
                            "alternate" ->
                                if (
                                    status in
                                        setOf(
                                            HomeStatus.Off,
                                            HomeStatus.Failed,
                                            HomeStatus.Permission,
                                            HomeStatus.Network,
                                        )
                                )
                                    alternateFocus
                                else guide
                            else -> guide
                        }
                    FocusOn(initial, tv)
                }
            }
        }
    }
}

@Composable
private fun NetworkPill(network: NetworkLink, open: () -> Unit, modifier: Modifier, tv: Boolean) {
    val icon =
        when (network) {
            NetworkLink.Wifi -> R.drawable.cast_wifi
            NetworkLink.Hotspot -> R.drawable.cast_hotspot
            NetworkLink.Ethernet -> R.drawable.cast_ethernet
            NetworkLink.Offline -> R.drawable.cast_offline
            else -> R.drawable.cast_link
        }
    Pill(
        stringResource(network.label),
        open,
        modifier,
        PillTone.Quiet,
        icon,
        R.drawable.cast_open,
        small = true,
        tv = tv,
    )
}

@Composable
private fun HomeIdentity(
    name: String,
    status: HomeStatus,
    network: NetworkLink,
    title: Int,
    compact: Boolean = false,
) {
    val color =
        when (status) {
            HomeStatus.Off -> Castora.secondary
            HomeStatus.Failed,
            HomeStatus.Network,
            HomeStatus.Permission,
            HomeStatus.Dlna,
            HomeStatus.Air -> Castora.warning
            else -> Castora.blue
        }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            Modifier.size(8.dp)
                .then(
                    if (status == HomeStatus.Off) Modifier.border(1.5.dp, color, CircleShape)
                    else Modifier.background(color, CircleShape)
                )
        )
        Text(stringResource(status.label), style = Castora.text(16, true), color = color)
    }
    Spacer(Modifier.height(7.dp))
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val measure = rememberTextMeasurer()
        val available = constraints.maxWidth
        val style = Castora.text(title, true, 1.12f)
        val size =
            remember(name, available, style, measure) {
                val longest =
                    name
                        .split(' ')
                        .maxOf { measure.measure(it, style, softWrap = false).size.width }
                        .coerceAtLeast(1)
                (title * (available.toFloat() / longest).coerceIn(.65f, 1f)).toInt()
            }
        Text(
            name,
            Modifier.semantics { heading() },
            style = Castora.text(size, true, 1.12f),
            color = Castora.ink,
        )
    }
    Spacer(Modifier.height(if (compact) 5.dp else 12.dp))
    val hint =
        if (status == HomeStatus.Ready)
            when {
                compact -> stringResource(R.string.cast_ready_compact)
                name.length > 22 -> stringResource(R.string.cast_ready_long)
                network == NetworkLink.Hotspot -> stringResource(R.string.cast_hotspot_help, name)
                else -> stringResource(status.hint, name)
            }
        else stringResource(status.hint)
    Text(
        hint,
        style = Castora.text(if (compact) 14 else 17, leading = if (compact) 1.36f else 1.52f),
        color = Castora.secondary,
    )
}
