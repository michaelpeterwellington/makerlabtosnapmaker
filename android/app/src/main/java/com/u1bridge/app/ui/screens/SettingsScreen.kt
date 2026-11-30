package com.u1bridge.app.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.webkit.CookieManager
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.u1bridge.app.data.AppSettings
import com.u1bridge.app.printer.PrinterAddress
import com.u1bridge.app.ui.MainViewModel
import com.u1bridge.app.ui.components.KeyValueMono
import com.u1bridge.app.ui.components.Note
import com.u1bridge.app.ui.components.SectionCard

@Composable
fun SettingsScreen(vm: MainViewModel, settings: AppSettings, padding: PaddingValues) {
    val context = LocalContext.current
    var backendUrl by remember(settings.backendUrl) { mutableStateOf(settings.backendUrl) }
    var secret by remember(settings.backendSecret) { mutableStateOf(settings.backendSecret) }
    var host by remember(settings.printerHost) { mutableStateOf(settings.printerHost) }
    var port by remember(settings.printerPort) { mutableStateOf(settings.printerPort.toString()) }
    var apiKey by remember(settings.moonrakerApiKey) { mutableStateOf(settings.moonrakerApiKey) }
    var ntfy by remember(settings.ntfyUrl) { mutableStateOf(settings.ntfyUrl) }

    val dirty = backendUrl != settings.backendUrl || secret != settings.backendSecret || host != settings.printerHost ||
        port != settings.printerPort.toString() || apiKey != settings.moonrakerApiKey || ntfy != settings.ntfyUrl
    val portNum = port.toIntOrNull()
    val parsedHost = PrinterAddress.parse(host, portNum ?: PrinterAddress.DEFAULT_PORT)

    fun save() {
        vm.updateSettings {
            it.copy(
                backendUrl = backendUrl.trim(), backendSecret = secret.trim(),
                printerHost = host.trim().removeSuffix("/"),
                printerPort = portNum ?: PrinterAddress.DEFAULT_PORT,
                moonrakerApiKey = apiKey.trim(), ntfyUrl = ntfy.trim(),
            )
        }
        vm.toast("Settings saved")
    }

    Column(
        Modifier.verticalScroll(rememberScrollState()).padding(padding).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        SectionCard {
            Text("Printing", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            SwitchRow("Start immediately", "Skip the \"bed is clear\" check. Off by default.", settings.startImmediately) { v ->
                vm.updateSettings { it.copy(startImmediately = v) }
            }
            SwitchRow("Keep the creator's settings", "Supports, brim, walls and infill", settings.keepCreatorSettings) { v ->
                vm.updateSettings { it.copy(keepCreatorSettings = v) }
            }
            SwitchRow("Bed levelling before each print", "Default for the confirm screen", settings.bedLevelDefault) { v ->
                vm.updateSettings { it.copy(bedLevelDefault = v) }
            }
        }

        SectionCard {
            Text("Slicing", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            SwitchRow(
                "Slice on this phone",
                if (settings.sliceLocally) "Built-in Snapmaker Orca slicer. No server needed." else "Models are sent to your slicing server.",
                settings.sliceLocally,
            ) { v -> vm.updateSettings { it.copy(sliceLocally = v) } }
            if (settings.sliceLocally && com.u1bridge.app.BuildConfig.DEBUG) {
                SwitchRow("Fake slicer (debug)", "Stand-in G-code for testing the app. Never print it.", settings.useFakeSlicer) { v ->
                    vm.updateSettings { it.copy(useFakeSlicer = v) }
                }
            }
            if (settings.sliceLocally) {
                OutlinedButton(onClick = { vm.testServer() }) { Text("Test slicer") }
            } else {
                Field("Backend URL", backendUrl, { backendUrl = it }, placeholder = "https://u1-bridge.up.railway.app", keyboard = KeyboardType.Uri)
                Field("Backend secret", secret, { secret = it }, secret = true)
                if (backendUrl.isNotBlank() && !backendUrl.trim().startsWith("https://")) {
                    Text("The backend URL should start with https://", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
                OutlinedButton(onClick = { if (dirty) save(); vm.testServer() }) { Text("Test server") }
            }
        }

        SectionCard {
            Text("Printer", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Field("Printer address", host, { host = it }, placeholder = "192.168.1.50, 100.x.y.z or https://…", keyboard = KeyboardType.Uri)
            Note("A host or IP uses http:// and the port below. A full URL (http:// or https://) uses its own port.")
            Field("Port (for a bare host or IP)", port, { port = it.filter(Char::isDigit).take(5) }, keyboard = KeyboardType.Number)
            parsedHost?.let { Note("Moonraker: ${it.httpBase} · websocket: ${it.wsUrl}") }
            Field("Moonraker API key (optional)", apiKey, { apiKey = it }, secret = true)
            if (host.isNotBlank() && parsedHost == null) {
                Text("That doesn't look like a host name or IP address.", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            } else if (parsedHost != null && !parsedHost.secure && !PrinterAddress.isPrivateHost(parsedHost.host)) {
                Note("This doesn't look like a LAN or Tailscale address. The printer is reached over plain HTTP, so keep it on your private network.")
            }
            OutlinedButton(onClick = { if (dirty) save(); vm.testPrinter() }) { Text("Test printer") }
        }

        SectionCard {
            Text("Notifications", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            NotificationPermissionRow()
            Note(
                if (settings.sliceLocally) "Slicing on the phone notifies you here when a job needs you or is sliced. ntfy is only used by the remote server."
                else "The server posts to ntfy when slicing finishes or needs you. Subscribe to the same topic in the ntfy app."
            )
            Field("ntfy topic URL", ntfy, { ntfy = it }, placeholder = "https://ntfy.sh/your-long-random-topic", keyboard = KeyboardType.Uri)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(enabled = ntfy.isNotBlank(), onClick = {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("ntfy topic", ntfy.trim()))
                    vm.toast("Copied")
                }) { Text("Copy") }
            }
        }

        Button(enabled = dirty, onClick = { save() }, modifier = Modifier.fillMaxWidth()) { Text("Save") }

        SectionCard {
            Text("Colour matching", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            KeyValueMono("Match automatically", "ΔE ≤ 10")
            KeyValueMono("Ask me", "ΔE 10–25")
            KeyValueMono("No match", "ΔE > 25")
            Note(if (settings.sliceLocally) "Built into the app." else "Set on the server.")
        }

        SectionCard {
            Text("MakerWorld login", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Note("Log in on the Browse tab with email + password + the emailed code. Google sign-in doesn't work inside apps; add a password to your account once instead. The app never sees your password.")
            OutlinedButton(onClick = {
                CookieManager.getInstance().removeAllCookies { CookieManager.getInstance().flush() }
                vm.toast("Signed out of MakerWorld")
            }) { Text("Sign out of MakerWorld") }
        }
        Note("U1 Bridge ${com.u1bridge.app.BuildConfig.VERSION_NAME}", Modifier.align(Alignment.CenterHorizontally))
    }
}

/** Android 13+: the app's own notifications (upload done, print progress, print finished) need permission. */
@Composable
private fun NotificationPermissionRow() {
    if (android.os.Build.VERSION.SDK_INT < 33) return
    val context = LocalContext.current
    fun granted() = androidx.core.content.ContextCompat.checkSelfPermission(
        context, android.Manifest.permission.POST_NOTIFICATIONS,
    ) == android.content.pm.PackageManager.PERMISSION_GRANTED
    var ok by remember { mutableStateOf(granted()) }
    val launcher = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission(),
    ) { ok = it }
    if (ok) {
        Note("App notifications are on: sending, print progress and print finished.")
    } else {
        Text("App notifications are off, so you won't hear when a print finishes.", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { launcher.launch(android.Manifest.permission.POST_NOTIFICATIONS) }) { Text("Allow notifications") }
            TextButton(onClick = {
                context.startActivity(
                    android.content.Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                        .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, context.packageName)
                )
            }) { Text("System settings") }
        }
    }
}

@Composable
private fun SwitchRow(title: String, sub: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title)
            if (sub.isNotBlank()) Note(sub)
        }
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

@Composable
private fun Field(
    label: String,
    value: String,
    onChange: (String) -> Unit,
    placeholder: String? = null,
    secret: Boolean = false,
    keyboard: KeyboardType = KeyboardType.Text,
) {
    var show by remember { mutableStateOf(false) }
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        placeholder = placeholder?.let { { Text(it) } },
        singleLine = true,
        visualTransformation = if (secret && !show) PasswordVisualTransformation() else VisualTransformation.None,
        keyboardOptions = KeyboardOptions(keyboardType = if (secret) KeyboardType.Password else keyboard, autoCorrectEnabled = false),
        trailingIcon = if (secret) ({ TextButton(onClick = { show = !show }) { Text(if (show) "Hide" else "Show") } }) else null,
        modifier = Modifier.fillMaxWidth(),
    )
}
