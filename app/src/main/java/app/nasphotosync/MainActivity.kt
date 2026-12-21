package app.nasphotosync

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.work.WorkInfo
import androidx.work.WorkManager
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private val vm: MainViewModel by viewModels()
    private val dateFmt = SimpleDateFormat("dd.MM.yyyy", Locale.getDefault())

    private lateinit var chipSource: TextView
    private lateinit var btnSettings: ImageButton
    private lateinit var btnFiles: ImageButton
    private lateinit var sourceCopyCard: View
    private lateinit var tvSourceCopyTitle: TextView
    private lateinit var tvSourceCopy: TextView
    private lateinit var sourceCopyProgress: android.widget.ProgressBar
    private lateinit var btnSourceCopy: Button
    private lateinit var btnSourceOpenFolder: Button
    private lateinit var sessionCard: View
    private lateinit var tvSessionTitle: TextView
    private lateinit var tvSessionTo: TextView
    private lateinit var tvSessionSent: TextView
    private lateinit var tvSessionNow: TextView
    /** Раз в 2 с перерисовываем сессию, чтобы «активная» сменилась на «последнюю». */
    private val ticker = android.os.Handler(android.os.Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() {
            if (mode == Prefs.MODE_SOURCE) renderSession()
            ticker.postDelayed(this, 2000)
        }
    }
    /** Итог последнего копирования файлов в режиме источника (показываем, пока не закроют). */
    private var sourceCopyResult: String? = null

    // Получатель
    private lateinit var receiverRoot: View
    private lateinit var segment: View
    private lateinit var segNas: TextView
    private lateinit var segPhone: TextView
    private lateinit var segFiles: TextView
    private lateinit var tvStatus: TextView
    private lateinit var summaryCard: View
    private lateinit var tvCardLabel: TextView
    private lateinit var bigRow: View
    private lateinit var tvBig: TextView
    private lateinit var tvBigSub: TextView
    private lateinit var tvCardText: TextView
    private lateinit var rows: LinearLayout
    private lateinit var tvFree: TextView
    private lateinit var copyBlock: View
    private lateinit var ring: RingView
    private lateinit var tvPercent: TextView
    private lateinit var tvBytes: TextView
    private lateinit var tvCopying: TextView
    private lateinit var tvFile: TextView
    private lateinit var tvSpeed: TextView
    private lateinit var tvEta: TextView
    private lateinit var tvCopyHint: TextView
    private lateinit var btnPrimary: Button
    private lateinit var btnStop: Button
    private lateinit var btnRecheck: Button
    private lateinit var btnFreeSpace: TextView

    // Источник
    private lateinit var sourceRoot: View
    private lateinit var btnServe: View
    private lateinit var tvServeButton: TextView
    private lateinit var tvServeTitle: TextView
    private lateinit var tvServeSub: TextView
    private lateinit var tvPassword: TextView
    private lateinit var tvAddress: TextView
    private lateinit var tvFolders: TextView

    private var pendingUpdate: Updater.Update? = null
    private var mode = Prefs.MODE_RECEIVER
    private var source = Prefs.SRC_NAS
    private var copyRunning = false
    private var lastWork: WorkInfo? = null
    private var cameFromSettings = false

    private val notifPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    private val mediaPermission =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            if (MediaLibrary.hasReadAccess(this)) startServing()
            else toast("Без доступа к фото раздавать нечего. Разреши доступ ко всем фото в настройках Android.")
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        bind()

        btnSettings.setOnClickListener { openSettings() }
        btnFiles.setOnClickListener { startActivity(Intent(this, BrowseActivity::class.java)) }
        btnSourceCopy.setOnClickListener {
            if (copyRunning) CopyWorker.stop(this) else { sourceCopyResult = null; renderSource() }
        }
        segNas.setOnClickListener { selectSource(Prefs.SRC_NAS) }
        segPhone.setOnClickListener { selectSource(Prefs.SRC_PHONE) }
        segFiles.setOnClickListener { selectSource(Prefs.SRC_FILES) }
        btnPrimary.setOnClickListener { onPrimary() }
        btnRecheck.setOnClickListener {
            if (source == Prefs.SRC_FILES) openFilesFolder(this) else vm.scan(source)
        }
        btnSourceOpenFolder.setOnClickListener { openFilesFolder(this) }
        btnStop.setOnClickListener { CopyWorker.stop(this) }
        btnFreeSpace.setOnClickListener { openGooglePhotos() }
        findViewById<TextView>(R.id.tvUpdate).setOnClickListener {
            pendingUpdate?.let { Updater.runUpdate(this, lifecycleScope, it) }
        }
        btnServe.setOnClickListener { toggleServing() }
        findViewById<View>(R.id.rowFolders).setOnClickListener { openSettings() }

        vm.state.observe(this) { render() }
        SourceService.serving.observe(this) { renderSource() }
        SessionTracker.session.observe(this) { if (mode == Prefs.MODE_SOURCE) renderSession() }
        WorkManager.getInstance(this)
            .getWorkInfosForUniqueWorkLiveData(CopyWorker.UNIQUE)
            .observe(this) { infos -> onWorkInfo(infos.lastOrNull()) }
    }

    override fun onResume() {
        super.onResume()
        val newMode = Prefs.mode(this)
        val newSource = Prefs.receiverSource(this)
        // Вернулись из настроек: адреса и пароли могли поменяться, старая сводка уже не верна.
        if (cameFromSettings || newSource != source) {
            if (vm.state.value !is ScreenState.Copied) vm.reset()
        }
        cameFromSettings = false
        checkForUpdate()
        ticker.removeCallbacks(tick)
        ticker.post(tick)
        mode = newMode
        source = newSource
        applyMode()
    }

    private fun bind() {
        chipSource = findViewById(R.id.chipSource)
        btnSettings = findViewById(R.id.btnSettings)
        btnFiles = findViewById(R.id.btnFiles)
        sourceCopyCard = findViewById(R.id.sourceCopyCard)
        tvSourceCopyTitle = findViewById(R.id.tvSourceCopyTitle)
        tvSourceCopy = findViewById(R.id.tvSourceCopy)
        sourceCopyProgress = findViewById(R.id.sourceCopyProgress)
        btnSourceCopy = findViewById(R.id.btnSourceCopy)
        btnSourceOpenFolder = findViewById(R.id.btnSourceOpenFolder)
        sessionCard = findViewById(R.id.sessionCard)
        tvSessionTitle = findViewById(R.id.tvSessionTitle)
        tvSessionTo = findViewById(R.id.tvSessionTo)
        tvSessionSent = findViewById(R.id.tvSessionSent)
        tvSessionNow = findViewById(R.id.tvSessionNow)
        receiverRoot = findViewById(R.id.receiverRoot)
        segment = findViewById(R.id.segment)
        segNas = findViewById(R.id.segNas)
        segPhone = findViewById(R.id.segPhone)
        segFiles = findViewById(R.id.segFiles)
        tvStatus = findViewById(R.id.tvStatus)
        summaryCard = findViewById(R.id.summaryCard)
        tvCardLabel = findViewById(R.id.tvCardLabel)
        bigRow = findViewById(R.id.bigRow)
        tvBig = findViewById(R.id.tvBig)
        tvBigSub = findViewById(R.id.tvBigSub)
        tvCardText = findViewById(R.id.tvCardText)
        rows = findViewById(R.id.rows)
        tvFree = findViewById(R.id.tvFree)
        copyBlock = findViewById(R.id.copyBlock)
        ring = findViewById(R.id.ring)
        tvPercent = findViewById(R.id.tvPercent)
        tvBytes = findViewById(R.id.tvBytes)
        tvCopying = findViewById(R.id.tvCopying)
        tvFile = findViewById(R.id.tvFile)
        tvSpeed = findViewById(R.id.tvSpeed)
        tvEta = findViewById(R.id.tvEta)
        tvCopyHint = findViewById(R.id.tvCopyHint)
        btnPrimary = findViewById(R.id.btnPrimary)
        btnStop = findViewById(R.id.btnStop)
        btnRecheck = findViewById(R.id.btnRecheck)
        btnFreeSpace = findViewById(R.id.btnFreeSpace)
        sourceRoot = findViewById(R.id.sourceRoot)
        btnServe = findViewById(R.id.btnServe)
        tvServeButton = findViewById(R.id.tvServeButton)
        tvServeTitle = findViewById(R.id.tvServeTitle)
        tvServeSub = findViewById(R.id.tvServeSub)
        tvPassword = findViewById(R.id.tvPassword)
        tvAddress = findViewById(R.id.tvAddress)
        tvFolders = findViewById(R.id.tvFolders)
    }

    private fun applyMode() {
        val isSource = mode == Prefs.MODE_SOURCE
        btnFiles.visibility = if (isSource) View.VISIBLE else View.GONE
        receiverRoot.visibility = if (isSource) View.GONE else View.VISIBLE
        sourceRoot.visibility = if (isSource) View.VISIBLE else View.GONE
        if (isSource) renderSource() else render()
    }

    private fun openSettings() {
        cameFromSettings = true
        startActivity(Intent(this, SettingsActivity::class.java))
    }

    // ===================== Получатель =====================

    private fun selectSource(s: String) {
        if (s == source || copyRunning) return
        source = s
        Prefs.setReceiverSource(this, s)
        vm.reset()
    }

    private fun onPrimary() {
        if (source == Prefs.SRC_FILES) {
            startActivity(Intent(this, BrowseActivity::class.java))
            return
        }
        val st = vm.state.value
        if (st is ScreenState.Found && st.result.newFiles.isNotEmpty()) {
            askNotificationPermission()
            CopyWorker.start(this, st.kind)
        } else {
            vm.scan(source)
        }
    }

    private fun onWorkInfo(info: WorkInfo?) {
        lastWork = info
        val running = info != null && !info.state.isFinished
        if (running) {
            vm.sawCopyRunning = true
        } else if (info != null && vm.sawCopyRunning && mode == Prefs.MODE_SOURCE) {
            vm.sawCopyRunning = false
            sourceCopyResult = if (info.state == WorkInfo.State.CANCELLED) "Копирование остановлено"
            else info.outputData.getString(CopyWorker.P_MESSAGE) ?: "Готово"
        } else if (info != null && vm.sawCopyRunning) {
            vm.sawCopyRunning = false
            val out = info.outputData
            vm.state.value = if (info.state == WorkInfo.State.FAILED) {
                ScreenState.Failed(source, out.getString(CopyWorker.P_MESSAGE) ?: "Копирование не удалось")
            } else {
                val stopped = info.state == WorkInfo.State.CANCELLED
                val msg = out.getString(CopyWorker.P_MESSAGE)
                ScreenState.Copied(
                    kind = source,
                    copied = out.getInt(CopyWorker.P_DONE, 0),
                    total = out.getInt(CopyWorker.P_TOTAL, 0),
                    errors = out.getInt(CopyWorker.P_ERRORS, 0),
                    note = when {
                        stopped -> "Копирование остановлено. Оставшееся скопируется в следующий раз."
                        msg != null && msg.contains("Остановлено:") -> msg.substringAfter("Остановлено: ").replaceFirstChar { it.uppercase() }
                        else -> null
                    },
                )
            }
        }
        copyRunning = running
        if (mode == Prefs.MODE_RECEIVER) render() else renderSource()
    }

    private fun render() {
        if (mode != Prefs.MODE_RECEIVER) return
        renderSegment()

        val copying = copyRunning
        segment.visibility = if (copying) View.GONE else View.VISIBLE
        btnSettings.visibility = if (copying) View.GONE else View.VISIBLE
        chipSource.visibility = if (copying) View.VISIBLE else View.GONE
        chipSource.text = Sources.from(source)
        copyBlock.visibility = if (copying) View.VISIBLE else View.GONE
        tvCopyHint.visibility = if (copying) View.VISIBLE else View.GONE
        btnStop.visibility = if (copying) View.VISIBLE else View.GONE
        btnPrimary.visibility = if (copying) View.GONE else View.VISIBLE
        btnFreeSpace.visibility = if (copying) View.GONE else View.VISIBLE

        if (copying) {
            summaryCard.visibility = View.GONE
            tvFree.visibility = View.GONE
            tvStatus.visibility = View.GONE
            btnRecheck.visibility = View.GONE
            renderProgress()
            return
        }

        val st = vm.state.value ?: ScreenState.Idle
        tvStatus.visibility = View.GONE
        tvFree.visibility = View.GONE
        btnRecheck.visibility = View.GONE
        btnPrimary.isEnabled = true
        rows.removeAllViews()
        tvCardText.visibility = View.GONE
        bigRow.visibility = View.VISIBLE

        if (source == Prefs.SRC_FILES) {
            renderFilesTab(st)
            return
        }
        btnFreeSpace.visibility = View.VISIBLE
        btnRecheck.text = "Проверить снова"

        when (st) {
            is ScreenState.Idle -> {
                summaryCard.visibility = View.GONE
                btnPrimary.text = "Найти новые"
            }
            is ScreenState.Scanning -> {
                summaryCard.visibility = View.GONE
                btnPrimary.text = "Проверяю…"
                btnPrimary.isEnabled = false
            }
            is ScreenState.Found -> {
                val r = st.result
                val n = r.newFiles.size
                summaryCard.visibility = View.VISIBLE
                tvCardLabel.text = "Новых к копированию"
                tvBig.text = formatCount(n)
                tvBigSub.text = if (n > 0) formatBytes(r.newBytes) else ""
                if (st.kind == Prefs.SRC_PHONE) {
                    rows.addRow("Фото и видео в источнике", formatCount(r.totalInSource))
                    rows.addRow("Скопировано ранее с телефона", formatCount(r.alreadyCopied))
                    st.address?.takeIf { it.isNotEmpty() }?.let { showStatus(true, "Источник на связи · ${it.substringBefore(':')}") }
                } else {
                    rows.addRow("На NAS всего", formatCount(r.totalInSource))
                    rows.addRow("Скопировано раньше", formatCount(r.alreadyCopied))
                    rows.addRow("До ${dateFmt.format(Date(Prefs.nas(this).startDate))}", formatCount(r.beforeStartDate))
                    if (r.stillUploading > 0) rows.addRow("Ещё загружаются", formatCount(r.stillUploading))
                }
                tvFree.visibility = View.VISIBLE
                val fits = r.newBytes <= st.free - (1L shl 30)
                tvFree.text = "Свободно на телефоне ${formatBytes(st.free)}" +
                    if (n == 0) "" else if (fits) " · всё поместится" else " · на всё места не хватит"
                if (n > 0) {
                    btnPrimary.text = "Копировать $n ${filesWord(n)}"
                    btnRecheck.visibility = View.VISIBLE
                } else {
                    btnPrimary.text = "Проверить снова"
                }
            }
            is ScreenState.Failed -> {
                summaryCard.visibility = View.VISIBLE
                tvCardLabel.text = "Не получилось подключиться ${Sources.to(st.kind)}"
                bigRow.visibility = View.GONE
                tvCardText.visibility = View.VISIBLE
                tvCardText.text = st.message
                if (st.kind == Prefs.SRC_PHONE) showStatus(false, "Источник не найден")
                btnPrimary.text = "Попробовать снова"
            }
            is ScreenState.Copied -> {
                summaryCard.visibility = View.VISIBLE
                tvCardLabel.text = if (st.note == null) "Готово, скопировано" else "Скопировано"
                tvBig.text = formatCount(st.copied)
                tvBigSub.text = "из ${formatCount(st.total)}"
                if (st.errors > 0) rows.addRow("Ошибок (подробности в журнале)", formatCount(st.errors))
                st.note?.let { tvCardText.visibility = View.VISIBLE; tvCardText.text = it }
                btnPrimary.text = "Найти новые"
            }
        }
    }

    /** Вкладка «Файлы»: разовое копирование любых файлов с NAS в выбранную папку телефона. */
    private fun renderFilesTab(st: ScreenState) {
        btnFreeSpace.visibility = View.GONE
        summaryCard.visibility = View.VISIBLE
        btnPrimary.text = "Выбрать на NAS"
        when (st) {
            is ScreenState.Copied -> {
                tvCardLabel.text = if (st.note == null) "Готово, скопировано" else "Скопировано"
                tvBig.text = formatCount(st.copied)
                tvBigSub.text = "из ${formatCount(st.total)}"
                if (st.errors > 0) rows.addRow("Ошибок (подробности в журнале)", formatCount(st.errors))
                st.note?.let { tvCardText.visibility = View.VISIBLE; tvCardText.text = it }
                btnRecheck.text = "Открыть папку"
                btnRecheck.visibility = if (Prefs.filesTree(this) != null) View.VISIBLE else View.GONE
            }
            is ScreenState.Failed -> {
                tvCardLabel.text = "Не получилось скопировать"
                bigRow.visibility = View.GONE
                tvCardText.visibility = View.VISIBLE
                tvCardText.text = st.message
            }
            else -> {
                tvCardLabel.text = "Файлы с NAS"
                bigRow.visibility = View.GONE
                tvCardText.visibility = View.VISIBLE
                tvCardText.text = "Выбери на NAS любые файлы и папки и скопируй их в нужную папку на телефоне. " +
                    "Папки копируются целиком, совпадающие файлы заменяются."
            }
        }
        Prefs.filesTree(this)?.let { uri ->
            val id = runCatching { android.provider.DocumentsContract.getTreeDocumentId(android.net.Uri.parse(uri)) }.getOrNull()
            id?.substringAfter(':')?.let {
                tvFree.visibility = View.VISIBLE
                tvFree.text = "Последняя папка: " + it.ifEmpty { "память телефона" }
            }
        }
    }

    private fun renderSegment() {
        fun style(tv: TextView, selected: Boolean) {
            tv.setBackgroundResource(if (selected) R.drawable.bg_segment_selected else 0)
            tv.setTextColor(color(if (selected) R.color.ink else R.color.muted_strong))
            tv.setTypeface(Typeface.DEFAULT, if (selected) Typeface.BOLD else Typeface.NORMAL)
            tv.elevation = if (selected) dp(1).toFloat() else 0f
        }
        style(segNas, source == Prefs.SRC_NAS)
        style(segPhone, source == Prefs.SRC_PHONE)
        style(segFiles, source == Prefs.SRC_FILES)
    }

    private fun showStatus(ok: Boolean, text: String) {
        tvStatus.visibility = View.VISIBLE
        tvStatus.text = text
        tvStatus.setBackgroundResource(if (ok) R.drawable.bg_status_ok else R.drawable.bg_status_bad)
        tvStatus.setTextColor(color(if (ok) R.color.success_text else R.color.danger))
        tvStatus.setCompoundDrawablesRelativeWithIntrinsicBounds(if (ok) R.drawable.dot_ok else 0, 0, 0, 0)
    }

    private fun renderProgress() {
        val p = lastWork?.progress
        val done = p?.getInt(CopyWorker.P_DONE, 0) ?: 0
        val total = p?.getInt(CopyWorker.P_TOTAL, 0) ?: 0
        val bytes = p?.getLong(CopyWorker.P_BYTES, 0) ?: 0
        val totalBytes = p?.getLong(CopyWorker.P_TOTAL_BYTES, 0) ?: 0
        val speed = p?.getLong(CopyWorker.P_SPEED, 0) ?: 0
        val file = p?.getString(CopyWorker.P_FILE) ?: ""

        val frac = if (totalBytes > 0) bytes.toFloat() / totalBytes else 0f
        ring.progress = frac
        if (total == 0) {
            tvPercent.text = "…"
            tvBytes.text = ""
            tvCopying.text = "Ищу новые файлы"
            tvFile.text = ""
            tvSpeed.text = "—"
            tvEta.text = "—"
            return
        }
        tvPercent.text = "${(frac * 100).toInt()}%"
        tvBytes.text = "${formatBytes(bytes)} из ${formatBytes(totalBytes)}"
        tvCopying.text = "Копирую ${done + 1} из $total"
        tvFile.text = file
        tvSpeed.text = if (speed > 0) "${formatBytes(speed)}/с" else "—"
        tvEta.text = if (speed > 0) "~" + formatDuration(((totalBytes - bytes).coerceAtLeast(0)) / speed) else "—"
    }

    private fun openGooglePhotos() {
        val intent = packageManager.getLaunchIntentForPackage("com.google.android.apps.photos")
        if (intent == null) {
            toast("Google Фото не установлено")
            return
        }
        // Прямой ссылки на этот раздел Google не даёт: открываем приложение и подсказываем путь.
        toast("Нажми на значок профиля вверху справа → «Освободить место на устройстве»")
        startActivity(intent)
    }

    // ===================== Источник =====================

    private fun renderSource() {
        if (mode != Prefs.MODE_SOURCE) return
        btnSettings.visibility = View.VISIBLE
        chipSource.visibility = View.GONE

        val serving = SourceService.serving.value
        if (serving != null) {
            btnServe.setBackgroundResource(R.drawable.circle_on)
            btnServe.contentDescription = "Остановить раздачу"
            tvServeButton.text = "Раздаю"
            tvServeTitle.text = "Раздача включена"
            tvServeSub.text = "Нажми на круг, чтобы остановить"
            tvAddress.text = serving
        } else {
            btnServe.setBackgroundResource(R.drawable.circle_off)
            btnServe.contentDescription = "Начать раздачу"
            tvServeButton.text = "Начать"
            tvServeTitle.text = "Раздача выключена"
            tvServeSub.text = "Нажми на круг, чтобы раздавать фото"
            tvAddress.text = Discovery.localIp(this)?.let { "$it:${SourceService.PORT}" } ?: "Нет подключения к Wi‑Fi"
        }

        renderSourceCopy()
        renderSession()

        val pass = Prefs.sourcePassword(this)
        tvPassword.text = if (pass.length == 6) pass.substring(0, 3) + " " + pass.substring(3) else pass

        val folders = Prefs.sourceFolders(this).map { it.trimEnd('/') }.sorted()
        tvFolders.text = if (folders.isEmpty()) "Не выбраны — нажми, чтобы выбрать" else folders.joinToString(", ")
    }

    /** Карточка «Активная сессия»: кто забирает фото, сколько отправлено, что идёт сейчас. */
    private fun renderSession() {
        val s = SessionTracker.session.value
        if (s == null || SourceService.serving.value == null || (s.files == 0 && s.bytes == 0L && s.current == null)) {
            sessionCard.visibility = View.GONE
            return
        }
        sessionCard.visibility = View.VISIBLE
        val active = android.os.SystemClock.elapsedRealtime() - s.lastActivity < 5000
        tvSessionTitle.text = if (active) "Активная сессия" else "Последняя сессия"
        tvSessionTitle.setCompoundDrawablesRelativeWithIntrinsicBounds(if (active) R.drawable.dot_ok else 0, 0, 0, 0)

        tvSessionTo.text = "Куда: " + listOfNotNull(s.device, s.ip).joinToString(" · ")
        val total = s.progress?.substringAfter('/')?.toIntOrNull()
        tvSessionSent.text = "Отправлено: " + (if (total != null) "${formatCount(s.files)} из ${formatCount(total)}"
            else formatCount(s.files)) + " " + filesWord(total ?: s.files) + " · " + formatBytes(s.bytes)
        tvSessionNow.visibility = if (active && s.current != null) View.VISIBLE else View.GONE
        tvSessionNow.text = "Сейчас: ${s.current}" + if (s.speed > 0) " · ${formatBytes(s.speed)}/с" else ""
    }

    override fun onPause() {
        super.onPause()
        ticker.removeCallbacks(tick)
    }

    /** Карточка копирования файлов с NAS на экране источника. */
    private fun renderSourceCopy() {
        if (copyRunning) {
            val p = lastWork?.progress
            val done = p?.getInt(CopyWorker.P_DONE, 0) ?: 0
            val total = p?.getInt(CopyWorker.P_TOTAL, 0) ?: 0
            val bytes = p?.getLong(CopyWorker.P_BYTES, 0) ?: 0
            val totalBytes = p?.getLong(CopyWorker.P_TOTAL_BYTES, 0) ?: 0
            val speed = p?.getLong(CopyWorker.P_SPEED, 0) ?: 0
            sourceCopyCard.visibility = View.VISIBLE
            sourceCopyProgress.visibility = View.VISIBLE
            sourceCopyProgress.isIndeterminate = total == 0
            sourceCopyProgress.progress = if (totalBytes > 0) (bytes * 1000 / totalBytes).toInt() else 0
            tvSourceCopyTitle.text = if (total == 0) "Копирую файлы с NAS: считаю…" else "Копирую файлы с NAS: ${done + 1} из $total"
            tvSourceCopy.text = if (total == 0) "" else buildString {
                append("${formatBytes(bytes)} из ${formatBytes(totalBytes)}")
                if (speed > 0) append(" · ${formatBytes(speed)}/с · ~${formatDuration((totalBytes - bytes).coerceAtLeast(0) / speed)}")
            }
            btnSourceCopy.text = "Остановить"
            btnSourceOpenFolder.visibility = View.GONE
        } else if (sourceCopyResult != null) {
            sourceCopyCard.visibility = View.VISIBLE
            sourceCopyProgress.visibility = View.GONE
            tvSourceCopyTitle.text = "Файлы с NAS"
            tvSourceCopy.text = sourceCopyResult
            btnSourceCopy.text = "Закрыть"
            btnSourceOpenFolder.visibility = if (Prefs.filesTree(this) != null) View.VISIBLE else View.GONE
        } else {
            sourceCopyCard.visibility = View.GONE
        }
    }

    private fun toggleServing() {
        if (SourceService.serving.value != null) {
            SourceService.stop(this)
            return
        }
        if (!MediaLibrary.hasReadAccess(this)) {
            mediaPermission.launch(MediaLibrary.readPermissions())
            return
        }
        startServing()
    }

    private fun startServing() {
        if (Prefs.sourceFolders(this).isEmpty()) {
            toast("Выбери в настройках хотя бы одну папку")
            openSettings()
            return
        }
        askNotificationPermission()
        SourceService.start(this)
    }

    // ===================== Общее =====================

    /** Раз в 6 часов тихо проверяем GitHub и показываем плашку, если есть новая версия. */
    private fun checkForUpdate() {
        val banner = findViewById<TextView>(R.id.tvUpdate)
        pendingUpdate?.let {
            if (it.versionCode > Updater.currentVersionCode(this)) { banner.visibility = View.VISIBLE; return }
        }
        banner.visibility = View.GONE
        if (!Updater.dueForCheck(this)) return
        lifecycleScope.launch {
            val u = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching { Updater.check(this@MainActivity) }.getOrNull()
            }
            pendingUpdate = u
            if (u != null) {
                banner.text = "Есть версия ${u.versionName} — обновить"
                banner.visibility = View.VISIBLE
            }
        }
    }

    private fun askNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()
}
