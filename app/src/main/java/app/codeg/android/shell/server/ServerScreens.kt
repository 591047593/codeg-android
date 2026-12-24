package app.codeg.android.shell.server

import android.content.res.Configuration
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.outlined.BatterySaver
import androidx.compose.material.icons.outlined.CleaningServices
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material.icons.outlined.FormatSize
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.NotificationsActive
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.SystemUpdate
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.codeg.android.BuildConfig
import app.codeg.android.R
import app.codeg.android.core.datastore.ServerProfile
import app.codeg.android.shell.ShellHost
import app.codeg.android.shell.display.AppLanguage
import app.codeg.android.shell.display.ShellDestructiveButton
import app.codeg.android.shell.display.ShellDialog
import app.codeg.android.shell.display.ShellDialogConfirmButton
import app.codeg.android.shell.display.ShellDialogDismissButton
import app.codeg.android.shell.display.ShellPrimaryButton
import app.codeg.android.shell.display.ShellSecondaryButton
import app.codeg.android.shell.display.ShellSectionHeader
import app.codeg.android.shell.display.ShellShapes
import app.codeg.android.shell.display.ShellSwitch
import app.codeg.android.shell.display.ShellTheme
import app.codeg.android.shell.display.ShellTopBar
import app.codeg.android.shell.display.currentAppLanguage
import app.codeg.android.shell.display.resolvedTextZoom
import app.codeg.android.shell.display.setAppLanguage
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import java.util.UUID

@Composable
internal fun ServerManager(feature: ServerFeature, host: ShellHost, onClose: () -> Unit) {
    val profiles by feature.profiles.collectAsState()
    val activeRoute by feature.activeRouteKind.collectAsState()
    val followSystemFont by host.followSystemFont.collectAsState()
    val keepAliveEnabled by host.keepAliveEnabled.collectAsState()
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val currentLanguage = remember(configuration) { currentAppLanguage(context) }
    val effectiveZoom = resolvedTextZoom(followSystemFont, configuration.fontScale)
    var batteryUnrestricted by remember { mutableStateOf(host.isIgnoringBatteryOptimizations()) }
    var editing by remember { mutableStateOf<ServerProfile?>(null) }
    var adding by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<ServerProfile?>(null) }
    var confirmingClearData by remember { mutableStateOf(false) }
    var languageDialogOpen by remember { mutableStateOf(false) }
    var refreshToken by remember { mutableIntStateOf(0) }
    var statuses by remember { mutableStateOf<Map<String, ServerDualLatencyStatus>>(emptyMap()) }
    var probingAll by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                batteryUnrestricted = host.isIgnoringBatteryOptimizations()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(profiles, refreshToken) {
        if (profiles.isEmpty()) {
            statuses = emptyMap()
            probingAll = false
            return@LaunchedEffect
        }
        probingAll = true
        statuses = profiles.associate { profile ->
            val hasLan = !profile.lanUrl.isNullOrBlank()
            profile.id to ServerDualLatencyStatus(
                primary = ServerLatencyStatus(ServerConnectionKind.CHECKING),
                lan = if (hasLan) ServerLatencyStatus(ServerConnectionKind.CHECKING) else null,
            )
        }
        supervisorScope {
            profiles.map { profile ->
                async {
                    val origin = serverOrigin(profile.baseUrl)
                    val lanOrigin = profile.lanUrl?.let(::serverOrigin)?.takeIf { it != origin }
                    val primaryJob = async {
                        if (origin == null) {
                            ServerLatencyStatus(ServerConnectionKind.ISSUE, problemRes = R.string.shell_server_invalid)
                        } else {
                            probeServerLatency(origin)
                        }
                    }
                    val lanJob = lanOrigin?.let { lan ->
                        async { probeServerLatency(lan, lanFastProbeClient) }
                    }
                    val dual = ServerDualLatencyStatus(
                        primary = primaryJob.await(),
                        lan = lanJob?.await(),
                    )
                    statuses = statuses + (profile.id to dual)
                }
            }.awaitAll()
        }
        probingAll = false
    }

    if (adding || editing != null) {
        BackHandler(enabled = true) {
            if (!busy) {
                adding = false
                editing = null
            }
        }
        ServerEditor(feature, host, editing, onDone = { adding = false; editing = null }, onCancel = { adding = false; editing = null })
        return
    }
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Box(Modifier.fillMaxSize().safeDrawingPadding(), contentAlignment = Alignment.TopCenter) {
            Column(Modifier.widthIn(max = 560.dp).fillMaxSize()) {
                ShellTopBar(
                    title = stringResource(R.string.shell_server_title),
                    navigationIcon = Icons.Default.Close,
                    navigationLabel = stringResource(R.string.shell_server_close),
                    navigationEnabled = !busy,
                    onNavigate = onClose,
                    trailing = {
                        if (profiles.isNotEmpty()) {
                            IconButton(
                                enabled = !busy && !probingAll,
                                onClick = { refreshToken += 1 },
                            ) {
                                if (probingAll) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(18.dp),
                                        strokeWidth = 2.dp,
                                    )
                                } else {
                                    Icon(
                                        Icons.Outlined.Refresh,
                                        contentDescription = stringResource(R.string.shell_server_refresh_latency),
                                    )
                                }
                            }
                        }
                    },
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Column(
                    Modifier
                        .weight(1f)
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 20.dp, vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    if (profiles.isNotEmpty()) {
                        ShellSectionHeader(stringResource(R.string.shell_server_list_section))
                    }
                profiles.forEach { profile ->
                    val isSelected = feature.selectedId == profile.id
                    ServerCard(
                        profile = profile,
                        selected = isSelected,
                        activeRoute = if (isSelected && !profile.lanUrl.isNullOrBlank()) activeRoute else null,
                        status = statuses[profile.id],
                        enabled = !busy,
                        onSelect = {
                            busy = true
                            scope.launch {
                                try { feature.select(profile.id); onClose() }
                                catch (_: java.io.IOException) { failed = true }
                                finally { busy = false }
                            }
                        },
                        onEdit = { editing = profile },
                        onDelete = { deleting = profile },
                    )
                }
                if (failed) Text(
                    stringResource(R.string.shell_server_storage_error),
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                )
                Spacer(Modifier.height(4.dp))
                    ShellSectionHeader(stringResource(R.string.shell_server_display_section))
                    DisplayAndBackgroundCard(
                        languageLabel = stringResource(languageLabelRes(currentLanguage)),
                        followSystemFont = followSystemFont,
                        fontSubtitle = if (followSystemFont) {
                            stringResource(R.string.shell_server_font_scale_on, effectiveZoom)
                        } else {
                            stringResource(R.string.shell_server_font_scale_off)
                        },
                        keepAliveEnabled = keepAliveEnabled,
                        batteryUnrestricted = batteryUnrestricted,
                        enabled = !busy,
                        onOpenLanguage = { languageDialogOpen = true },
                        onToggleFontScale = { host.setFollowSystemFont(it) },
                        onToggleKeepAlive = { host.setKeepAliveEnabled(it) },
                        onOpenBatterySettings = { host.openBatteryOptimizationSettings() },
                    )
                    Spacer(Modifier.height(4.dp))
                    ShellSectionHeader(stringResource(R.string.shell_server_app_section))
                    AppAndDataCard(
                        versionLabel = stringResource(R.string.shell_server_version_subtitle, BuildConfig.VERSION_NAME),
                        enabled = !busy,
                        onCheckUpdates = { host.checkForUpdates() },
                        onClearWebData = { confirmingClearData = true },
                )
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Box(modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp)) {
                    ShellPrimaryButton(
                        text = stringResource(R.string.shell_server_add),
                        enabled = !busy,
                        onClick = { adding = true },
                    )
                }
            }
        }
    }
    if (languageDialogOpen) {
        LanguagePickerDialog(
            current = currentLanguage,
            onSelect = { selected ->
                languageDialogOpen = false
                setAppLanguage(context, selected)
            },
            onDismiss = { languageDialogOpen = false },
        )
    }
    deleting?.let { profile ->
        ShellDialog(
            onDismissRequest = { if (!busy) deleting = null },
            title = stringResource(R.string.shell_server_delete),
            confirmButton = {
                ShellDestructiveButton(
                    text = stringResource(R.string.shell_server_delete),
                    enabled = !busy,
                    onClick = {
                        busy = true
                        scope.launch {
                            try {
                                feature.delete(profile.id)
                                deleting = null
                                if (feature.profiles.value.isEmpty()) onClose()
                            } catch (_: java.io.IOException) { failed = true; deleting = null } finally { busy = false }
                        }
                    },
                )
            },
            dismissButton = {
                ShellDialogDismissButton(
                    text = stringResource(R.string.shell_server_cancel),
                    enabled = !busy,
                    onClick = { deleting = null },
                )
            },
        ) {
            Text(stringResource(R.string.shell_server_delete_confirm, profile.name.ifBlank { profile.baseUrl }))
        }
    }
    if (confirmingClearData) {
        ShellDialog(
            onDismissRequest = { confirmingClearData = false },
            title = stringResource(R.string.shell_server_clear_web_data_title),
            confirmButton = {
                ShellDestructiveButton(
                    text = stringResource(R.string.shell_server_clear_confirm_action),
                    onClick = {
                        confirmingClearData = false
                        host.clearWebData()
                        onClose()
                    },
                )
            },
            dismissButton = {
                ShellDialogDismissButton(
                    text = stringResource(R.string.shell_server_cancel),
                    onClick = { confirmingClearData = false },
                )
            },
        ) {
            Text(stringResource(R.string.shell_server_clear_web_data_confirm))
        }
    }
}

@Composable
internal fun ServerEditor(feature: ServerFeature, host: ShellHost, profile: ServerProfile?, onDone: () -> Unit, onCancel: (() -> Unit)? = null) {
    var address by rememberSaveable(profile?.id) { mutableStateOf(profile?.baseUrl ?: "") }
    var lanAddress by rememberSaveable(profile?.id) { mutableStateOf(profile?.lanUrl ?: "") }
    var name by rememberSaveable(profile?.id) { mutableStateOf(profile?.name ?: "") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<Int?>(null) }
    var lanError by remember { mutableStateOf<Int?>(null) }
    var pending by remember { mutableStateOf<ServerProfile?>(null) }
    var languageDialogOpen by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val currentLanguage = remember(configuration) { currentAppLanguage(context) }
    val lanFocus = remember { FocusRequester() }
    val nameFocus = remember { FocusRequester() }
    val scope = rememberCoroutineScope()
    fun persist(value: ServerProfile) {
        busy = true
        scope.launch {
            try { feature.save(value); pending = null; onDone() }
            catch (_: java.io.IOException) { pending = null; error = R.string.shell_server_storage_error }
            finally { busy = false }
        }
    }
    fun submit() {
        if (busy) return
        val origin = serverOrigin(address)
        if (origin == null) { error = R.string.shell_server_invalid; return }
        val rawLan = lanAddress.trim()
        val lanOrigin = if (rawLan.isEmpty()) null else {
            serverOrigin(rawLan) ?: run {
                lanError = R.string.shell_server_invalid
                return
            }
        }
        val normalizedLan = lanOrigin?.takeIf { it != origin }
        val value = ServerProfile(
            id = profile?.id ?: UUID.randomUUID().toString(),
            name = name.trim(),
            baseUrl = origin,
            lanUrl = normalizedLan,
        )
        // Skip redundant network probe when editing only the display name.
        val unchangedAddresses = profile != null &&
            serverOrigin(profile.baseUrl) == origin &&
            profile.lanUrl?.let(::serverOrigin)?.takeIf { it != origin } == normalizedLan
        if (unchangedAddresses) {
            persist(value)
            return
        }
        busy = true
        scope.launch {
            val primaryReport = probeServerDetailed(origin)
            val primaryUsable = primaryReport.outcome == ServerProbeOutcome.READY
            val lanUsable = if (!primaryUsable && normalizedLan != null) {
                probeServerDetailed(normalizedLan, lanFastProbeClient).outcome == ServerProbeOutcome.READY
            } else false
            busy = false
            if (primaryUsable || lanUsable) {
                persist(value)
            } else {
                error = primaryReport.problemRes
                pending = value
            }
        }
    }
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Box(Modifier.fillMaxSize().safeDrawingPadding().imePadding(), contentAlignment = Alignment.TopCenter) {
            Column(Modifier.widthIn(max = 560.dp).fillMaxSize()) {
                if (onCancel != null) {
                    ShellTopBar(
                        title = stringResource(if (profile == null) R.string.shell_server_add else R.string.shell_server_edit_title),
                        navigationIcon = Icons.AutoMirrored.Filled.ArrowBack,
                        navigationLabel = stringResource(R.string.shell_server_cancel),
                        navigationEnabled = !busy,
                        onNavigate = onCancel,
                    )
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                }
                Column(
                    Modifier
                        .weight(1f)
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 20.dp, vertical = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    if (onCancel == null) {
                        Column(
                            modifier = Modifier.padding(top = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                stringResource(R.string.shell_server_add),
                                style = MaterialTheme.typography.headlineSmall,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                stringResource(R.string.shell_server_setup_subtitle),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
            ServerInput(
                value = address, onValueChange = { address = it; error = null },
                label = stringResource(R.string.shell_server_address), enabled = !busy,
                placeholder = stringResource(R.string.shell_server_address_placeholder),
                error = error?.let { stringResource(it) }, keyboardType = KeyboardType.Uri,
                imeAction = ImeAction.Next,
                onImeAction = { lanFocus.requestFocus() },
            )
            ServerInput(
                value = lanAddress, onValueChange = { lanAddress = it; lanError = null },
                label = stringResource(R.string.shell_server_lan_address), enabled = !busy,
                placeholder = stringResource(R.string.shell_server_lan_placeholder),
                helperText = stringResource(R.string.shell_server_lan_helper),
                error = lanError?.let { stringResource(it) }, keyboardType = KeyboardType.Uri,
                imeAction = ImeAction.Next,
                onImeAction = { nameFocus.requestFocus() },
                fieldModifier = Modifier.focusRequester(lanFocus),
            )
            ServerInput(
                value = name, onValueChange = { name = it },
                label = stringResource(R.string.shell_server_name), enabled = !busy,
                placeholder = stringResource(R.string.shell_server_name_placeholder),
                imeAction = ImeAction.Done,
                onImeAction = ::submit,
                fieldModifier = Modifier.focusRequester(nameFocus),
            )
            if (onCancel == null) {
                        Spacer(Modifier.height(4.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                            TextButton(
                                enabled = !busy,
                                onClick = { host.checkForUpdates() },
                                modifier = Modifier.weight(1f),
                                colors = ButtonDefaults.textButtonColors(
                                    contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                ),
                            ) {
                                Text(
                                    stringResource(R.string.shell_update_check),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            TextButton(
                                enabled = !busy,
                                onClick = { languageDialogOpen = true },
                                modifier = Modifier.weight(1f),
                                colors = ButtonDefaults.textButtonColors(
                                    contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                ),
                            ) {
                                Text(
                                    stringResource(
                                        R.string.shell_server_language_summary,
                                        stringResource(languageLabelRes(currentLanguage)),
                                    ),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                }
            }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Box(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp)) {
                    Button(
                        enabled = !busy,
                        shape = ShellShapes.Button,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                        onClick = ::submit,
                    ) {
                        if (busy) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.onPrimary,
                            )
                            Spacer(Modifier.width(10.dp))
                        }
                        Text(
                            stringResource(if (busy) R.string.shell_server_checking else R.string.shell_server_save),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
    if (languageDialogOpen) {
        LanguagePickerDialog(
            current = currentLanguage,
            onSelect = { selected ->
                languageDialogOpen = false
                setAppLanguage(context, selected)
            },
            onDismiss = { languageDialogOpen = false },
        )
    }
    pending?.let { value ->
        ShellDialog(
            onDismissRequest = { if (!busy) pending = null },
            title = stringResource(R.string.shell_server_probe_failed),
            confirmButton = {
                ShellDialogConfirmButton(
                    text = stringResource(R.string.shell_server_save_anyway),
                    enabled = !busy,
                    onClick = { persist(value) },
                )
            },
            dismissButton = {
                ShellDialogDismissButton(
                    text = stringResource(R.string.shell_server_cancel),
                    enabled = !busy,
                    onClick = { pending = null },
                )
            },
        ) {
            Text(stringResource(error ?: R.string.shell_server_unreachable))
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ServerCard(
    profile: ServerProfile,
    selected: Boolean,
    activeRoute: ActiveRouteKind? = null,
    status: ServerDualLatencyStatus? = null,
    enabled: Boolean,
    onSelect: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    var menuOpen by remember(profile.id) { mutableStateOf(false) }
    val title = profile.name.ifBlank { profile.baseUrl }
    val activeBadgeText = when {
        !selected -> null
        activeRoute == ActiveRouteKind.LAN -> stringResource(
            R.string.shell_server_current_route,
            stringResource(R.string.shell_server_route_lan),
        )
        activeRoute == ActiveRouteKind.PRIMARY -> stringResource(
            R.string.shell_server_current_route,
            stringResource(R.string.shell_server_route_proxy),
        )
        else -> stringResource(R.string.shell_server_current)
    }
    Card(
        onClick = onSelect, enabled = enabled,
        modifier = Modifier.fillMaxWidth().semantics { this.selected = selected },
        shape = ShellShapes.Card,
        border = BorderStroke(
            width = if (selected) 1.5.dp else 1.dp,
            color = if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.7f) else MaterialTheme.colorScheme.outline,
        ),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface,
        ),
    ) {
        Column(Modifier.fillMaxWidth()) {
            Row(
                Modifier.fillMaxWidth().padding(start = 14.dp, top = 14.dp, end = 4.dp, bottom = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Surface(
                    shape = ShellShapes.IconBox,
                    color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant,
                    contentColor = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(38.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(Icons.Outlined.Dns, contentDescription = null, modifier = Modifier.size(20.dp))
                    }
                }
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(
                        title,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        profile.baseUrl,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Box {
                    IconButton(enabled = enabled, onClick = { menuOpen = true }) {
                        Icon(Icons.Default.MoreVert, contentDescription = stringResource(R.string.shell_server_more, title))
                    }
                    DropdownMenu(
                        expanded = menuOpen && enabled,
                        onDismissRequest = { menuOpen = false },
                        shape = ShellShapes.Field,
                        containerColor = MaterialTheme.colorScheme.surface,
                    ) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.shell_server_edit)) },
                            onClick = { menuOpen = false; onEdit() },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.shell_server_delete), color = MaterialTheme.colorScheme.error) },
                            onClick = { menuOpen = false; onDelete() },
                        )
                    }
                }
            }
            if (activeBadgeText != null || status != null) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                FlowRow(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(MaterialTheme.colorScheme.surfaceContainerLow)
                        .padding(horizontal = 14.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (activeBadgeText != null) {
                        Surface(
                            shape = ShellShapes.Badge,
                            color = MaterialTheme.colorScheme.primary,
                            contentColor = MaterialTheme.colorScheme.onPrimary,
                        ) {
                            Text(
                                activeBadgeText,
                                Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                style = MaterialTheme.typography.labelSmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    status?.let { currentStatus ->
                        if (currentStatus.lan == null) {
                            ServerStatusChip(currentStatus.primary)
                        } else {
                            ServerStatusChip(currentStatus.lan, prefix = stringResource(R.string.shell_server_route_lan))
                            ServerStatusChip(currentStatus.primary, prefix = stringResource(R.string.shell_server_route_proxy))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ServerStatusChip(status: ServerLatencyStatus, prefix: String? = null) {
    val dark = isSystemInDarkTheme()
    val dotColor = when (status.kind) {
        ServerConnectionKind.CHECKING -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
        ServerConnectionKind.ONLINE -> if (dark) Color(0xFF4ADE80) else Color(0xFF16A34A)
        ServerConnectionKind.AUTH_REQUIRED -> if (dark) Color(0xFFFBBF24) else Color(0xFFD97706)
        ServerConnectionKind.ISSUE -> MaterialTheme.colorScheme.error
    }
    val textColor = if (status.kind == ServerConnectionKind.ISSUE) {
        MaterialTheme.colorScheme.error
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }
    val label = when (status.kind) {
        ServerConnectionKind.CHECKING -> stringResource(R.string.shell_server_status_checking)
        ServerConnectionKind.ONLINE -> if (prefix.isNullOrBlank()) {
            stringResource(R.string.shell_server_status_online, formatLatencyMs(status.latencyMs ?: 1L))
        } else {
            "$prefix ${formatLatencyMs(status.latencyMs ?: 1L)}"
        }
        ServerConnectionKind.AUTH_REQUIRED -> if (prefix.isNullOrBlank()) {
            stringResource(R.string.shell_server_status_auth, formatLatencyMs(status.latencyMs ?: 1L))
        } else {
            "$prefix ${formatLatencyMs(status.latencyMs ?: 1L)}"
        }
        ServerConnectionKind.ISSUE -> when (status.problemRes) {
            R.string.shell_server_timeout -> stringResource(R.string.shell_server_status_timeout)
            R.string.shell_server_certificate -> stringResource(R.string.shell_server_status_cert)
            R.string.shell_server_not_found -> stringResource(R.string.shell_server_status_not_found)
            R.string.shell_server_http_error -> stringResource(R.string.shell_server_status_http_error)
            R.string.shell_server_unrecognized -> stringResource(R.string.shell_server_status_unrecognized)
            else -> stringResource(R.string.shell_server_status_offline)
        }.let { issue -> if (prefix.isNullOrBlank()) issue else "$prefix · $issue" }
    }
    Row(
        modifier = Modifier.padding(vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (status.kind == ServerConnectionKind.CHECKING) {
            CircularProgressIndicator(
                modifier = Modifier.size(10.dp),
                strokeWidth = 1.5.dp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            Box(Modifier.size(7.dp).clip(CircleShape).background(dotColor))
        }
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = textColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun DisplayAndBackgroundCard(
    languageLabel: String,
    followSystemFont: Boolean,
    fontSubtitle: String,
    keepAliveEnabled: Boolean,
    batteryUnrestricted: Boolean,
    enabled: Boolean,
    onOpenLanguage: () -> Unit,
    onToggleFontScale: (Boolean) -> Unit,
    onToggleKeepAlive: (Boolean) -> Unit,
    onOpenBatterySettings: () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = ShellShapes.Card,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(Modifier.fillMaxWidth()) {
            PreferenceActionRow(
                icon = Icons.Outlined.Language,
                title = stringResource(R.string.shell_server_language_title),
                subtitle = languageLabel,
                enabled = enabled,
                onClick = onOpenLanguage,
            )
            InsetRowDivider()
            PreferenceToggleRow(
                icon = Icons.Outlined.FormatSize,
                title = stringResource(R.string.shell_server_font_scale_title),
                subtitle = fontSubtitle,
                checked = followSystemFont,
                enabled = enabled,
                onCheckedChange = onToggleFontScale,
            )
            InsetRowDivider()
            PreferenceToggleRow(
                icon = Icons.Outlined.NotificationsActive,
                title = stringResource(R.string.shell_server_keepalive_title),
                subtitle = stringResource(
                    if (keepAliveEnabled) R.string.shell_server_keepalive_on
                    else R.string.shell_server_keepalive_off,
                ),
                checked = keepAliveEnabled,
                enabled = enabled,
                onCheckedChange = onToggleKeepAlive,
            )
            InsetRowDivider()
            PreferenceActionRow(
                icon = Icons.Outlined.BatterySaver,
                title = stringResource(R.string.shell_server_battery_title),
                subtitle = stringResource(
                    if (batteryUnrestricted) R.string.shell_server_battery_unrestricted
                    else R.string.shell_server_battery_restricted,
                ),
                enabled = enabled,
                onClick = onOpenBatterySettings,
            )
        }
    }
}

@Composable
private fun AppAndDataCard(
    versionLabel: String,
    enabled: Boolean,
    onCheckUpdates: () -> Unit,
    onClearWebData: () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = ShellShapes.Card,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(Modifier.fillMaxWidth()) {
            PreferenceActionRow(
                icon = Icons.Outlined.SystemUpdate,
                title = stringResource(R.string.shell_update_check),
                subtitle = versionLabel,
                enabled = enabled,
                onClick = onCheckUpdates,
            )
            InsetRowDivider()
            PreferenceActionRow(
                icon = Icons.Outlined.CleaningServices,
                title = stringResource(R.string.shell_server_clear_web_data),
                enabled = enabled,
                onClick = onClearWebData,
            )
        }
    }
}

@Composable
private fun InsetRowDivider() {
    HorizontalDivider(
        modifier = Modifier.padding(start = 60.dp),
        color = MaterialTheme.colorScheme.outlineVariant,
    )
}

@Composable
private fun PreferenceIconBadge(icon: ImageVector) {
    Surface(
        shape = ShellShapes.IconBox,
        color = MaterialTheme.colorScheme.surfaceVariant,
        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.size(34.dp),
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(18.dp))
        }
    }
}

@Composable
private fun PreferenceToggleRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    checked: Boolean,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled) { onCheckedChange(!checked) }
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        PreferenceIconBadge(icon)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        ShellSwitch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            enabled = enabled,
        )
    }
}

@Composable
private fun PreferenceActionRow(
    icon: ImageVector,
    title: String,
    subtitle: String? = null,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        PreferenceIconBadge(icon)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Icon(
            Icons.AutoMirrored.Outlined.KeyboardArrowRight,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(20.dp),
        )
    }
}

@Composable
private fun LanguagePickerDialog(
    current: AppLanguage,
    onSelect: (AppLanguage) -> Unit,
    onDismiss: () -> Unit,
) {
    ShellDialog(
        onDismissRequest = onDismiss,
        title = stringResource(R.string.shell_server_language_title),
        confirmButton = {
            ShellDialogDismissButton(
                text = stringResource(R.string.shell_server_cancel),
                onClick = onDismiss,
            )
        },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 260.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            AppLanguage.entries.forEach { option ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(ShellShapes.Field)
                        .clickable { onSelect(option) }
                        .padding(horizontal = 8.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    RadioButton(
                        selected = option == current,
                        onClick = null,
                    )
                    Text(
                        stringResource(languageLabelRes(option)),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
            }
        }
    }
}

private fun languageLabelRes(language: AppLanguage): Int = when (language) {
    AppLanguage.SYSTEM -> R.string.shell_server_language_system
    AppLanguage.ZH_CN -> R.string.shell_server_language_zh
    AppLanguage.EN -> R.string.shell_server_language_en
}

@Composable
private fun ServerInput(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    enabled: Boolean,
    placeholder: String = "",
    helperText: String? = null,
    error: String? = null,
    keyboardType: KeyboardType = KeyboardType.Text,
    imeAction: ImeAction = ImeAction.Done,
    onImeAction: () -> Unit = {},
    fieldModifier: Modifier = Modifier,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(label, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Medium)
        OutlinedTextField(
            value = value, onValueChange = onValueChange, enabled = enabled, singleLine = true,
            shape = ShellShapes.Field, isError = error != null,
            placeholder = if (placeholder.isNotEmpty()) {
                {
                    Text(
                        placeholder,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            } else null,
            trailingIcon = if (value.isNotEmpty() && enabled) {
                {
                    IconButton(onClick = { onValueChange("") }) {
                        Icon(
                            Icons.Default.Close,
                            contentDescription = stringResource(R.string.shell_server_clear_input),
                            modifier = Modifier.size(18.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            } else null,
            keyboardOptions = KeyboardOptions(keyboardType = keyboardType, imeAction = imeAction),
            keyboardActions = KeyboardActions(onNext = { onImeAction() }, onDone = { onImeAction() }),
            modifier = fieldModifier.fillMaxWidth().semantics { contentDescription = label },
            colors = OutlinedTextFieldDefaults.colors(
                unfocusedBorderColor = MaterialTheme.colorScheme.outline,
                focusedBorderColor = MaterialTheme.colorScheme.primary,
                unfocusedContainerColor = MaterialTheme.colorScheme.surface,
                focusedContainerColor = MaterialTheme.colorScheme.surface,
            ),
        )
        error?.let { message ->
            Text(
                message, modifier = Modifier.padding(horizontal = 4.dp),
                color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall,
            )
        } ?: helperText?.let { hint ->
            Text(
                hint, modifier = Modifier.padding(horizontal = 4.dp),
                color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

/** Preview uses the same card/fields and ShellTheme as the live screens. */
@Preview(name = "Server controls · light", showBackground = true, widthDp = 360, locale = "zh")
@Preview(name = "Server controls · dark", showBackground = true, widthDp = 360, locale = "zh", uiMode = Configuration.UI_MODE_NIGHT_YES)
@Preview(name = "Server controls · English", showBackground = true, widthDp = 360, locale = "en")
@Composable
private fun ServerControlsPreview() {
    ShellTheme {
        Surface(color = MaterialTheme.colorScheme.background) {
            Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Text(stringResource(R.string.shell_server_title), style = MaterialTheme.typography.titleLarge)
                ServerCard(
                    ServerProfile("preview", "T13Test", "https://codeg.example.com", "http://192.168.1.10:3080"),
                    selected = true,
                    activeRoute = ActiveRouteKind.LAN,
                    status = ServerDualLatencyStatus(
                        primary = ServerLatencyStatus(ServerConnectionKind.ONLINE, latencyMs = 46),
                        lan = ServerLatencyStatus(ServerConnectionKind.ONLINE, latencyMs = 8),
                    ),
                    enabled = true, onSelect = {}, onEdit = {}, onDelete = {},
                )
                ServerInput(
                    value = "ftp://example.com", onValueChange = {},
                    label = stringResource(R.string.shell_server_address), enabled = true,
                    error = stringResource(R.string.shell_server_invalid),
                )
                ServerInput(
                    value = "T13Test", onValueChange = {},
                    label = stringResource(R.string.shell_server_name), enabled = true,
                )
                ShellPrimaryButton(text = stringResource(R.string.shell_server_add), onClick = {})
                ShellSecondaryButton(text = stringResource(R.string.shell_server_cancel), onClick = {})
            }
        }
    }
}
