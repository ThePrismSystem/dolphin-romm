// SPDX-License-Identifier: GPL-2.0-or-later

package org.dolphinemu.dolphinemu.romm

import android.content.Context
import android.content.Intent
import android.net.TrafficStats
import android.os.Bundle
import android.os.Process
import android.text.format.Formatter
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.dolphinemu.dolphinemu.R
import org.dolphinemu.dolphinemu.romm.sync.RomMSaveSync
import org.dolphinemu.dolphinemu.ui.main.ThemeProvider
import org.dolphinemu.dolphinemu.ui.theme.DolphinScaffold
import org.dolphinemu.dolphinemu.ui.theme.DolphinTheme
import org.dolphinemu.dolphinemu.utils.ThemeHelper

class RomMSettingsActivity : AppCompatActivity(), ThemeProvider {
    override var themeId: Int = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        ThemeHelper.setTheme(this)
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent { DolphinTheme { RomMSettingsScreen(onBack = { finish() }) } }
    }

    override fun setTheme(themeId: Int) {
        super.setTheme(themeId)
        this.themeId = themeId
    }

    override fun onResume() {
        ThemeHelper.setCorrectTheme(this)
        super.onResume()
    }

    companion object {
        @JvmStatic
        fun launch(context: Context) = context.startActivity(Intent(context, RomMSettingsActivity::class.java))
    }
}

private val CACHE_SIZES_MIB = listOf(1024, 2048, 4096, 6144, 8192)

@Composable
private fun RomMSettingsScreen(onBack: () -> Unit) {
    val prefs = RomMManager.prefs
    val scope = rememberCoroutineScope()
    val status by RomMManager.status.collectAsState()
    val scan by RomMManager.scan.collectAsState()

    var server by remember { mutableStateOf(prefs.lastServer) }
    var username by remember { mutableStateOf(prefs.lastUsername) }
    var password by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<Int?>(null) }
    var askHttpFor by remember { mutableStateOf<String?>(null) }
    var syncSaves by remember { mutableStateOf(prefs.syncSaves) }
    var syncStates by remember { mutableStateOf(prefs.syncStates) }
    var cacheMib by remember { mutableIntStateOf(prefs.cacheSizeMib) }
    var pending by remember { mutableIntStateOf(RomMSaveSync.pendingCount()) }
    var lastSync by remember { mutableStateOf(prefs.lastSyncStatus) }
    val signedIn = status !is RomMManager.Status.NotConfigured && prefs.hasCredentials

    fun signIn(url: String, allowHttp: Boolean) {
        scope.launch {
            busy = true
            RomMManager.signIn(RomMCredentials(url, username.trim(), password, allowHttp))
            password = ""
            busy = false
        }
    }

    fun checkAndSignIn() {
        scope.launch {
            busy = true
            message = null
            val probe = withContext(Dispatchers.IO) { RomMManager.probe(RomMServer.probeTarget(server)) }
            busy = false
            when (val step = RomMServer.nextStep(server, probe)) {
                is RomMServer.Step.SignIn -> signIn(step.url, step.allowHttp)
                is RomMServer.Step.AskHttp -> askHttpFor = step.url
                RomMServer.Step.CertificateFailure -> message = R.string.romm_server_certificate
                RomMServer.Step.Unreachable -> message = R.string.romm_server_unreachable
            }
        }
    }

    DolphinScaffold(
        title = { Text(stringResource(R.string.romm_title)) },
        navigationIcon = {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.romm_back))
            }
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (!signedIn) {
                Text(statusText(status), style = MaterialTheme.typography.titleMedium)
                message?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
                OutlinedTextField(
                    value = server, onValueChange = { server = it },
                    label = { Text(stringResource(R.string.romm_server)) },
                    placeholder = { Text(stringResource(R.string.romm_server_hint)) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = username, onValueChange = { username = it },
                    label = { Text(stringResource(R.string.romm_username)) },
                    singleLine = true, modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = password, onValueChange = { password = it },
                    label = { Text(stringResource(R.string.romm_password)) },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    modifier = Modifier.fillMaxWidth(),
                )
                Button(
                    onClick = ::checkAndSignIn,
                    enabled = !busy && server.isNotBlank() && username.isNotBlank() && password.isNotEmpty(),
                ) {
                    Text(stringResource(if (busy) R.string.romm_checking_server else R.string.romm_sign_in))
                }
            } else {
                LibraryStepList(LibrarySteps.of(status, scan?.overall), username = prefs.lastUsername)
                Text("${prefs.lastUsername} @ ${prefs.lastServer}", style = MaterialTheme.typography.bodySmall)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = { scope.launch { busy = true; RomMManager.refreshLibrary(); busy = false } },
                        enabled = !busy && status !is RomMManager.Status.SigningIn &&
                            status !is RomMManager.Status.DownloadingList,
                    ) { Text(stringResource(R.string.romm_refresh)) }
                    OutlinedButton(
                        onClick = { scope.launch { RomMManager.signOut() } },
                        enabled = !busy,
                    ) { Text(stringResource(R.string.romm_sign_out)) }
                }
            }

            HorizontalDivider()
            Text(stringResource(R.string.romm_sync_heading), style = MaterialTheme.typography.titleMedium)
            SwitchRow(
                title = stringResource(R.string.romm_sync_saves),
                description = stringResource(R.string.romm_sync_saves_description),
                checked = syncSaves,
                onChange = { syncSaves = it; prefs.syncSaves = it },
            )
            SwitchRow(
                title = stringResource(R.string.romm_sync_states),
                description = stringResource(R.string.romm_sync_states_description),
                checked = syncStates,
                onChange = { syncStates = it; prefs.syncStates = it },
            )
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.romm_sync_pending, pending), modifier = Modifier.weight(1f))
                OutlinedButton(
                    onClick = {
                        scope.launch {
                            withContext(Dispatchers.IO) { RomMSaveSync.catchUp() }
                            pending = RomMSaveSync.pendingCount()
                            lastSync = prefs.lastSyncStatus
                        }
                    },
                    enabled = signedIn && pending > 0,
                ) { Text(stringResource(R.string.romm_sync_now)) }
            }
            if (lastSync.isNotEmpty()) Text(stringResource(R.string.romm_sync_last, lastSync))

            HorizontalDivider()
            Text(stringResource(R.string.romm_cache_heading), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.romm_cache_description), style = MaterialTheme.typography.bodySmall)
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.horizontalScroll(rememberScrollState()),
            ) {
                for (size in CACHE_SIZES_MIB) {
                    FilterChip(
                        selected = cacheMib == size,
                        onClick = { cacheMib = size; prefs.cacheSizeMib = size },
                        label = { Text(stringResource(R.string.romm_cache_size, size)) },
                    )
                }
            }
        }
    }

    askHttpFor?.let { url ->
        AlertDialog(
            onDismissRequest = { askHttpFor = null },
            title = { Text(stringResource(R.string.romm_http_title)) },
            text = { Text(stringResource(R.string.romm_http_message)) },
            confirmButton = {
                TextButton(onClick = { askHttpFor = null; signIn(url, allowHttp = true) }) {
                    Text(stringResource(R.string.romm_http_allow))
                }
            },
            dismissButton = {
                TextButton(onClick = { askHttpFor = null }) { Text(stringResource(R.string.romm_cancel)) }
            },
        )
    }
}

@Composable
private fun statusText(status: RomMManager.Status): String = when (status) {
    RomMManager.Status.NotConfigured -> stringResource(R.string.romm_status_not_configured)
    RomMManager.Status.SigningIn -> stringResource(R.string.romm_step_signing_in)
    RomMManager.Status.DownloadingList -> stringResource(R.string.romm_step_downloading)
    is RomMManager.Status.Connected -> stringResource(R.string.romm_status_connected, status.gameCount)
    is RomMManager.Status.Failed -> stringResource(R.string.romm_status_failed, status.message)
}

@Composable
private fun LibraryStepList(steps: List<LibrarySteps.Step>, username: String) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for (step in steps) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                val iconModifier = Modifier.size(20.dp)
                when (step.state) {
                    LibrarySteps.State.DONE -> Icon(
                        Icons.Filled.CheckCircle, contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary, modifier = iconModifier,
                    )
                    LibrarySteps.State.ACTIVE -> CircularProgressIndicator(modifier = iconModifier, strokeWidth = 2.dp)
                    LibrarySteps.State.FAILED -> Icon(
                        Icons.Filled.Warning, contentDescription = null,
                        tint = MaterialTheme.colorScheme.error, modifier = iconModifier,
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(stepText(step, username), style = MaterialTheme.typography.bodyLarge)
                    if (step.kind == LibrarySteps.Kind.READING) {
                        LinearProgressIndicator(
                            progress = { ScanProgress(step.count, step.total).fraction },
                            modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                        )
                    }
                    if (step.kind == LibrarySteps.Kind.DOWNLOADING) DownloadedAmount()
                }
            }
        }
    }
}

/** How much the app has received since the library download started, updated twice a second. */
@Composable
private fun DownloadedAmount() {
    val context = LocalContext.current
    var bytes by remember { mutableLongStateOf(0L) }
    LaunchedEffect(Unit) {
        while (true) {
            bytes = (TrafficStats.getUidRxBytes(Process.myUid()) - RomMManager.downloadStartRxBytes)
                .coerceAtLeast(0)
            delay(DOWNLOAD_POLL_MS)
        }
    }
    Text(
        stringResource(R.string.romm_step_downloaded, Formatter.formatShortFileSize(context, bytes)),
        style = MaterialTheme.typography.bodySmall,
    )
}

private const val DOWNLOAD_POLL_MS = 500L

@Composable
private fun stepText(step: LibrarySteps.Step, username: String): String = when (step.kind) {
    LibrarySteps.Kind.SIGNING_IN -> stringResource(R.string.romm_step_signing_in)
    LibrarySteps.Kind.SIGNED_IN -> stringResource(R.string.romm_step_signed_in, username)
    LibrarySteps.Kind.DOWNLOADING -> stringResource(R.string.romm_step_downloading)
    LibrarySteps.Kind.FOUND -> stringResource(R.string.romm_step_found, step.count)
    LibrarySteps.Kind.READING -> stringResource(R.string.romm_step_reading, step.count, step.total)
    LibrarySteps.Kind.READY -> stringResource(R.string.romm_step_ready)
    LibrarySteps.Kind.FAILED -> stringResource(R.string.romm_status_failed, step.message)
}

@Composable
private fun SwitchRow(title: String, description: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(description, style = MaterialTheme.typography.bodySmall)
        }
        Switch(checked = checked, onCheckedChange = onChange)
    }
}
