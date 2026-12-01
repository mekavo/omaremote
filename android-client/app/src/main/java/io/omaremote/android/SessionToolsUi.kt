package io.omaremote.android

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun HostDetailsSummary(details: HostDetails?, rememberedIdentity: Boolean) {
    val colors=MaterialTheme.colorScheme
    var hardwareExpanded by remember(details) { mutableStateOf(false) }
    Column(verticalArrangement=Arrangement.spacedBy(12.dp)) {
        if(details != null) {
            FlowRow(horizontalArrangement=Arrangement.spacedBy(28.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
                HostFact("Operating system",details.os)
                details.version?.let { HostFact("Omaremote host",it) }
            }
            Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                Text("Details from last connection",Modifier.weight(1f),style=MaterialTheme.typography.labelSmall,color=colors.onSurfaceVariant)
                if(details.cpu!=null || details.memoryLabel!=null) LabeledIconButton(AppSymbol.Info,
                    if(hardwareExpanded) "Hide hardware details" else "Show hardware details",{hardwareExpanded=!hardwareExpanded})
            }
            if(hardwareExpanded) {
                    details.memoryLabel?.let { Text(it,style=MaterialTheme.typography.bodyMedium) }
                    details.cpu?.let { Text(it,style=MaterialTheme.typography.bodySmall,color=colors.onSurfaceVariant) }
            }
        } else {
            Text("Connect to load computer details",style=MaterialTheme.typography.bodyMedium,color=colors.onSurfaceVariant)
        }
        Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            Icon(AppSymbol.Shield.vector,null,Modifier.size(18.dp),tint=colors.secondary)
            Text(if(rememberedIdentity) "Host identity remembered" else "Confirm identity on first connection",
                style=MaterialTheme.typography.bodySmall,color=colors.onSurfaceVariant)
        }
        HorizontalDivider(color=colors.outlineVariant.copy(alpha=.6f))
    }
}

@Composable
private fun HostFact(label: String, value: String) {
    Column(verticalArrangement=Arrangement.spacedBy(3.dp)) {
        Text(label,style=MaterialTheme.typography.labelSmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value,style=MaterialTheme.typography.bodyMedium)
    }
}

@Composable
internal fun VideoQualitySettings(selected: VideoQuality, onSelect: (VideoQuality) -> Unit) {
    Column(Modifier.selectableGroup(),verticalArrangement=Arrangement.spacedBy(4.dp)) {
        Text("Video quality",style=MaterialTheme.typography.titleLarge)
        Text("Applies next connection on compatible hosts. Older hosts keep their default quality.",style=MaterialTheme.typography.bodySmall)
        VideoQuality.entries.forEach { quality ->
            Surface(shape=OmaremoteButtonShape) {
                Row(Modifier.fillMaxWidth()
                    .semantics(mergeDescendants=true) {contentDescription="${quality.label} video quality"}
                    .selectable(selected=selected==quality,role=Role.RadioButton,onClick={onSelect(quality)})
                    .padding(horizontal=8.dp,vertical=8.dp),verticalAlignment=Alignment.CenterVertically) {
                    RadioButton(selected=selected==quality,onClick=null)
                    Column(Modifier.weight(1f).padding(start=8.dp)) {
                        Text(quality.label,style=MaterialTheme.typography.titleSmall)
                        Text(quality.description,style=MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LabeledIconButton(symbol: AppSymbol, label: String, onClick: () -> Unit,
    tint: androidx.compose.ui.graphics.Color = LocalContentColor.current) {
    TooltipBox(positionProvider=TooltipDefaults.rememberPlainTooltipPositionProvider(),
        tooltip={ PlainTooltip { Text(label) } },state=rememberTooltipState()) {
        IconButton(onClick=onClick) { Icon(symbol.vector,label,tint=tint) }
    }
}

@Composable
internal fun ConnectionDetails(video: RealtimeDesktop?, visible: Boolean) {
    var expanded by remember { mutableStateOf(false) }
    val lifecycle=LocalLifecycleOwner.current.lifecycle
    var foreground by remember(lifecycle) { mutableStateOf(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) }
    DisposableEffect(lifecycle) {
        val observer=LifecycleEventObserver { _,_ -> foreground=lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    var reading by remember(video) { mutableStateOf<SessionStatistics.Reading?>(null) }
    LaunchedEffect(video,visible,expanded,foreground) {
        reading=null
        if(video==null || !visible || !expanded || !foreground)return@LaunchedEffect
        val statistics=SessionStatistics()
        var active=true
        var pending=false
        try {
            while(isActive) {
                if(!pending) {
                    pending=true
                    video.sampleStatistics { values ->
                        if(active) { reading=statistics.observe(values);pending=false }
                    }
                }
                delay(1000)
            }
        } finally { active=false }
    }
    TextButton(shape = OmaremoteButtonShape, onClick={expanded=!expanded},modifier=Modifier.fillMaxWidth()) {
        Icon(AppSymbol.Chart.vector,null,Modifier.size(18.dp))
        Spacer(Modifier.width(8.dp))
        Text(if(expanded) "Hide connection details" else "Connection details")
    }
    if(expanded) {
        Column(Modifier.fillMaxWidth().padding(bottom=8.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
            fun number(value: Double?, format: String): String = value?.let { String.format(Locale.ROOT,format,it) } ?: "Unavailable"
            StatRow("Resolution",video?.let {"${it.width} × ${it.height}"} ?: "Unavailable")
            StatRow("Video quality",video?.appliedQuality?.label ?: "Host default")
            if(video?.appliedQuality==null) Text("Quality presets require a compatible host.",style=MaterialTheme.typography.bodySmall)
            StatRow("Network RTT",number(reading?.rttMillis,"%.0f ms"))
            StatRow("Received video",number(reading?.megabitsPerSecond,"%.2f Mbps"))
            StatRow("Decoded frames",number(reading?.framesPerSecond,"%.0f fps"))
            Text("RTT measures network round trip, not total display delay. Rates update while this panel is visible.",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun StatRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(12.dp)) {
        Text(label,Modifier.weight(1f),style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value,Modifier.weight(1f),style=MaterialTheme.typography.bodySmall)
    }
}

/** Balanced rows expand to consume all available width, including the final row. */
@Composable
internal fun SessionActionGrid(actions: List<String>, enabled: Boolean, onAction: (String) -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val columns = if (maxWidth < 360.dp || androidx.compose.ui.platform.LocalDensity.current.fontScale > 1.3f) 2 else 3
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            actions.chunked(columns).forEach { row ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    row.forEach { action ->
                        FilledTonalButton(shape = OmaremoteButtonShape, onClick = { onAction(action) },
                            enabled = enabled, modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text(action) }
                    }
                }
            }
        }
    }
}


/** Use full-width rows when font scaling makes the three labels too wide. */
@Composable
internal fun PointerSpeedPresets(preferences: TrackpadPreferences, onChange: (TrackpadPreferences) -> Unit) {
    val measurer = androidx.compose.ui.text.rememberTextMeasurer()
    val style = MaterialTheme.typography.labelLarge
    val pixels = TrackpadSpeed.entries.maxOf {measurer.measure(it.label,style=style,maxLines=1).size.width}
    val minimum = with(androidx.compose.ui.platform.LocalDensity.current) {pixels.toDp()} + 16.dp
    @Composable fun preset(speed: TrackpadSpeed, modifier: Modifier) {
        val selected = preferences.sensitivity == speed.multiplier
        val action = {onChange(preferences.copy(speed=speed,sensitivity=speed.multiplier))}
        val decorated = modifier.heightIn(min=48.dp).semantics {this.selected=selected}
        if(selected) FilledTonalButton(shape=OmaremoteButtonShape,onClick=action,
            contentPadding=PaddingValues(horizontal=8.dp,vertical=8.dp),modifier=decorated) {Text(speed.label,maxLines=1)}
        else OutlinedButton(shape=OmaremoteButtonShape,onClick=action,
            contentPadding=PaddingValues(horizontal=8.dp,vertical=8.dp),modifier=decorated) {Text(speed.label,maxLines=1)}
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        if(maxWidth < minimum*3+16.dp) Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
            TrackpadSpeed.entries.forEach {preset(it,Modifier.fillMaxWidth())}
        } else Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            TrackpadSpeed.entries.forEach {preset(it,Modifier.weight(1f))}
        }
    }
}

/** Shared by app and session settings; updates the same persisted input preference. */
@Composable
internal fun PointerMomentumControl(preferences: TrackpadPreferences, onChange: (TrackpadPreferences) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 16.dp)) {
            Text("Pointer momentum", style = MaterialTheme.typography.titleMedium)
            Text("Let the pointer glide briefly after a flick.", style = MaterialTheme.typography.bodySmall)
        }
        Switch(checked = preferences.momentum,
            onCheckedChange = { onChange(preferences.copy(momentum = it)) },
            modifier = Modifier.semantics { contentDescription = "Pointer momentum" })
    }
}
