package app.codeg.android.shell.server

import android.content.res.Configuration
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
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
import app.codeg.android.R
import app.codeg.android.core.datastore.ServerProfile
import app.codeg.android.shell.ShellHost
import app.codeg.android.shell.display.ShellDestructiveButton
import app.codeg.android.shell.display.ShellDialog
import app.codeg.android.shell.display.ShellPrimaryButton
import app.codeg.android.shell.display.ShellSecondaryButton
import app.codeg.android.shell.display.ShellShapes
import app.codeg.android.shell.display.ShellTheme
import app.codeg.android.shell.display.ShellTopBar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.SocketTimeoutException
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException

@Composable
internal fun ServerManager(feature: ServerFeature, host: ShellHost, onClose: () -> Unit) {
    val profiles by feature.profiles.collectAsState()
    val current by feature.current.collectAsState()
    var editing by remember { mutableStateOf<ServerProfile?>(null) }
    var adding by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<ServerProfile?>(null) }
    var confirmingClearData by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    if (adding || editing != null) {
        ServerEditor(feature, host, editing, onDone = { adding = false; editing = null }, onCancel = { adding = false; editing = null })
        return
    }
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(Modifier.safeDrawingPadding().padding(horizontal = 24.dp)) {
            ShellTopBar(
                title = stringResource(R.string.shell_server_title),
                navigationIcon = Icons.Default.Close,
                navigationLabel = stringResource(R.string.shell_server_close),
                navigationEnabled = !busy,
                onNavigate = onClose,
            )
            Column(
                Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                profiles.forEach { profile ->
                    ServerCard(
                        profile = profile,
                        selected = serverOrigin(profile.baseUrl) == current && feature.selectedId == profile.id,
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
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Column(
                modifier = Modifier.fillMaxWidth().padding(vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                ShellPrimaryButton(
                    text = stringResource(R.string.shell_server_add),
                    enabled = !busy,
                    onClick = { adding = true },
                )
                ShellSecondaryButton(
                    text = stringResource(R.string.shell_update_check),
                    enabled = !busy,
                    onClick = { host.checkForUpdates() },
                )
                TextButton(
                    enabled = !busy,
                    onClick = { confirmingClearData = true },
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.textButtonColors(
                        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    ),
                ) {
                    Text(stringResource(R.string.shell_server_clear_web_data))
                }
            }
        }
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
                TextButton(enabled = !busy, onClick = { deleting = null }) {
                    Text(stringResource(R.string.shell_server_cancel))
                }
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
                TextButton(onClick = { confirmingClearData = false }) {
                    Text(stringResource(R.string.shell_server_cancel))
                }
            },
        ) {
            Text(stringResource(R.string.shell_server_clear_web_data_confirm))
        }
    }
}

@Composable
internal fun ServerEditor(feature: ServerFeature, host: ShellHost, profile: ServerProfile?, onDone: () -> Unit, onCancel: (() -> Unit)? = null) {
    var address by rememberSaveable(profile?.id) { mutableStateOf(profile?.baseUrl ?: "") }
    var name by rememberSaveable(profile?.id) { mutableStateOf(profile?.name ?: "") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<Int?>(null) }
    var pending by remember { mutableStateOf<ServerProfile?>(null) }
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
        val value = ServerProfile(profile?.id ?: UUID.randomUUID().toString(), name.trim(), origin)
        busy = true
        scope.launch {
            val problem = probe(origin)
            busy = false
            if (problem == null) persist(value) else { error = problem; pending = value }
        }
    }
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(
            Modifier
                .safeDrawingPadding()
                .imePadding()
                .padding(horizontal = 24.dp, vertical = 12.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            if (onCancel != null) {
                ShellTopBar(
                    title = stringResource(if (profile == null) R.string.shell_server_add else R.string.shell_server_edit_title),
                    navigationIcon = Icons.AutoMirrored.Filled.ArrowBack,
                    navigationLabel = stringResource(R.string.shell_server_cancel),
                    navigationEnabled = !busy,
                    onNavigate = onCancel,
                )
            } else {
                Column(
                    modifier = Modifier.padding(top = 12.dp),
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
                onImeAction = { nameFocus.requestFocus() },
            )
            ServerInput(
                value = name, onValueChange = { name = it },
                label = stringResource(R.string.shell_server_name), enabled = !busy,
                placeholder = stringResource(R.string.shell_server_name_placeholder),
                imeAction = ImeAction.Done,
                onImeAction = ::submit,
                fieldModifier = Modifier.focusRequester(nameFocus),
            )
            Spacer(Modifier.height(4.dp))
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
                Text(stringResource(if (busy) R.string.shell_server_checking else R.string.shell_server_save))
            }
            if (onCancel == null) {
                ShellSecondaryButton(
                    text = stringResource(R.string.shell_update_check),
                    enabled = !busy,
                    onClick = { host.checkForUpdates() },
                )
            } else {
                ShellSecondaryButton(
                    text = stringResource(R.string.shell_server_cancel),
                    enabled = !busy,
                    onClick = onCancel,
                )
            }
        }
    }
    pending?.let { value ->
        ShellDialog(
            onDismissRequest = { if (!busy) pending = null },
            title = stringResource(R.string.shell_server_probe_failed),
            confirmButton = {
                Button(enabled = !busy, shape = ShellShapes.Button, onClick = { persist(value) }) {
                    Text(stringResource(R.string.shell_server_save_anyway))
                }
            },
            dismissButton = {
                TextButton(enabled = !busy, onClick = { pending = null }) {
                    Text(stringResource(R.string.shell_server_cancel))
                }
            },
        ) {
            Text(stringResource(error ?: R.string.shell_server_unreachable))
        }
    }
}

@Composable
private fun ServerCard(
    profile: ServerProfile,
    selected: Boolean,
    enabled: Boolean,
    onSelect: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    var menuOpen by remember(profile.id) { mutableStateOf(false) }
    val title = profile.name.ifBlank { profile.baseUrl }
    Card(
        onClick = onSelect, enabled = enabled,
        modifier = Modifier.fillMaxWidth().semantics { this.selected = selected },
        shape = ShellShapes.Card,
        border = BorderStroke(
            width = if (selected) 1.5.dp else 1.dp,
            color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
        ),
        colors = CardDefaults.cardColors(
            containerColor = if (selected) MaterialTheme.colorScheme.surfaceContainerLow else MaterialTheme.colorScheme.surface,
        ),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(start = 16.dp, top = 14.dp, end = 6.dp, bottom = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        title,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (selected) Surface(
                        shape = ShellShapes.Badge,
                        color = MaterialTheme.colorScheme.primary,
                        contentColor = MaterialTheme.colorScheme.onPrimary,
                    ) {
                        Text(
                            stringResource(R.string.shell_server_current),
                            Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                }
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
                DropdownMenu(expanded = menuOpen && enabled, onDismissRequest = { menuOpen = false }) {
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
    }
}

@Composable
private fun ServerInput(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    enabled: Boolean,
    placeholder: String = "",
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
                    ServerProfile("preview", "T13Test", "http://127.0.0.1:3082"),
                    selected = true, enabled = true, onSelect = {}, onEdit = {}, onDelete = {},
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

private val probeClient = OkHttpClient.Builder().connectTimeout(8, TimeUnit.SECONDS)
    .readTimeout(8, TimeUnit.SECONDS).callTimeout(10, TimeUnit.SECONDS)
    .followRedirects(false).followSslRedirects(false).build()

private suspend fun probe(origin: String): Int? = withContext(Dispatchers.IO) {
    try {
        probeClient.newCall(Request.Builder().url("$origin/").get().build()).execute().use { response ->
            val body = response.body
            val sample = if (body == null || response.code !in 200..299) "" else body.byteStream().use { input ->
                val bytes = ByteArray(64 * 1024)
                var count = 0
                while (count < bytes.size) {
                    val read = input.read(bytes, count, bytes.size - count)
                    if (read < 0) break
                    count += read
                }
                String(bytes, 0, count, Charsets.UTF_8)
            }
            when (classifyServerProbe(response.code, response.header("Content-Type").orEmpty(), sample)) {
                ServerProbeOutcome.READY -> null
                ServerProbeOutcome.AUTH_REQUIRED -> R.string.shell_server_auth_required
                ServerProbeOutcome.NOT_FOUND -> R.string.shell_server_not_found
                ServerProbeOutcome.SERVER_ERROR -> R.string.shell_server_http_error
                ServerProbeOutcome.UNRECOGNIZED -> R.string.shell_server_unrecognized
            }
        }
    } catch (_: SocketTimeoutException) { R.string.shell_server_timeout }
    catch (_: java.io.InterruptedIOException) { R.string.shell_server_timeout }
    catch (_: SSLException) { R.string.shell_server_certificate }
    catch (_: java.io.IOException) { R.string.shell_server_unreachable }
}
