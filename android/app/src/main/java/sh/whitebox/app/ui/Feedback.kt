// Send a bug report or feedback, with the app's recent debug log attached
// (iOS: Views/FeedbackView.swift).
package sh.whitebox.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import sh.whitebox.app.WhiteboxApp
import sh.whitebox.app.model.DebugLog
import sh.whitebox.app.model.Feedback
import sh.whitebox.app.model.FeedbackCategory

@Composable
fun FeedbackSheet(app: WhiteboxApp, preselectedCamera: String? = null, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val model = app.model
    var category by remember { mutableStateOf(FeedbackCategory.BUG) }
    var camera by remember { mutableStateOf(preselectedCamera ?: model.cameras.singleOrNull()?.id) }
    var message by remember { mutableStateOf("") }
    var diagnostics by remember { mutableStateOf(true) }
    var sending by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var sent by remember { mutableStateOf<String?>(null) }

    fun send() {
        sending = true
        error = null
        scope.launch {
            try {
                val id = Feedback.submit(context, model, model.cameras.firstOrNull { it.id == camera }, category, message, diagnostics)
                DebugLog.info("app", "Submitted feedback report $id")
                sent = id
            } catch (e: Exception) {
                error = e.message ?: "Couldn't send feedback."
            }
            sending = false
        }
    }

    Sheet(
        "Send Feedback", onDismiss, dismissLabel = if (sent == null) "Cancel" else "Done",
        leading = { TextButton(onClick = onDismiss) { Text(if (sent == null) "Cancel" else "Done") } },
        actions = {
            if (sent == null) {
                if (sending) {
                    CircularProgressIndicator(Modifier.size(20.dp).padding(end = 4.dp), strokeWidth = 2.dp)
                } else {
                    TextButton(onClick = ::send, enabled = message.isNotBlank()) { Text("Send", fontWeight = FontWeight.Bold) }
                }
            }
        },
    ) { pad ->
        Column(Modifier.padding(pad).verticalScroll(rememberScrollState())) {
            val id = sent
            if (id != null) {
                Section {
                    Column(Modifier.fillMaxWidth().padding(vertical = 20.dp, horizontal = 16.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Icon(Icons.Filled.CheckCircle, null, tint = Color(0xFF30D158), modifier = Modifier.size(44.dp))
                        Text("Feedback Sent", fontWeight = FontWeight.SemiBold, fontSize = 17.sp)
                        Text("Thanks! Your report and debug log were saved so it can be looked into.", color = Secondary, textAlign = TextAlign.Center)
                        SelectionContainer { Text(id, color = Secondary, fontSize = 12.sp, fontFamily = FontFamily.Monospace) }
                    }
                }
                return@Column
            }
            Section("Details") {
                var catMenu by remember { mutableStateOf(false) }
                Box {
                    Row2("Category", category.label, Modifier.clickable { catMenu = true })
                    DropdownMenu(catMenu, { catMenu = false }) {
                        FeedbackCategory.entries.forEach { c -> DropdownMenuItem({ Text(c.label) }, { catMenu = false; category = c }) }
                    }
                }
                if (model.cameras.isNotEmpty()) {
                    HorizontalDivider(color = Fill)
                    var camMenu by remember { mutableStateOf(false) }
                    Box {
                        Row2("Camera", model.cameras.firstOrNull { it.id == camera }?.camera?.name ?: "General / All", Modifier.clickable { camMenu = true })
                        DropdownMenu(camMenu, { camMenu = false }) {
                            DropdownMenuItem({ Text("General / All") }, { camMenu = false; camera = null })
                            model.cameras.forEach { c -> DropdownMenuItem({ Text(c.camera.name) }, { camMenu = false; camera = c.id }) }
                        }
                    }
                }
            }
            Section("What Happened?") {
                OutlinedTextField(
                    message, { message = it },
                    placeholder = { Text("Describe what happened, what you tapped, and what you expected…") },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 140.dp).padding(8.dp),
                )
            }
            Section(
                "Diagnostics",
                "Includes recent app, WebRTC, hub, cloud and playback logs, connection stats, and the phone's model and Android version. Video, pictures and encryption keys are never included.",
            ) {
                SwitchRow("Include Debug Diagnostics", diagnostics) { diagnostics = it }
                if (diagnostics) {
                    HorizontalDivider(color = Fill)
                    Row2("Buffered Logs", "${DebugLog.count} lines")
                    HorizontalDivider(color = Fill)
                    Row2("Cameras", "${model.cameras.size}")
                    HorizontalDivider(color = Fill)
                    Row2("Network", Feedback.networkType(context))
                }
            }
            error?.let { Text(it, color = Color(0xFFFF6961), fontSize = 13.sp, modifier = Modifier.padding(horizontal = 28.dp, vertical = 4.dp)) }
        }
    }
}
