package dev.silas.glassvm.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import dev.silas.glassvm.MainActivity
import dev.silas.glassvm.audio.AudioChoice
import dev.silas.glassvm.audio.AudioDevices
import dev.silas.glassvm.UiState
import dev.silas.glassvm.glassVm
import dev.silas.glassvm.input.Key
import dev.silas.glassvm.input.KeyCodes
import dev.silas.glassvm.input.Keyboard
import dev.silas.glassvm.input.TouchpadView
import dev.silas.glassvm.vm.GraphicsChoice
import dev.silas.glassvm.vm.SettingsStore
import dev.silas.glassvm.vm.VmState
import kotlin.math.roundToInt

private val Colors = darkColorScheme(
    primary = Color(0xFF7FE3D4),
    onPrimary = Color(0xFF00201B),
    secondaryContainer = Color(0xFF1F4A52),
    background = Color(0xFF07161B),
    surface = Color(0xFF07161B),
    surfaceVariant = Color(0xFF12303A),
    error = Color(0xFFFFB59C),
)

@Composable
fun GlassVmScreen(activity: MainActivity) {
    MaterialTheme(colorScheme = Colors) {
        Surface(Modifier.fillMaxSize()) {
            var tab by rememberSaveable { mutableIntStateOf(0) }
            Column(Modifier.safeDrawingPadding()) {
                StatusHeader(activity)
                TabRow(tab) {
                    listOf("Control", "Settings", "Log").forEachIndexed { index, title ->
                        Tab(tab == index, onClick = { tab = index }, text = { Text(title) })
                    }
                }
                when (tab) {
                    0 -> ControlTab(activity)
                    1 -> SettingsTab(activity)
                    else -> LogTab(activity)
                }
            }
        }
    }
}

@Composable
private fun StatusHeader(activity: MainActivity) {
    val state by activity.glassVm.vm.state.collectAsState()
    val ui = activity.ui
    val image by activity.glassVm.imports.state.collectAsState()
    val ready = image.installed && image.bytes == null && ui.checks.isNotEmpty() && ui.checks.all { it.ok }
    Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title(state), style = MaterialTheme.typography.titleLarge)
            GraphicsLine(state)
            val glasses = ui.glasses
            val rate = if (glasses != null && state is VmState.Running) " · ${ui.framesPerSecond} new frames/s" else ""
            Text(
                if (glasses == null) "No external display connected" else glasses + rate,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        when (state) {
            is VmState.Off -> Button(activity::startVm, enabled = ready) { Text("Start") }
            VmState.Stopping -> OutlinedButton({ activity.glassVm.vm.forceOff() }) { Text("Force off") }
            else -> OutlinedButton({ activity.glassVm.vm.stop() }) { Text("Shut down") }
        }
    }
}

private fun title(state: VmState) = when (state) {
    is VmState.Off -> "Linux is off"
    is VmState.Booting -> "Starting Linux"
    is VmState.Running -> if (state.guest == null) "Reconnecting to Linux" else "Linux is running"
    VmState.Stopping -> "Shutting down"
}

/** Says what really draws the desktop, as the guest reported it. */
@Composable
private fun GraphicsLine(state: VmState) {
    val (text, problem) = when (state) {
        is VmState.Off -> (state.problem ?: return) to true
        is VmState.Booting -> "Trying ${state.gpu.label} graphics" to false
        is VmState.Running -> {
            val guest = state.guest ?: return
            if (guest.isOld) "The Linux image is older than the app. Please import the new one." to true
            else if (guest.accelerated) "GPU: ${guest.renderer}" to false
            else "No GPU acceleration: ${guest.renderer}" to true
        }
        VmState.Stopping -> return
    }
    Text(
        text, style = MaterialTheme.typography.bodyMedium,
        color = if (problem) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
    )
}

// ---------------------------------------------------------------- control

@Composable
private fun ColumnScope.ControlTab(activity: MainActivity) {
    val ui = activity.ui
    val image by activity.glassVm.imports.state.collectAsState()
    if (ui.checks.any { !it.ok } || !image.installed || image.bytes != null) {
        SetupList(activity)
        return
    }
    Column(Modifier.weight(1f).padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        AndroidView(
            factory = { TouchpadView(it, activity.gestures) },
            modifier = Modifier.fillMaxWidth().weight(1f).clip(RoundedCornerShape(20.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant),
        )
        if (ui.mouseConnected) {
            OutlinedButton(
                { if (ui.mouseCaptured) activity.releaseMouse() else activity.captureMouse() },
                Modifier.fillMaxWidth(),
            ) { Text(if (ui.mouseCaptured) "Release mouse (Right Ctrl)" else "Capture mouse") }
        }
        Keys(activity.keyboard, ui)
        Button(activity::showKeyboard, Modifier.fillMaxWidth()) { Text("Keyboard") }
    }
}

@Composable
private fun Keys(keyboard: Keyboard, ui: UiState) {
    val keys = listOf(
        Key.ESC to "Esc", Key.TAB to "Tab", Key.LEFT to "←", Key.UP to "↑", Key.DOWN to "↓", Key.RIGHT to "→",
        Key.ENTER to "Enter", Key.BACKSPACE to "⌫", Key.DELETE to "Del", Key.HOME to "Home", Key.END to "End",
        Key.PAGE_UP to "PgUp", Key.PAGE_DOWN to "PgDn",
    ) + (Key.F1.ordinal..Key.F12.ordinal).map { Key.entries[it] to Key.entries[it].name }
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        listOf(Key.CTRL to "Ctrl", Key.ALT to "Alt", Key.SHIFT to "Shift", Key.SUPER to "Super").forEach { (key, label) ->
            FilterChip(key in ui.sticky, { keyboard.toggleSticky(key) }, { Text(label) })
        }
    }
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        keys.forEach { (key, label) ->
            OutlinedButton({ keyboard.press(key) }, Modifier.heightIn(min = 48.dp)) { Text(label) }
        }
    }
}

// ---------------------------------------------------------------- setup

@Composable
private fun ColumnScope.SetupList(activity: MainActivity) {
    val ui = activity.ui
    Column(
        Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        ui.checks.forEach { check ->
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text((if (check.ok) "✓  " else "○  ") + check.title, fontWeight = FontWeight.Medium)
                if (!check.ok) {
                    check.help?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                    check.commands.forEach { Command(it) }
                }
            }
        }
        OutlinedButton(activity::refreshSetup) { Text("Check again") }
        ImageImport(activity)
    }
}

@Composable
private fun Command(command: String) {
    SelectionContainer {
        Text(
            command, fontFamily = FontFamily.Monospace, fontSize = 12.sp,
            modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant).padding(10.dp),
        )
    }
}

@Composable
private fun ImageImport(activity: MainActivity) {
    val image by activity.glassVm.imports.state.collectAsState()
    val state by activity.glassVm.vm.state.collectAsState()
    var confirm by remember { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text((if (image.installed) "✓  " else "○  ") + "Linux image", fontWeight = FontWeight.Medium)
        val progress = image.bytes
        if (progress != null) {
            Text("Importing, ${progress / 1_000_000} MB", style = MaterialTheme.typography.bodySmall)
            LinearProgressIndicator(Modifier.fillMaxWidth())
        } else {
            Text("Choose glass-vm-guest.zip. Linux can use up to 16 GB on this phone.", style = MaterialTheme.typography.bodySmall)
            image.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            OutlinedButton(
                { if (image.installed) confirm = true else activity.chooseImage() },
                enabled = state is VmState.Off,
            ) { Text(if (image.installed) "Replace image" else "Choose file") }
        }
    }
    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text("Replace the Linux image?") },
            text = { Text("This deletes everything stored in Linux, including your files and installed programs.") },
            confirmButton = {
                TextButton({
                    confirm = false
                    activity.chooseImage()
                }) { Text("Choose new image") }
            },
            dismissButton = { TextButton({ confirm = false }) { Text("Cancel") } },
        )
    }
}

// ---------------------------------------------------------------- settings

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ColumnScope.SettingsTab(activity: MainActivity) {
    val store = activity.glassVm.settings
    val settings by store.current.collectAsState()
    val state by activity.glassVm.vm.state.collectAsState()
    Column(
        Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp),
    ) {
        if (state !is VmState.Off) Text("Graphics, memory and layout apply at the next start.", color = MaterialTheme.colorScheme.primary)
        Column {
            Text("Graphics", fontWeight = FontWeight.Medium)
            GraphicsChoice.entries.forEach { choice ->
                Column(Modifier.fillMaxWidth().clickable { store.update { copy(graphics = choice) } }.padding(vertical = 8.dp)) {
                    Text((if (choice == settings.graphics) "●  " else "○  ") + choice.label)
                    Text(choice.detail, style = MaterialTheme.typography.bodySmall)
                }
            }
            val broken by store.brokenGpuModes.collectAsState()
            if (broken.isNotEmpty()) {
                Text("Automatic skips ${broken.size} GPU modes that failed on this phone.", style = MaterialTheme.typography.bodySmall)
                TextButton(store::forgetBroken) { Text("Try them again at the next start") }
            }
        }
        Column {
            Text("Memory for Linux", fontWeight = FontWeight.Medium)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SettingsStore.MEMORY_CHOICES.forEach { size ->
                    FilterChip(size == settings.memoryMib, { store.update { copy(memoryMib = size) } }, { Text("${size / 1024} GB") })
                }
            }
        }
        Column {
            Text("Keyboard layout", fontWeight = FontWeight.Medium)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                KeyCodes.LAYOUTS.forEach { layout ->
                    FilterChip(layout == settings.layout, { store.update { copy(layout = layout) } }, { Text(layout) })
                }
            }
        }
        val outputs by activity.glassVm.vm.audioDevices.outputs.collectAsState()
        val inputs by activity.glassVm.vm.audioDevices.inputs.collectAsState()
        AudioPicker("Sound output", outputs, settings.audioOutput, withOff = false) { store.update { copy(audioOutput = it) } }
        AudioPicker("Microphone", inputs, settings.audioInput, withOff = true) {
            store.update { copy(audioInput = it) }
            if (it != AudioDevices.OFF) activity.askForMicrophone()
        }
        SharedFolder(activity, settings.sharedFolder)
        Sensitivity("Touchpad speed", settings.touchSensitivity) { store.update { copy(touchSensitivity = it) } }
        Sensitivity("Mouse speed", settings.mouseSensitivity) { store.update { copy(mouseSensitivity = it) } }
        ImageImport(activity)
    }
}

@Composable
private fun AudioPicker(title: String, devices: List<AudioChoice>, chosen: String, withOff: Boolean, choose: (String) -> Unit) {
    Column {
        Text(title, fontWeight = FontWeight.Medium)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(chosen == AudioDevices.AUTOMATIC, { choose(AudioDevices.AUTOMATIC) }, { Text("External display") })
            FilterChip(chosen == AudioDevices.PHONE, { choose(AudioDevices.PHONE) }, { Text("Android's choice") })
            devices.forEach { device -> FilterChip(chosen == device.key, { choose(device.key) }, { Text(device.label) }) }
            if (withOff) FilterChip(chosen == AudioDevices.OFF, { choose(AudioDevices.OFF) }, { Text("Off") })
        }
        val note = when {
            chosen == AudioDevices.AUTOMATIC -> "The external display's when it has one, otherwise Android's choice."
            chosen == AudioDevices.PHONE -> "Whatever Android uses for other apps, such as Bluetooth headphones."
            chosen == AudioDevices.OFF -> "Linux hears nothing."
            devices.none { it.key == chosen } -> "The chosen device is not connected, so the external display's is used."
            else -> null
        }
        note?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    }
}

@Composable
private fun SharedFolder(activity: MainActivity, folder: String?) {
    Column {
        Text("Shared folder", fontWeight = FontWeight.Medium)
        val name = folder?.let { android.net.Uri.decode(it).substringAfterLast(':').substringAfterLast('/').ifEmpty { "phone storage" } }
        Text(
            if (name == null) "Pick a phone folder to see it in Linux at ~/Android." else "\"$name\" is ~/Android in Linux.",
            style = MaterialTheme.typography.bodySmall,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(activity::chooseFolder) { Text(if (folder == null) "Choose folder" else "Change") }
            if (folder != null) TextButton(activity::stopSharing) { Text("Stop sharing") }
        }
    }
}

@Composable
private fun Sensitivity(label: String, value: Float, onChange: (Float) -> Unit) {
    Column {
        Text("$label: ${(value * 100).roundToInt()} %", fontWeight = FontWeight.Medium)
        Slider(value, onChange, valueRange = 0.2f..5f)
    }
}

// ---------------------------------------------------------------- log

@Composable
private fun ColumnScope.LogTab(activity: MainActivity) {
    val lines by activity.glassVm.vm.log.collectAsState()
    val context = LocalContext.current
    OutlinedButton({
        val text = lines.joinToString("\n")
        context.getSystemService(android.content.ClipboardManager::class.java)
            .setPrimaryClip(android.content.ClipData.newPlainText("Glass VM log", text))
    }, Modifier.padding(12.dp)) { Text("Copy log") }
    LazyColumn(Modifier.weight(1f).padding(horizontal = 12.dp), reverseLayout = true) {
        items(lines.asReversed()) { Text(it, fontFamily = FontFamily.Monospace, fontSize = 11.sp) }
    }
}
