// One camera's settings, its software updates, and renaming and removing
// cameras (the iOS app's CameraSettingsView.swift, UpdateView.swift and
// CameraManagement.swift). App-wide settings stay in SettingsSheet.
package sh.whitebox.app.ui

import android.text.format.Formatter
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import sh.whitebox.app.LocalActivity
import sh.whitebox.app.WhiteboxApp
import sh.whitebox.app.model.CameraSession
import sh.whitebox.app.store.PairedCamera
import sh.whitebox.kit.CameraName
import sh.whitebox.kit.DetectClass
import sh.whitebox.kit.DeviceRole
import sh.whitebox.kit.NotifyMode
import sh.whitebox.kit.OtaRelease
import sh.whitebox.kit.OtaStatus

private val Red = Color(0xFFFF6961)
private val Green = Color(0xFF30D158)

/** Settings for one camera: name, motion tracking, its alerts, paired
 *  devices, software updates, developer mode, and removal. */
@Composable
fun CameraSettingsSheet(app: WhiteboxApp, session: CameraSession, onDismiss: () -> Unit) {
    val alerts = app.alerts
    val actions = remember { CameraActions() }
    var showDevices by remember { mutableStateOf(false) }
    var showUpdate by remember { mutableStateOf(false) }
    var showDevMode by remember { mutableStateOf(false) }
    var showStorage by remember { mutableStateOf(false) }
    var showFeedback by remember { mutableStateOf(false) }
    val alertsOn = alerts.enabled && alerts.permission
    val mode = alerts.mode(session.id)
    val filtering = session.state?.detection == true && alertsOn && mode != NotifyMode.OFF
    Sheet("Camera Settings", onDismiss) { pad ->
        Column(Modifier.padding(pad).verticalScroll(rememberScrollState())) {
            Section("Camera") {
                if (session.isOwner) {
                    NavRow("Name", session.name) { actions.renaming = session.paired }
                } else {
                    Row2("Name", session.name)
                }
                HorizontalDivider(color = Fill)
                Row2("Role", if (session.isOwner) "Owner" else "Member")
                HorizontalDivider(color = Fill)
                Row2("Status", session.statusText)
                (session.state?.firmware ?: session.state?.version)?.let { fw ->
                    HorizontalDivider(color = Fill)
                    Row2("Firmware") { Text(fw, fontFamily = FontFamily.Monospace, fontSize = 13.sp, color = Secondary) }
                }
            }
            val tracking = session.state?.tracking
            if (tracking != null || alertsOn) {
                Section(
                    "Motion & Alerts",
                    when {
                        filtering -> "Turn on the things to be alerted about, or leave them all off to be alerted about any motion. " +
                            "An alert for one comes when the motion ends."
                        tracking != null -> "Motion tracking turns the camera to follow what moves."
                        else -> null
                    },
                ) {
                    if (tracking != null) {
                        SwitchRow("Motion Tracking", tracking, enabled = session.controlReady) { session.setTracking(it) }
                    }
                    if (alertsOn) {
                        if (tracking != null) HorizontalDivider(color = Fill)
                        var open by remember { mutableStateOf(false) }
                        Box {
                            Row2("Motion Alerts", if (mode == NotifyMode.OFF) "Off" else "Always", Modifier.clickable { open = true })
                            DropdownMenu(open, { open = false }) {
                                DropdownMenuItem({ Text("Always") }, { open = false; alerts.setMode(NotifyMode.ALWAYS, session.id) })
                                DropdownMenuItem({ Text("Off") }, { open = false; alerts.setMode(NotifyMode.OFF, session.id) })
                            }
                        }
                        if (filtering) {
                            for (c in DetectClass.choices) {
                                HorizontalDivider(color = Fill)
                                SwitchRow("Alert on ${c.title}", c in alerts.classes(session.id)) { alerts.setClass(c, it, session.id) }
                            }
                        }
                    }
                }
            }
            Section("Storage & Cloud") {
                val storage = session.state?.storage
                NavRow(
                    "Storage & Cloud Backup",
                    storage?.let { if (it.cloudEnabled) it.cloudMode.label else if (it.smartRetention) "Smart SD" else "SD" },
                ) { showStorage = true }
            }
            Section("Sharing") {
                NavRow("Paired Devices", if (session.pendingJoins.isEmpty()) null else "${session.pendingJoins.size} waiting", if (session.pendingJoins.isEmpty()) Secondary else Motion) {
                    showDevices = true
                }
            }
            if (session.isOwner) {
                Section("Advanced") {
                    NavRow("Software Update", session.state?.firmware) { showUpdate = true }
                    HorizontalDivider(color = Fill)
                    NavRow("Developer Mode", if (session.state?.devMode == true) "On" else "Off") { showDevMode = true }
                }
            }
            Section("Support & Diagnostics") {
                NavRow("Send Feedback & Debug Logs") { showFeedback = true }
            }
            Section {
                TextButton(onClick = { actions.removing = session.paired }, modifier = Modifier.padding(horizontal = 4.dp)) {
                    Text("Remove Camera…", color = Red)
                }
            }
        }
    }
    if (showDevices) DevicesSheet(app, session) { showDevices = false }
    if (showUpdate) UpdateSheet(session) { showUpdate = false }
    if (showDevMode) DeveloperModeSheet(session) { showDevMode = false }
    if (showStorage) StorageSettingsSheet(session) { showStorage = false }
    if (showFeedback) FeedbackSheet(app, session.id) { showFeedback = false }
    CameraManagement(app, actions, onRemoved = onDismiss)
}

/** A row that opens something. */
@Composable
private fun NavRow(label: String, value: String? = null, valueColor: Color = Secondary, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, modifier = Modifier.weight(1f))
        value?.let { Text(it, color = valueColor, maxLines = 1) }
        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = Tertiary)
    }
}

val CameraSession.statusText: String
    get() = when (online) {
        true -> if (state?.privacy == true) "Privacy Mode" else if (motion) "Motion now" else "Online"
        false -> "Offline"
        null -> "Connecting…"
    }

val CameraSession.dotColor: Color
    get() = when (online) {
        true -> if (state?.privacy == true) Secondary else if (motion) Motion else Green
        false -> Color(0xFFFF453A)
        null -> Color.Gray
    }

// MARK: - Software update

/** Check the camera's GitHub Releases for signed firmware and install it
 *  (owner only, after biometrics). */
@Composable
fun UpdateSheet(session: CameraSession, onDismiss: () -> Unit) {
    val activity = LocalActivity.current
    val context = LocalContext.current
    val haptics = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    var checking by remember { mutableStateOf(false) }
    var starting by remember { mutableStateOf(false) }
    var info by remember { mutableStateOf<CameraSession.UpdateCheck?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var waitingForReboot by remember { mutableStateOf(false) }
    var sawOffline by remember { mutableStateOf(false) }
    var installed by remember { mutableStateOf<String?>(null) }
    val ota = session.otaStatus
    val updating = waitingForReboot || ota is OtaStatus.Checking || ota is OtaStatus.Downloading ||
        ota is OtaStatus.Verifying || ota is OtaStatus.Flashing || ota is OtaStatus.Rebooting

    fun check() = scope.launch {
        checking = true
        error = null
        try {
            info = session.checkUpdate()
        } catch (e: Exception) {
            error = e.message
        } finally {
            checking = false
        }
    }

    fun install(release: OtaRelease) = scope.launch {
        if (!activity.authenticate("Install ${release.version} on ${session.name}")) return@launch
        starting = true
        error = null
        installed = null
        sawOffline = false
        try {
            session.startUpdate(release.tag)
        } catch (e: Exception) {
            error = e.message
        } finally {
            starting = false
        }
    }

    fun finishReboot() {
        waitingForReboot = false
        sawOffline = false
        scope.launch {
            session.refreshState()
            installed = session.state?.firmware ?: session.state?.version
            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
            check()
        }
    }

    LaunchedEffect(Unit) { if (!updating && session.controlReady) check() }
    LaunchedEffect(ota) {
        when (ota) {
            is OtaStatus.Flashing, is OtaStatus.Rebooting -> waitingForReboot = true
            is OtaStatus.Failed -> {
                waitingForReboot = false
                sawOffline = false
            }
            null -> if (waitingForReboot && sawOffline) finishReboot()
            else -> {}
        }
    }
    LaunchedEffect(session.controlReady) {
        if (!waitingForReboot) return@LaunchedEffect
        if (!session.controlReady) sawOffline = true else if (sawOffline) finishReboot()
    }
    LaunchedEffect(session.online) { if (waitingForReboot && session.online == false) sawOffline = true }

    Sheet("Software Update", onDismiss, actions = { if (checking || starting) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp) }) { pad ->
        Column(Modifier.padding(pad).verticalScroll(rememberScrollState())) {
            Section("Camera") {
                Row2("Installed", session.state?.firmware ?: info?.current ?: session.state?.version ?: "Unknown")
                session.state?.otaRepo?.let { repo ->
                    HorizontalDivider(color = Fill)
                    Row2("Releases") { Text(repo, fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = Secondary) }
                }
            }
            installed?.let {
                Section { IconLine(Icons.Filled.CheckCircle, "Updated to $it", Green) }
            }
            val i = info
            when {
                updating -> Section(
                    "Installing update",
                    "Don't unplug ${session.name} while its firmware is written. It restarts by itself and reconnects.",
                ) { UpdateProgress(session, ota, sawOffline) }
                i != null -> {
                    val release = i.available
                    if (release != null && !i.upToDate) {
                        Section(
                            "Update available",
                            if (release.layoutMigration) {
                                "This update also changes how the camera's storage is laid out. Its Wi-Fi, pairings and settings are saved and put back."
                            } else {
                                "Updates are checked against the release signing key before they are written. Wi-Fi, pairings and settings stay."
                            },
                        ) {
                            Row2("New version", release.version)
                            HorizontalDivider(color = Fill)
                            Row2("Download", Formatter.formatShortFileSize(context, release.size))
                            release.notes?.takeIf { it.isNotBlank() }?.let {
                                HorizontalDivider(color = Fill)
                                Text(it, fontSize = 13.sp, color = Secondary, modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp))
                            }
                            HorizontalDivider(color = Fill)
                            TextButton(enabled = !starting && session.controlReady, onClick = { install(release) }, modifier = Modifier.padding(horizontal = 4.dp)) {
                                Text("Install ${release.version}")
                            }
                        }
                    } else {
                        Section {
                            IconLine(Icons.Outlined.CheckCircle, if (release == null) "No releases published yet." else "${session.name} is up to date.", Secondary)
                            if (release != null) {
                                HorizontalDivider(color = Fill)
                                TextButton(enabled = !starting && session.controlReady, onClick = { install(release) }, modifier = Modifier.padding(horizontal = 4.dp)) {
                                    Text("Reinstall ${release.version}")
                                }
                            }
                        }
                    }
                }
                checking -> Section {
                    Row(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(12.dp))
                        Text("Checking GitHub Releases…", color = Secondary)
                    }
                }
                session.state?.otaRepo == null -> Section {
                    Text("This camera's firmware can't be updated from the app yet.", color = Secondary, modifier = Modifier.padding(16.dp))
                }
            }
            val message = (ota as? OtaStatus.Failed)?.message ?: error
            message?.let { Text(it, color = Red, modifier = Modifier.padding(horizontal = 28.dp, vertical = 8.dp)) }
            if (!updating) {
                Section {
                    TextButton(enabled = !checking && session.controlReady, onClick = { check() }, modifier = Modifier.padding(horizontal = 4.dp)) {
                        Text("Check for Updates")
                    }
                }
            }
        }
    }
}

@Composable
private fun IconLine(icon: androidx.compose.ui.graphics.vector.ImageVector, text: String, tint: Color) {
    Row(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, tint = tint, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(10.dp))
        Text(text, color = tint)
    }
}

@Composable
private fun UpdateProgress(session: CameraSession, ota: OtaStatus?, sawOffline: Boolean) {
    if (ota is OtaStatus.Downloading) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row {
                Text("Downloading ${ota.tag}…", modifier = Modifier.weight(1f))
                Text("${ota.percent}%", color = Secondary)
            }
            LinearProgressIndicator({ ota.percent / 100f }, Modifier.fillMaxWidth())
        }
        return
    }
    val text = when (ota) {
        OtaStatus.Checking -> "Checking the release signature…"
        is OtaStatus.Verifying -> "Checking ${ota.tag}…"
        is OtaStatus.Flashing -> "Writing ${ota.tag}…"
        is OtaStatus.Rebooting -> if (sawOffline) "Waiting for ${session.name} to reconnect…" else "Restarting into ${ota.tag}…"
        else -> "Waiting for ${session.name} to finish updating…"
    }
    Row(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
        Spacer(Modifier.width(12.dp))
        Text(text)
    }
}

// MARK: - Rename and remove

/** Set `renaming` or `removing` to start; `CameraManagement` shows the
 *  dialogs, asks for biometrics, and offers "this phone only" if the
 *  camera can't be told. */
class CameraActions {
    var renaming by mutableStateOf<PairedCamera?>(null)
    var removing by mutableStateOf<PairedCamera?>(null)
}

@Composable
fun CameraManagement(app: WhiteboxApp, actions: CameraActions, onRemoved: () -> Unit = {}) {
    val activity = LocalActivity.current
    val scope = rememberCoroutineScope()
    var failed by remember { mutableStateOf<Pair<PairedCamera, String>?>(null) }
    var renameError by remember { mutableStateOf<String?>(null) }

    actions.renaming?.let { c ->
        var name by remember(c.id) { mutableStateOf(c.camera.name) }
        AlertDialog(
            onDismissRequest = { actions.renaming = null },
            title = { Text("Rename Camera") },
            text = {
                Column {
                    OutlinedTextField(
                        name, { name = it }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(capitalization = KeyboardCapitalization.Words),
                    )
                    Text("Every phone that uses this camera sees the new name.", fontSize = 13.sp, color = Secondary, modifier = Modifier.padding(top = 8.dp))
                }
            },
            confirmButton = {
                TextButton(enabled = CameraName.check(name).isSuccess, onClick = {
                    actions.renaming = null
                    scope.launch {
                        try {
                            app.model.session(c.id)?.rename(name)
                        } catch (e: Exception) {
                            renameError = e.message ?: "The camera couldn't be renamed."
                        }
                    }
                }) { Text("Rename") }
            },
            dismissButton = { TextButton(onClick = { actions.renaming = null }) { Text("Cancel") } },
        )
    }
    renameError?.let {
        AlertDialog(
            onDismissRequest = { renameError = null },
            title = { Text("Couldn't Rename") },
            text = { Text(it) },
            confirmButton = { TextButton(onClick = { renameError = null }) { Text("OK") } },
        )
    }
    actions.removing?.let { c ->
        AlertDialog(
            onDismissRequest = { actions.removing = null },
            title = { Text("Remove ${c.camera.name}?") },
            text = {
                Text(
                    if (c.role == DeviceRole.OWNER) {
                        "This phone stops being able to watch or control it. If no other phone uses it, it goes back to setup mode, ready to be set up again."
                    } else {
                        "This phone stops being able to watch it. An owner can invite it again."
                    },
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    actions.removing = null
                    scope.launch {
                        if (!activity.authenticate("Remove ${c.camera.name}")) return@launch
                        try {
                            app.model.remove(c.id)
                            onRemoved()
                        } catch (e: Exception) {
                            failed = c to (e.message ?: "")
                        }
                    }
                }) { Text("Remove Camera", color = Red) }
            },
            dismissButton = { TextButton(onClick = { actions.removing = null }) { Text("Cancel") } },
        )
    }
    failed?.let { (c, message) ->
        AlertDialog(
            onDismissRequest = { failed = null },
            title = { Text("Couldn't Reach ${c.camera.name}") },
            text = { Text("$message It can be removed from this phone only; the camera will still list this phone until an owner removes it there.".trim()) },
            confirmButton = {
                TextButton(onClick = {
                    failed = null
                    app.model.forget(c.id)
                    onRemoved()
                }) { Text("Remove from This Phone", color = Red) }
            },
            dismissButton = { TextButton(onClick = { failed = null }) { Text("Cancel") } },
        )
    }
}

/** Rename (owners) and remove, for a camera's long-press menu. */
@Composable
fun CameraMenu(camera: PairedCamera, actions: CameraActions, open: Boolean, onClose: () -> Unit) {
    DropdownMenu(open, onClose) {
        if (camera.role == DeviceRole.OWNER) {
            DropdownMenuItem({ Text("Rename") }, { onClose(); actions.renaming = camera })
        }
        DropdownMenuItem({ Text("Remove Camera", color = Red) }, { onClose(); actions.removing = camera })
    }
}
