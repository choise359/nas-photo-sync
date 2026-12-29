@file:Suppress("DEPRECATION")

package app.syncfile.desktop

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.draganddrop.dragAndDropTarget
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draganddrop.DragAndDropEvent
import androidx.compose.ui.draganddrop.DragAndDropTarget
import androidx.compose.ui.draganddrop.awtTransferable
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
    val units = T.units()
    var v = b.toDouble(); var i = 0
    while (v >= 1024 && i < units.size - 1) { v /= 1024; i++ }
    return if (i == 0) "$b ${units[0]}" else String.format("%.1f %s", v, units[i])
}

fun formatSpeed(bps: Long): String {
    val mbit = bps * 8 / 1_000_000.0
    val unit = T.mbit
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
        // Во время отправки новые файлы не принимаем, чтобы не сбить её
        if (all.isEmpty() || phase is SendPhase.Sending) return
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
        if (known != null) tryCode(d, known.code, saved = true) else { codeError = null; askCodeFor = d }
    }

    /** [saved] — пробуем сохранённый код; не подошёл — значит, код на устройстве сменили. */
    fun tryCode(d: Device, code: String, saved: Boolean = false) {
        scope.launch {
            val err = withContext(Dispatchers.IO) {
                try { Client.check(d.address, code); null }
                catch (e: Client.BadCode) { if (saved) { Settings.forget(d.id); T.codeChanged } else T.wrongCode }
                catch (e: Client.Locked) { T.locked }
                catch (e: Exception) { T.unreachable(e.message ?: "") }
            }
            if (err == null) {
                askCodeFor = null
                Settings.saveKnown(Settings.Known(d.id, d.name, code, d.address))
                send(d, code)
            } else if (err == T.wrongCode || err == T.codeChanged) { codeError = err; askCodeFor = d }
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
                } catch (e: Client.BadCode) {
                    // Код на устройстве сменили посреди отправки: спрашиваем новый и шлём оставшиеся файлы
                    Settings.forget(d.id)
                    phase = SendPhase.Pick(files.drop(i))
                    codeError = T.codeChanged
                    askCodeFor = d
                    return@launch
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

// ===================== Обновление =====================

sealed class UpdatePhase {
    object Idle : UpdatePhase()
    object Checking : UpdatePhase()
    object Latest : UpdatePhase()
    data class Available(val u: Updater.Update) : UpdatePhase()
    data class Downloading(val percent: Int) : UpdatePhase()
    object Installing : UpdatePhase()
    data class Failed(val message: String, val u: Updater.Update?) : UpdatePhase()
}

class UpdateModel(private val scope: CoroutineScope, private val onQuit: () -> Unit) {
    var phase by mutableStateOf<UpdatePhase>(UpdatePhase.Idle)

    /** [quiet] — проверка при запуске: об ошибке сети и последней версии молчим. */
    fun check(quiet: Boolean) {
        if (phase is UpdatePhase.Checking || phase is UpdatePhase.Downloading || phase is UpdatePhase.Installing) return
        phase = UpdatePhase.Checking
        scope.launch {
            val res = withContext(Dispatchers.IO) { runCatching { Updater.check() } }
            phase = res.fold(
                { u -> if (u != null) UpdatePhase.Available(u) else if (quiet) UpdatePhase.Idle else UpdatePhase.Latest },
                { e -> if (quiet) UpdatePhase.Idle else UpdatePhase.Failed(e.message ?: e.javaClass.simpleName, null) },
            )
        }
    }

    fun install(u: Updater.Update) {
        if (phase is UpdatePhase.Downloading || phase is UpdatePhase.Installing) return
        phase = UpdatePhase.Downloading(0)
        scope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching {
                    val f = Updater.download(u) { p -> scope.launch { if (phase is UpdatePhase.Downloading) phase = UpdatePhase.Downloading(p) } }
                    Updater.install(f)
                }
            }
            res.onSuccess { phase = UpdatePhase.Installing; delay(800); onQuit() }
                .onFailure { e -> phase = UpdatePhase.Failed(e.message ?: e.javaClass.simpleName, u) }
        }
    }
}

// ===================== Окно =====================

fun main(args: Array<String>) {
    // Просьба показать окно от второго запуска программы
    val showRequests = kotlinx.coroutines.flow.MutableStateFlow(0)
    if (!SingleInstance.acquire { showRequests.value++ }) return
    T.applyLocale()
    val startInTray = Autostart.TRAY_ARG in args
    application { App(startInTray, showRequests) }
}

@OptIn(ExperimentalComposeUiApi::class, ExperimentalFoundationApi::class)
@Composable
private fun ApplicationScope.App(startInTray: Boolean, showRequests: kotlinx.coroutines.flow.StateFlow<Int>) {
    var visible by remember { mutableStateOf(!startInTray) }
    val scope = rememberCoroutineScope()
    val model = remember { SendModel(scope) }
    val quit: () -> Unit = { visible = false; scope.launch { withContext(Dispatchers.IO) { withTimeoutOrNull(3000) { runInterruptible { Receiver.shutdown() } } }; exitApplication() } }
    val updates = remember { UpdateModel(scope, quit) }
    val tray = rememberTrayState()
    val listening by ReceiveState.listening.collectAsState()
    var toFront by remember { mutableStateOf(0) }
    val show = { visible = true; toFront++ }
    val toggle: (Boolean) -> Unit = { on -> scope.launch(Dispatchers.IO) { if (on) Receiver.start() else Receiver.stop() } }

    // Приём включается при запуске, если его не выключили в прошлый раз.
    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            if (Settings.receiveEnabled) Receiver.start()
            else Settings.alertFrom.takeIf { it.isNotEmpty() }?.let { ReceiveState.alert.value = it }
        }
        updates.check(quiet = true)
        while (true) { delay(6 * 60 * 60 * 1000L); if (updates.phase == UpdatePhase.Idle || updates.phase == UpdatePhase.Latest) updates.check(quiet = true) }
    }
    LaunchedEffect(Unit) { showRequests.collect { if (it > 0) show() } }

    // Три неверных кода: уведомление Windows, даже если окно спрятано
    LaunchedEffect(Unit) {
        for (ip in ReceiveState.alertEvents) {
            tray.sendNotification(Notification(T.alertTitle, T.alertText(ip), Notification.Type.Warning))
        }
    }

    Tray(
        state = tray,
        icon = painterResource("syncfile.png"),
        tooltip = if (listening != null) T.tray else "SyncFile — ${T.off}",
        onAction = { show() },
        menu = {
            Item(T.open, onClick = { show() })
            Item(if (listening != null) T.turnOff else T.turnOn, onClick = { toggle(listening == null) })
            Separator()
            Item(T.quit, onClick = quit)
        },
    )

    Window(
        onCloseRequest = { visible = false }, // закрытие окна прячет в трей, приём продолжается
        visible = visible,
        title = T.appTitle,
        icon = painterResource("syncfile.png"),
        state = rememberWindowState(width = 1000.dp, height = 720.dp),
    ) {
        LaunchedEffect(Unit) { window.minimumSize = java.awt.Dimension(860, 600) }
        LaunchedEffect(toFront) {
            if (toFront > 0) { if (window.isMinimized) window.isMinimized = false; window.toFront(); window.requestFocus() }
        }
        var dragging by remember { mutableStateOf(false) }
        // Файлы из Проводника принимает сам слой интерфейса, поэтому бросать можно в любое место окна.
        val dropTarget = remember {
            object : DragAndDropTarget {
                override fun onEntered(event: DragAndDropEvent) { dragging = true }
                override fun onExited(event: DragAndDropEvent) { dragging = false }
                override fun onEnded(event: DragAndDropEvent) { dragging = false }
                override fun onDrop(event: DragAndDropEvent): Boolean {
                    dragging = false
                    val list = runCatching { filesOf(event.awtTransferable) }.getOrDefault(emptyList())
                    if (list.isEmpty()) return false
                    scope.launch { model.choose(list) }
                    return true
                }
            }
        }
        MaterialTheme(colorScheme = lightColorScheme(primary = Accent, background = Bg, surface = Card)) {
            Surface(color = Bg, modifier = Modifier.fillMaxSize().dragAndDropTarget({ true }, dropTarget)) {
                Column(Modifier.fillMaxSize().padding(start = 24.dp, top = 24.dp, end = 24.dp, bottom = 10.dp)) {
                    Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                        ReceivePane(Modifier.weight(1f), toggle)
                        SendPane(model, Modifier.weight(1f), dragging) {
                            val d = FileDialog(window, T.chooseFiles, FileDialog.LOAD).apply { isMultipleMode = true; isVisible = true }
                            model.choose(d.files.toList())
                        }
                    }
                    Footer(updates) { model.message = it }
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

/** Список файлов из того, что перетащили в окно. */
fun filesOf(t: java.awt.datatransfer.Transferable): List<File> =
    if (!t.isDataFlavorSupported(DataFlavor.javaFileListFlavor)) emptyList()
    else (t.getTransferData(DataFlavor.javaFileListFlavor) as List<*>).filterIsInstance<File>()

/** Низ окна: версия и обновление, автозагрузка, язык. */
@Composable
private fun Footer(updates: UpdateModel, onError: (String) -> Unit) {
    val scope = rememberCoroutineScope()
    Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(T.version(appVersion), color = Muted, fontSize = 13.sp)
        Spacer(Modifier.width(4.dp))
        when (val p = updates.phase) {
            UpdatePhase.Idle -> TextButton(onClick = { updates.check(quiet = false) }) { Text(T.checkUpdates, fontSize = 13.sp) }
            UpdatePhase.Checking -> Text("  ${T.checking}", color = Muted, fontSize = 13.sp)
            UpdatePhase.Latest -> TextButton(onClick = { updates.check(quiet = false) }) { Text(T.upToDate, fontSize = 13.sp, color = Ok) }
            is UpdatePhase.Available -> Button(onClick = { updates.install(p.u) }, Modifier.padding(start = 8.dp)) { Text(T.updateTo(p.u.version), fontSize = 13.sp) }
            is UpdatePhase.Downloading -> Text("  ${T.downloading(p.percent)}", color = Accent, fontSize = 13.sp)
            UpdatePhase.Installing -> Text("  ${T.installing}", color = Accent, fontSize = 13.sp)
            is UpdatePhase.Failed -> TextButton(onClick = { p.u?.let { updates.install(it) } ?: updates.check(quiet = false) }) {
                Text(T.updateFailed(p.message), fontSize = 13.sp, color = Danger, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 260.dp))
            }
        }
        Spacer(Modifier.weight(1f))
        // Автозагрузка имеет смысл только у установленной программы
        val exe = appExe
        if (isWindows && exe != null) {
            var on by remember { mutableStateOf(false) }
            LaunchedEffect(Unit) { on = withContext(Dispatchers.IO) { Autostart.isOn() } }
            Text(T.autostart, color = Ink, fontSize = 13.sp)
            Spacer(Modifier.width(8.dp))
            Switch(checked = on, onCheckedChange = { v ->
                on = v
                scope.launch {
                    val ok = withContext(Dispatchers.IO) { Autostart.set(v, exe) }
                    if (!ok) { on = !v; onError(T.autostartFailed) }
                }
            })
            Spacer(Modifier.width(14.dp))
        }
        Box {
            var open by remember { mutableStateOf(false) }
            TextButton(onClick = { open = true }) {
                Text((T.languages.firstOrNull { it.first == T.choice }?.second ?: T.langSystem) + " ▾", fontSize = 13.sp)
            }
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                (listOf("" to T.langSystem) + T.languages).forEach { (code, name) ->
                    DropdownMenuItem(
                        text = { Text(name, fontWeight = if (code == T.choice) FontWeight.Bold else FontWeight.Normal) },
                        onClick = { open = false; T.choose(code) },
                    )
                }
            }
        }
    }
}

@Composable
private fun CardBox(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) =
    Column(modifier.background(Card, RoundedCornerShape(20.dp)).padding(22.dp), content = content)

@Composable
private fun ReceivePane(modifier: Modifier, toggle: (Boolean) -> Unit) {
    val listening by ReceiveState.listening.collectAsState()
    val transfer by ReceiveState.transfer.collectAsState()
    val recent by ReceiveState.recent.collectAsState()
    val portBusy by ReceiveState.portBusy.collectAsState()
    val alert by ReceiveState.alert.collectAsState()
    val code by Settings.codeFlow.collectAsState()
    Column(modifier.fillMaxHeight().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Text(T.receiving, fontSize = 22.sp, fontWeight = FontWeight.Bold, color = Ink)
        CardBox(Modifier.fillMaxWidth()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(12.dp).background(if (listening != null) Ok else Outline, CircleShape))
                Spacer(Modifier.width(10.dp))
                Text(
                    when { portBusy -> T.portBusy; transfer != null -> T.busy; listening != null -> T.ready; else -> T.off },
                    fontSize = 18.sp, fontWeight = FontWeight.Bold, color = if (portBusy) Danger else Ink,
                    modifier = Modifier.weight(1f),
                )
                Switch(checked = listening != null, onCheckedChange = toggle)
            }
            if (listening == null) {
                Spacer(Modifier.height(6.dp))
                Text(alert?.let { T.alertText(it) } ?: T.offHint, color = if (alert != null) Danger else Muted, fontSize = 13.sp)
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
            Text(Codes.pretty(code), fontSize = 40.sp, fontWeight = FontWeight.Bold, color = if (listening != null) Ink else Outline,
                letterSpacing = 4.sp, modifier = Modifier.align(Alignment.CenterHorizontally))
            Text("${Proto.deviceName} · ${listening ?: "—"}", color = Muted, fontSize = 13.sp, modifier = Modifier.align(Alignment.CenterHorizontally))
            Spacer(Modifier.height(8.dp))
            Text(T.codeHint, color = Muted, fontSize = 13.sp, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
            Spacer(Modifier.height(6.dp))
            Text(T.firewall, color = Muted, fontSize = 12.sp, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
            Spacer(Modifier.height(10.dp))
            Row(Modifier.align(Alignment.CenterHorizontally), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedButton(onClick = { Settings.newCode() }) { Text(T.newCode) }
                OutlinedButton(onClick = { runCatching { java.awt.Desktop.getDesktop().open(Settings.saveDir) } }) { Text(T.openFolder) }
            }
        }
        Text("${T.savedTo} ${Settings.saveDir.absolutePath}", color = Muted, fontSize = 12.sp)
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(T.recent, color = Muted, fontWeight = FontWeight.Bold, fontSize = 13.sp, modifier = Modifier.weight(1f))
            TextButton(onClick = { runCatching { java.awt.Desktop.getDesktop().open(Settings.saveDir) } }) { Text(T.goToFiles, color = Accent) }
        }
        if (recent.isEmpty()) Text(T.nothingYet, color = Muted, fontSize = 13.sp)
        val fmt = remember { SimpleDateFormat("HH:mm") }
        recent.forEach { r ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(r.name, color = Ink, maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Medium)
                    Text("${fmt.format(Date(r.time))} · ${formatBytes(r.size)} · ${T.from(r.device)}", color = Muted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                TextButton(onClick = { showInExplorer(r.file) }) { Text(T.showFile, fontSize = 13.sp) }
            }
        }
    }
}

@Composable
private fun SendPane(model: SendModel, modifier: Modifier, dragging: Boolean, pickFiles: () -> Unit) {
    var showPaired by remember { mutableStateOf(false) }
    if (showPaired) PairedDialog { showPaired = false }
    var manual by remember { mutableStateOf(false) }
    Column(modifier.fillMaxHeight().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Text(T.send, fontSize = 22.sp, fontWeight = FontWeight.Bold, color = Ink)
        when (val p = model.phase) {
            SendPhase.Idle -> {
                Box(
                    Modifier.fillMaxWidth().height(220.dp)
                        .background(AccentSoft, RoundedCornerShape(20.dp))
                        .border(if (dragging) 4.dp else 2.dp, Accent.copy(alpha = if (dragging) 1f else 0.5f), RoundedCornerShape(20.dp))
                        .clickable { pickFiles() },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(if (dragging) T.dropNow else T.dropHere, color = Accent, fontSize = 16.sp, fontWeight = FontWeight.Medium, textAlign = TextAlign.Center, modifier = Modifier.padding(24.dp))
                }
                TextButton(onClick = { showPaired = true }) { Text(T.pairedTitle, color = Accent) }
            }
            is SendPhase.Pick -> {
                CardBox(Modifier.fillMaxWidth()) {
                    Text("${T.filesCount(p.files.size)} · ${formatBytes(p.files.sumOf { it.length() })}", fontWeight = FontWeight.Bold, color = Ink, fontSize = 17.sp)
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

/** Устройства с сохранённым кодом; любой можно забыть. */
@Composable
private fun PairedDialog(onClose: () -> Unit) {
    var list by remember { mutableStateOf(Settings.known().values.sortedBy { it.name.lowercase() }) }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(T.pairedTitle) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                if (list.isEmpty()) Text(T.pairedEmpty, color = Muted)
                else Text(T.pairedHint, color = Muted, fontSize = 13.sp)
                list.forEach { k ->
                    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(k.name, color = Ink, fontWeight = FontWeight.Bold)
                            Text(k.address.substringBefore(':'), color = Muted, fontSize = 12.sp)
                        }
                        TextButton(onClick = {
                            Settings.forget(k.id)
                            list = Settings.known().values.sortedBy { it.name.lowercase() }
                        }) { Text(T.forget, color = Danger) }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text(T.close) } },
    )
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
                OutlinedTextField(code, { v -> code = Codes.typed(v) }, singleLine = true,
                    placeholder = { Text("k7m3xd") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii))
            }
        },
        confirmButton = { TextButton(onClick = { if (code.isNotEmpty()) model.tryCode(d, code) }) { Text(T.ok) } },
        dismissButton = { TextButton(onClick = { model.askCodeFor = null }) { Text(T.cancel) } },
    )
}
