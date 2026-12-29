@file:Suppress("DEPRECATION")

package app.syncfile.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.*
import kotlinx.coroutines.*
import java.awt.FileDialog
import java.awt.datatransfer.DataFlavor
import java.awt.dnd.DnDConstants
import java.awt.dnd.DropTarget
import java.awt.dnd.DropTargetAdapter
import java.awt.dnd.DropTargetDropEvent
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date

// ===================== Оформление (как в Android-приложении) =====================
private val Bg = Color(0xFFF4F5F7)
private val Card = Color.White
private val Ink = Color(0xFF111418)
private val Muted = Color(0xFF5B6472)
private val Accent = Color(0xFF0E8C8C)
private val AccentSoft = Color(0xFFE3F4F3)
private val Ok = Color(0xFF127A4B)
private val Danger = Color(0xFFB3261E)
private val Outline = Color(0xFFC9CED6)

fun formatBytes(b: Long): String {
    val units = if (T.isRu) listOf("Б", "КБ", "МБ", "ГБ", "ТБ") else listOf("B", "KB", "MB", "GB", "TB")
    var v = b.toDouble(); var i = 0
    while (v >= 1024 && i < units.size - 1) { v /= 1024; i++ }
    return if (i == 0) "$b ${units[0]}" else String.format("%.1f %s", v, units[i])
}

fun formatSpeed(bps: Long): String {
    val mbit = bps * 8 / 1_000_000.0
    val unit = if (T.isRu) "Мбит/с" else "Mbit/s"
    return if (mbit >= 100) "${mbit.toInt()} $unit" else String.format("%.1f %s", mbit, unit)
}

// ===================== Отправка =====================

sealed class SendPhase {
    object Idle : SendPhase()
    data class Pick(val files: List<File>) : SendPhase()
    data class Sending(val to: String, val index: Int, val total: Int, val name: String, val bytes: Long, val totalBytes: Long, val speed: Long) : SendPhase()
    data class Done(val text: String, val ok: Boolean) : SendPhase()
}

class SendModel(private val scope: CoroutineScope) {
    var phase by mutableStateOf<SendPhase>(SendPhase.Idle)
    val devices = mutableStateListOf<Device>()
    var searching by mutableStateOf(false)
    var askCodeFor by mutableStateOf<Device?>(null)
    var codeError by mutableStateOf<String?>(null)
    var message by mutableStateOf<String?>(null)
    private var searchJob: Job? = null
    private var sendJob: Job? = null
    @Volatile private var cancelled = false

    fun choose(files: List<File>) {
        val all = files.flatMap { f -> if (f.isDirectory) f.walkTopDown().filter { it.isFile }.toList() else listOf(f) }
        if (all.isEmpty()) return
        phase = SendPhase.Pick(all)
        search()
    }

    fun search() {
        searchJob?.cancel()
        devices.clear()
        searching = true
        searchJob = scope.launch {
            Finder.find { d -> scope.launch(Dispatchers.Main) { if (devices.none { it.id == d.id }) devices.add(d) } }
            searching = false
        }
    }

    fun manual(address: String) {
        var a = address.trim()
        if (a.isEmpty()) return
        if (!a.contains(':')) a += ":${Proto.PORT}"
        scope.launch {
            val d = withContext(Dispatchers.IO) { Client.info(a) }
            if (d == null) message = T.unreachable(a) else pick(d)
        }
    }

    fun pick(d: Device) {
        val known = Settings.known()[d.id]
        if (known != null) tryCode(d, known.code) else { codeError = null; askCodeFor = d }
    }

    fun tryCode(d: Device, code: String) {
        scope.launch {
            val err = withContext(Dispatchers.IO) {
                try { Client.check(d.address, code); null }
                catch (e: Client.BadCode) { T.wrongCode }
                catch (e: Client.Locked) { T.locked }
                catch (e: Exception) { T.unreachable(e.message ?: "") }
            }
            if (err == null) {
                askCodeFor = null
                Settings.saveKnown(Settings.Known(d.id, d.name, code, d.address))
                send(d, code)
            } else if (err == T.wrongCode) { codeError = err; askCodeFor = d }
            else { askCodeFor = null; message = err }
        }
    }

    private fun send(d: Device, code: String) {
        val files = (phase as? SendPhase.Pick)?.files ?: return
        searchJob?.cancel(); searching = false
        cancelled = false
        val totalBytes = files.sumOf { it.length() }
        sendJob = scope.launch(Dispatchers.IO) {
            var done = 0L; var ok = 0; var errors = 0
            var tick = System.currentTimeMillis(); var tickBytes = 0L; var speed = 0.0
            for ((i, f) in files.withIndex()) {
                if (cancelled) break
                var sentThis = 0L
                try {
                    Client.upload(d.address, code, f, { n ->
                        done += n; sentThis += n
                        val now = System.currentTimeMillis()
                        if (now - tick >= 500) {
                            val inst = (done - tickBytes) * 1000.0 / (now - tick)
                            speed = if (speed == 0.0) inst else speed * 0.6 + inst * 0.4
                            tick = now; tickBytes = done
                            phase = SendPhase.Sending(d.name, i, files.size, f.name, done, totalBytes, speed.toLong())
                        }
                    }, { cancelled })
                    ok++
                } catch (e: Client.NoSpace) {
                    errors++; done += f.length() - sentThis; message = T.noSpace; break
                } catch (e: Exception) {
                    errors++; done += f.length() - sentThis
                }
                phase = SendPhase.Sending(d.name, i, files.size, f.name, done, totalBytes, speed.toLong())
            }
            phase = if (cancelled) SendPhase.Done(T.stopped, false)
            else SendPhase.Done(T.sentTo(d.name, ok, files.size) + if (errors > 0) T.errors(errors) else "", errors == 0)
        }
    }

    fun stop() { cancelled = true }
    fun reset() { searchJob?.cancel(); searching = false; phase = SendPhase.Idle }
}

// ===================== Окно =====================

fun main() = application {
    var visible by remember { mutableStateOf(true) }
    val scope = rememberCoroutineScope()
    val model = remember { SendModel(scope) }

    // Приём включается сразу при запуске и работает, пока программа открыта (в том числе в трее).
    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            try {
                ReceiveServer().start(30_000, false)
                val ip = localAddresses().firstOrNull()?.first?.hostAddress ?: "?"
                ReceiveState.listening.value = "$ip:${Proto.PORT}"
                Announce.start()
            } catch (e: Exception) {
                ReceiveState.error.value = T.portBusy
            }
        }
    }

    Tray(
        icon = painterResource("syncfile.png"),
        tooltip = T.tray,
        onAction = { visible = true },
        menu = {
            Item(T.open, onClick = { visible = true })
            Item(T.quit, onClick = { Announce.stop(); exitApplication() })
        },
    )

    Window(
        onCloseRequest = { visible = false }, // закрытие окна прячет в трей, приём продолжается
        visible = visible,
        title = T.appTitle,
        icon = painterResource("syncfile.png"),
        state = rememberWindowState(width = 980.dp, height = 660.dp),
    ) {
        LaunchedEffect(Unit) {
            window.dropTarget = DropTarget(window, DnDConstants.ACTION_COPY, object : DropTargetAdapter() {
                override fun drop(e: DropTargetDropEvent) {
                    e.acceptDrop(DnDConstants.ACTION_COPY)
                    @Suppress("UNCHECKED_CAST")
                    val list = runCatching { e.transferable.getTransferData(DataFlavor.javaFileListFlavor) as List<File> }.getOrNull()
                    e.dropComplete(list != null)
                    if (list != null) scope.launch(Dispatchers.Main) { model.choose(list) }
                }
            }, true)
        }
        MaterialTheme(colorScheme = lightColorScheme(primary = Accent, background = Bg, surface = Card)) {
            Surface(color = Bg, modifier = Modifier.fillMaxSize()) {
              Column(Modifier.fillMaxSize()) {
                LanguageBar()
                Row(Modifier.fillMaxSize().padding(start = 24.dp, end = 24.dp, bottom = 24.dp), horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                    ReceivePane(Modifier.weight(1f))
                    SendPane(model, Modifier.weight(1f)) {
                        val d = FileDialog(window, T.chooseFiles, FileDialog.LOAD).apply { isMultipleMode = true; isVisible = true }
                        model.choose(d.files.toList())
                    }
                }
              }
            }
            model.askCodeFor?.let { dev -> CodeDialog(dev, model) }
            model.message?.let { msg ->
                AlertDialog(
                    onDismissRequest = { model.message = null },
                    confirmButton = { TextButton(onClick = { model.message = null }) { Text(T.ok) } },
                    text = { Text(msg) },
                )
            }
        }
    }
}

/** Выбор языка в правом верхнем углу окна. */
@Composable
private fun LanguageBar() {
    var open by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp), horizontalArrangement = Arrangement.End) {
        Box {
            TextButton(onClick = { open = true }) { Text("${T.language}: ${T.langLabel(T.lang)}", color = Muted) }
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                listOf("", "ru", "en").forEach { tag ->
                    DropdownMenuItem(text = { Text(T.langLabel(tag)) }, onClick = { open = false; T.setLanguage(tag) })
                }
            }
        }
    }
}

@Composable
private fun CardBox(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) =
    Column(modifier.background(Card, RoundedCornerShape(20.dp)).padding(22.dp), content = content)

@Composable
private fun ReceivePane(modifier: Modifier) {
    val listening by ReceiveState.listening.collectAsState()
    val transfer by ReceiveState.transfer.collectAsState()
    val recent by ReceiveState.recent.collectAsState()
    val error by ReceiveState.error.collectAsState()
    var code by remember { mutableStateOf(Settings.code) }
    Column(modifier.fillMaxHeight().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Text(T.receiving, fontSize = 22.sp, fontWeight = FontWeight.Bold, color = Ink)
        CardBox(Modifier.fillMaxWidth()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(12.dp).background(if (listening != null) Ok else Outline, CircleShape))
                Spacer(Modifier.width(10.dp))
                Text(
                    when { error != null -> error!!; transfer != null -> T.busy; listening != null -> T.ready; else -> T.off },
                    fontSize = 18.sp, fontWeight = FontWeight.Bold, color = if (error != null) Danger else Ink,
                )
            }
            transfer?.let { t ->
                Spacer(Modifier.height(12.dp))
                LinearProgressIndicator(progress = { if (t.total > 0) t.bytes.toFloat() / t.total else 0f }, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(8.dp))
                Text(t.name, color = Ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text("${formatBytes(t.bytes)} / ${formatBytes(t.total)} · ${if (t.speed > 0) formatSpeed(t.speed) else "—"} · ${T.from(t.device)}", color = Muted, fontSize = 13.sp)
            }
        }
        CardBox(Modifier.fillMaxWidth()) {
            Text(T.codeLabel, color = Muted, modifier = Modifier.align(Alignment.CenterHorizontally))
            Text(code.chunked(3).joinToString(" "), fontSize = 40.sp, fontWeight = FontWeight.Bold, color = Ink,
                letterSpacing = 4.sp, modifier = Modifier.align(Alignment.CenterHorizontally))
            Text("${Proto.deviceName} · ${listening ?: "—"}", color = Muted, fontSize = 13.sp, modifier = Modifier.align(Alignment.CenterHorizontally))
            Spacer(Modifier.height(8.dp))
            Text(T.codeHint, color = Muted, fontSize = 13.sp, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
            Spacer(Modifier.height(6.dp))
            Text(T.firewall, color = Muted, fontSize = 12.sp, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
            Spacer(Modifier.height(10.dp))
            Row(Modifier.align(Alignment.CenterHorizontally), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedButton(onClick = { code = Settings.newCode() }) { Text(T.newCode) }
                OutlinedButton(onClick = { runCatching { java.awt.Desktop.getDesktop().open(Settings.saveDir) } }) { Text(T.openFolder) }
            }
        }
        Text("${T.savedTo} ${Settings.saveDir.absolutePath}", color = Muted, fontSize = 12.sp)
        Text(T.recent, color = Muted, fontWeight = FontWeight.Bold, fontSize = 13.sp)
        if (recent.isEmpty()) Text(T.nothingYet, color = Muted, fontSize = 13.sp)
        val fmt = remember { SimpleDateFormat("HH:mm") }
        recent.forEach { r ->
            Column(Modifier.fillMaxWidth().clickable { runCatching { java.awt.Desktop.getDesktop().open(Settings.saveDir) } }.padding(vertical = 4.dp)) {
                Text(r.name, color = Ink, maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Medium)
                Text("${fmt.format(Date(r.time))} · ${formatBytes(r.size)} · ${T.from(r.device)}", color = Muted, fontSize = 12.sp)
            }
        }
    }
}

@Composable
private fun SendPane(model: SendModel, modifier: Modifier, pickFiles: () -> Unit) {
    var manual by remember { mutableStateOf(false) }
    Column(modifier.fillMaxHeight().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Text(T.send, fontSize = 22.sp, fontWeight = FontWeight.Bold, color = Ink)
        when (val p = model.phase) {
            SendPhase.Idle -> {
                Box(
                    Modifier.fillMaxWidth().height(220.dp)
                        .background(AccentSoft, RoundedCornerShape(20.dp))
                        .border(2.dp, Accent.copy(alpha = 0.5f), RoundedCornerShape(20.dp))
                        .clickable { pickFiles() },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(T.dropHere, color = Accent, fontSize = 16.sp, fontWeight = FontWeight.Medium, textAlign = TextAlign.Center, modifier = Modifier.padding(24.dp))
                }
            }
            is SendPhase.Pick -> {
                CardBox(Modifier.fillMaxWidth()) {
                    Text("${p.files.size} ${T.files} · ${formatBytes(p.files.sumOf { it.length() })}", fontWeight = FontWeight.Bold, color = Ink, fontSize = 17.sp)
                    Text(p.files.joinToString(", ") { it.name }, color = Muted, fontSize = 13.sp, maxLines = 3, overflow = TextOverflow.Ellipsis)
                }
                Text(if (model.searching && model.devices.isEmpty()) T.searching else if (model.devices.isEmpty()) T.noneFound else T.chooseDevice, color = Muted)
                if (model.searching) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (model.devices.isNotEmpty()) CardBox(Modifier.fillMaxWidth()) {
                    val known = Settings.known()
                    model.devices.forEach { d ->
                        Row(Modifier.fillMaxWidth().clickable { model.pick(d) }.padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(d.name, fontWeight = FontWeight.Bold, color = Ink)
                                Text(d.address.substringBefore(':') + if (known.containsKey(d.id)) " · ${T.paired}" else "", color = Muted, fontSize = 13.sp)
                            }
                            Text("›", fontSize = 22.sp, color = Muted)
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedButton(onClick = { model.search() }) { Text(T.searchAgain) }
                    TextButton(onClick = { manual = true }) { Text(T.manual) }
                    TextButton(onClick = { model.reset() }) { Text(T.cancel) }
                }
            }
            is SendPhase.Sending -> CardBox(Modifier.fillMaxWidth()) {
                Text(T.sendingTo(p.to), fontWeight = FontWeight.Bold, color = Ink, fontSize = 17.sp)
                Spacer(Modifier.height(12.dp))
                LinearProgressIndicator(progress = { if (p.totalBytes > 0) p.bytes.toFloat() / p.totalBytes else 0f }, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(8.dp))
                Text("${p.index + 1}/${p.total} · ${p.name}", color = Ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text("${formatBytes(p.bytes)} / ${formatBytes(p.totalBytes)}" + if (p.speed > 0) " · ${formatSpeed(p.speed)}" else "", color = Muted, fontSize = 13.sp)
                Spacer(Modifier.height(12.dp))
                OutlinedButton(onClick = { model.stop() }) { Text(T.stop) }
            }
            is SendPhase.Done -> CardBox(Modifier.fillMaxWidth()) {
                Text(p.text, fontWeight = FontWeight.Bold, color = if (p.ok) Ok else Ink, fontSize = 17.sp)
                Spacer(Modifier.height(12.dp))
                Button(onClick = { model.reset() }) { Text(T.close) }
            }
        }
    }
    if (manual) {
        var text by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { manual = false },
            title = { Text(T.manual) },
            text = { OutlinedTextField(text, { text = it }, placeholder = { Text(T.manualHint) }, singleLine = true) },
            confirmButton = { TextButton(onClick = { manual = false; model.manual(text) }) { Text(T.ok) } },
            dismissButton = { TextButton(onClick = { manual = false }) { Text(T.cancel) } },
        )
    }
}

@Composable
private fun CodeDialog(d: Device, model: SendModel) {
    var code by remember(d.id) { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = { model.askCodeFor = null },
        title = { Text(T.enterCode) },
        text = {
            Column {
                Text(model.codeError ?: T.enterCodeHint, color = if (model.codeError != null) Danger else Muted)
                Spacer(Modifier.height(10.dp))
                OutlinedTextField(code, { v -> code = v.filter { it.isDigit() }.take(6) }, singleLine = true,
                    placeholder = { Text("123456") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
            }
        },
        confirmButton = { TextButton(onClick = { if (code.isNotEmpty()) model.tryCode(d, code) }) { Text(T.ok) } },
        dismissButton = { TextButton(onClick = { model.askCodeFor = null }) { Text(T.cancel) } },
    )
}
