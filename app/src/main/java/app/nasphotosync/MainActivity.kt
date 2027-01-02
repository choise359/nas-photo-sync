package app.nasphotosync

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import androidx.work.Data
import androidx.work.WorkInfo
import androidx.work.WorkManager
import app.nasphotosync.databinding.ActivityMainBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

class MainActivity : BaseActivity() {

    private val vm: MainViewModel by viewModels()
    private lateinit var b: ActivityMainBinding

    private var mode = Prefs.MODE_RECEIVER
    private var source = Prefs.SRC_NAS
    private var copyRunning = false
    private var lastWork: WorkInfo? = null
    private var lastProgress: androidx.work.Data? = null
    private var cameFromSettings = false
    /** Итог последнего копирования файлов в режиме источника (показываем, пока не закроют). */
    private var sourceCopyResult: String? = null

    /** Раз в 2 с перерисовываем сессию, чтобы «активная» сменилась на «последнюю». */
    private val ticker = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() {
            if (mode == Prefs.MODE_SOURCE) renderSession()
            ticker.postDelayed(this, 2000)
        }
    }

    private val notifPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    private val mediaPermission =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            if (MediaLibrary.hasReadAccess(this)) startServing() else toast(getString(R.string.toast_no_media_access))
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityMainBinding.inflate(layoutInflater)
        // Прокручивается только середина; кнопки и вкладки — закреплённая панель внизу,
        // поэтому длинные карточки (ошибка, сводка) не сталкивают их за край экрана.
        bottomBar = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(dp(20), dp(4), dp(20), dp(12))
            setBackgroundColor(color(R.color.bg))
        }
        actionsHolder = android.widget.FrameLayout(this)
        bottomBar.addView(actionsHolder)
        val screen = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setBackgroundColor(color(R.color.bg))
            addView(b.root, android.widget.LinearLayout.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            addView(bottomBar)
        }
        setContentView(screen)
        screen.applySystemBarsPadding()

        b.btnSettings.setOnClickListener { openSettings() }
        // Экраны отправки и приёма есть только в сборке для телефонов
        b.btnReceive.setOnClickListener { openPhoneScreen("ReceiveActivity") }
        b.btnSend.setOnClickListener { openPhoneScreen("SendActivity") }
        b.btnFiles.setOnClickListener { startActivity(Intent(this, BrowseActivity::class.java)) }
        b.segNas.setOnClickListener { selectSource(Prefs.SRC_NAS) }
        b.segPhone.setOnClickListener { selectSource(Prefs.SRC_PHONE) }
        b.segFiles.setOnClickListener { selectSource(Prefs.SRC_FILES) }
        b.btnPrimary.setOnClickListener { onPrimary() }
        b.btnRecheck.setOnClickListener {
            when {
                source == Prefs.SRC_FILES -> openFilesFolder(this)
                vm.state.value is ScreenState.Scanning -> vm.reset()
                else -> vm.scan(source)
            }
        }
        b.btnStop.setOnClickListener { CopyWorker.stop(this) }
        b.ringFrame.setOnClickListener { CopyWorker.stop(this) }
        b.circleMain.setOnClickListener {
            if (vm.state.value is ScreenState.Scanning && source != Prefs.SRC_FILES) vm.reset() else onPrimary()
        }
        b.rowSchedule.setOnClickListener { openSettings() }
        b.roleReceiver.setOnClickListener { askRole(Prefs.MODE_RECEIVER) }
        b.roleSource.setOnClickListener { askRole(Prefs.MODE_SOURCE) }
        b.btnFreeSpace.setOnClickListener { openGooglePhotos(this) }
        b.btnFreeSpace.tooltipText = getString(R.string.free_space_gp) // подсказка при долгом нажатии
        b.btnShowPassword.setOnClickListener { passwordShown = !passwordShown; renderPassword() }
        b.tvPassword.setOnClickListener { passwordShown = !passwordShown; renderPassword() }
        b.tvUpdate.setOnClickListener { UpdateFlow.tap(this) }
        UpdateFlow.state.observe(this) { s ->
            val text = if (BuildConfig.GITHUB_UPDATES) UpdateFlow.text(s) else null
            b.tvUpdate.isVisible = text != null
            b.tvUpdate.text = text
        }
        b.btnServe.setOnClickListener { toggleServing() }
        b.rowFolders.setOnClickListener { openSettings() }
        b.btnSourceCopy.setOnClickListener {
            if (copyRunning) CopyWorker.stop(this) else { sourceCopyResult = null; renderSource() }
        }
        b.btnSourceOpenFolder.setOnClickListener { openFilesFolder(this) }

        vm.state.observe(this) { render() }
        SourceService.serving.observe(this) { renderSource() }
        SessionTracker.session.observe(this) { if (mode == Prefs.MODE_SOURCE) renderSession() }
        WorkManager.getInstance(this)
            .getWorkInfosForUniqueWorkLiveData(CopyKeys.UNIQUE)
            .observe(this) { infos -> onWorkInfo(infos.lastOrNull()) }
    }

    override fun onResume() {
        super.onResume()
        val newSource = Prefs.receiverSource(this)
        // Вернулись из настроек: адреса и пароли могли поменяться, старая сводка уже не верна.
        if ((cameFromSettings || newSource != source) && vm.state.value !is ScreenState.Copied) vm.reset()
        cameFromSettings = false
        mode = Prefs.mode(this)
        WakeBle.apply(this)
        askBluetoothOnce()
        source = newSource
        checkForUpdate()
        ticker.removeCallbacks(tick)
        ticker.post(tick)
        applyMode()
    }

    override fun onPause() {
        super.onPause()
        passwordShown = false
        ticker.removeCallbacks(tick)
    }

    private fun applyMode() {
        val isSource = mode == Prefs.MODE_SOURCE
        b.btnFiles.isVisible = true // «С SMB» в обоих режимах
        b.receiverRoot.isVisible = !isSource
        b.sourceRoot.isVisible = isSource
        placeActions(isSource)
        renderRole()
        if (isSource) renderSource() else render()
    }

    /**
     * Кнопки «Принять / Отправить / С SMB» стоят под главным элементом экрана:
     * в режиме источника — под кругом раздачи, в режиме получателя — под кнопками копирования.
     */
    private lateinit var bottomBar: android.widget.LinearLayout
    private lateinit var actionsHolder: android.widget.FrameLayout

    /**
     * У отправителя на месте вкладок — кнопка «Пароль для получателя» той же высоты
     * (круги остаются на одном уровне). Нажатие показывает пароль во всплывающем окне.
     */
    private val tabsPlaceholder: TextView by lazy {
        TextView(this).apply {
            setBackgroundResource(R.drawable.bg_segment)
            foreground = ContextCompat.getDrawable(this@MainActivity, android.R.drawable.list_selector_background)
            gravity = android.view.Gravity.CENTER
            setText(R.string.password_for_receiver)
            setTextColor(color(R.color.ink))
            textSize = 15f
            setTypeface(typeface, Typeface.BOLD)
            val d = ContextCompat.getDrawable(this@MainActivity, R.drawable.ic_key)!!.mutate()
            d.setTint(color(R.color.ink)); d.setBounds(0, 0, dp(20), dp(20))
            setCompoundDrawablesRelative(d, null, null, null)
            compoundDrawablePadding = dp(8)
            isClickable = true
            isFocusable = true
            setOnClickListener { showPasswordDialog() }
        }
    }

    /** Всплывающее окно с паролем и адресом; пароль можно скопировать. */
    private fun showPasswordDialog() {
        val pass = Codes.pretty(Prefs.sourcePassword(this))
        val address = SourceService.serving.value
            ?: Discovery.localIp(this)?.let { "$it:${SourceService.PORT}" } ?: getString(R.string.no_wifi)
        val box = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            gravity = android.view.Gravity.CENTER_HORIZONTAL
            setPadding(dp(24), dp(8), dp(24), dp(4))
            addView(TextView(context).apply {
                text = pass
                textSize = 42f
                letterSpacing = 0.15f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(color(R.color.ink))
                setTextIsSelectable(true)
            })
            addView(TextView(context).apply {
                text = address
                textSize = 13f
                setTextColor(color(R.color.muted))
            })
        }
        android.app.AlertDialog.Builder(this)
            .setTitle(R.string.password_for_receiver)
            .setView(box)
            .setPositiveButton(R.string.close, null)
            .setNeutralButton(R.string.copy) { _, _ ->
                getSystemService(android.content.ClipboardManager::class.java)
                    ?.setPrimaryClip(android.content.ClipData.newPlainText("code", pass))
                Toast.makeText(this, R.string.copied_toast, Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    /**
     * Нижняя панель одинакова в обоих режимах: кнопки «Принять / Отправить (/ С SMB)»,
     * у получателя справа маленькая кнопка Google Фото, а под кнопками — вкладки SMB / Телефон / Файлы.
     */
    private fun placeActions(isSource: Boolean) {
        for (v in listOf(b.actionsRow, b.btnFreeSpace, b.segment, tabsPlaceholder)) (v.parent as? android.view.ViewGroup)?.removeView(v)
        if (isSource) b.sourceRoot.addView(tabsPlaceholder, 0, android.widget.LinearLayout.LayoutParams(
            android.view.ViewGroup.LayoutParams.MATCH_PARENT, dp(52)).apply { topMargin = dp(16) })
        actionsHolder.addView(b.actionsRow, android.widget.FrameLayout.LayoutParams(
            android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT))
        // У получателя справа маленькая кнопка Google Фото: сдвигаем ряд, чтобы кнопки её не накрывали
        b.actionsRow.setPaddingRelative(0, 0, if (isSource) 0 else dp(40), 0)
        if (!isSource) {
            actionsHolder.addView(b.btnFreeSpace, android.widget.FrameLayout.LayoutParams(dp(44), dp(44),
                android.view.Gravity.END or android.view.Gravity.CENTER_VERTICAL))
            // Вкладки SMB / Телефон / Файлы — наверху, над кругом
            b.receiverRoot.addView(b.segment, 0, android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT, dp(52)).apply { topMargin = dp(16) })
        }
        addLastCopyLabel(isSource)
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
            if (st.result.fitting(Storage.freeBytes()).first == 0) {
                openGooglePhotos(this)
                return
            }
            askNotificationPermission()
            ScanCache.save(this, st.kind, st.result.newFiles)
            CopyWorker.start(this, st.kind)
        } else {
            vm.scan(source)
        }
    }

    private fun onWorkInfo(info: WorkInfo?) {
        lastWork = info
        val running = info != null && !info.state.isFinished
        if (running) {
            if (!vm.sawCopyRunning) lastProgress = null
            vm.sawCopyRunning = true
            // Остановленная задача не возвращает итог: запоминаем последний прогресс.
            if (info!!.progress.keyValueMap.isNotEmpty()) lastProgress = info.progress
        } else if (info != null && vm.sawCopyRunning) {
            vm.sawCopyRunning = false
            val out = info.outputData
            if (mode == Prefs.MODE_SOURCE) {
                sourceCopyResult = if (info.state == WorkInfo.State.CANCELLED) getString(R.string.copy_stopped)
                else out.getString(CopyKeys.MESSAGE) ?: getString(R.string.done)
            } else {
                vm.state.value = if (info.state == WorkInfo.State.FAILED) {
                    ScreenState.Failed(source, out.getString(CopyKeys.MESSAGE) ?: getString(R.string.copy_failed))
                } else {
                    val res = if (info.state == WorkInfo.State.CANCELLED) lastProgress ?: out else out
                    ScreenState.Copied(
                        kind = source,
                        copied = res.getInt(if (res === out) CopyKeys.DONE else CopyKeys.COPIED, 0),
                        total = res.getInt(CopyKeys.TOTAL, 0),
                        errors = res.getInt(CopyKeys.ERRORS, 0),
                        note = when {
                            info.state == WorkInfo.State.CANCELLED -> getString(R.string.copy_stopped_note)
                            else -> out.getString(CopyKeys.STOP_REASON)?.replaceFirstChar { it.uppercase() }
                        },
                    )
                }
            }
        }
        copyRunning = running
        if (mode == Prefs.MODE_RECEIVER) render() else renderSource()
    }

    private fun render() {
        renderInner()
        renderCircle()
    }

    private fun renderInner() {
        if (mode != Prefs.MODE_RECEIVER) return
        renderSegment()

        val copying = copyRunning
        b.segment.isVisible = !copying
        b.btnSettings.isVisible = !copying
        b.btnSend.isVisible = !copying
        b.btnReceive.isVisible = !copying
        b.chipSource.isVisible = copying
        b.chipSource.text = Sources.from(source)
        b.copyBlock.isVisible = copying
        b.tvCopyHint.isVisible = copying
        // Кнопки заменены кругом: «Стоп» — нажатие на кольцо, главное действие — нажатие на круг
        b.btnStop.isVisible = false
        b.btnPrimary.isVisible = false
        b.btnFreeSpace.isVisible = !copying && source != Prefs.SRC_FILES

        renderLastCopy(source, visible = !copying)
        b.summaryCard.isVisible = false
        b.tvFree.isVisible = false
        b.tvStatus.isVisible = false
        b.btnRecheck.isVisible = false
        if (copying) {
            renderProgress(lastWork?.progress)
            return
        }

        val st = vm.state.value ?: ScreenState.Idle
        b.btnPrimary.isEnabled = true
        b.rows.removeAllViews()
        b.tvCardText.isVisible = false
        b.bigRow.isVisible = true

        if (source == Prefs.SRC_FILES) {
            renderFilesTab(st)
            return
        }
        b.btnRecheck.setText(R.string.check_again)

        when (st) {
            is ScreenState.Idle -> b.btnPrimary.setText(R.string.find_new)
            is ScreenState.Scanning -> {
                b.btnPrimary.setText(R.string.checking)
                b.btnPrimary.isEnabled = false
                // Живой прогресс проверки и кнопка отмены
                b.summaryCard.isVisible = true
                b.tvCardLabel.setText(R.string.scanning_label)
                b.tvBig.text = formatCount(st.files)
                b.tvBigSub.text = ""
                if (st.dirs > 0) b.rows.addRow(getString(R.string.row_dirs_scanned), formatCount(st.dirs))
                b.btnRecheck.setText(R.string.cancel)
                b.btnRecheck.isVisible = true
            }
            is ScreenState.Found -> renderFound(st)
            is ScreenState.Failed -> {
                showCardMessage(getString(R.string.failed_connect, Sources.to(st.kind)), st.message)
                if (st.kind == Prefs.SRC_PHONE) showStatus(false, getString(R.string.status_source_not_found))
                b.btnPrimary.setText(R.string.try_again)
            }
            is ScreenState.Copied -> {
                showCopied(st)
                b.btnPrimary.setText(R.string.find_new)
            }
        }
    }

    private fun renderFound(st: ScreenState.Found) {
        val r = st.result
        val n = r.newFiles.size
        b.summaryCard.isVisible = true
        b.tvCardLabel.setText(R.string.new_to_copy)
        b.tvBig.text = formatCount(n)
        b.tvBigSub.text = if (n > 0) formatBytes(r.newBytes) else ""
        if (st.kind == Prefs.SRC_PHONE) {
            b.rows.addRow(getString(R.string.row_in_source), formatCount(r.totalInSource))
            b.rows.addRow(getString(R.string.row_copied_from_phone), formatCount(r.alreadyCopied))
            st.address?.takeIf { it.isNotEmpty() }?.let {
                showStatus(true, getString(R.string.status_source_ok, it.substringBefore(':')))
            }
        } else {
            val date = DateFormat.getDateInstance(DateFormat.SHORT).format(Date(Prefs.nas(this).startDate))
            b.rows.addRow(getString(R.string.row_on_nas), formatCount(r.totalInSource))
            b.rows.addRow(getString(R.string.row_copied_before), formatCount(r.alreadyCopied))
            b.rows.addRow(getString(R.string.row_before_date, date), formatCount(r.beforeStartDate))
            if (r.stillUploading > 0) b.rows.addRow(getString(R.string.row_uploading), formatCount(r.stillUploading))
            if (st.skippedDirs > 0) b.rows.addRow(getString(R.string.row_dirs_skipped), formatCount(st.skippedDirs))
        }
        // Место на телефоне: сколько из найденного реально поместится (1 ГБ всегда оставляем свободным).
        val (fitCount, fitBytes) = r.fitting(st.free)
        b.tvFree.isVisible = true
        b.tvFree.setTextColor(color(R.color.muted))
        when {
            n == 0 -> {
                b.tvFree.text = getString(R.string.free_on_phone, formatBytes(st.free))
                b.btnPrimary.setText(R.string.check_again)
            }
            fitCount == n -> {
                b.tvFree.text = getString(R.string.free_on_phone, formatBytes(st.free)) + getString(R.string.free_fits)
                b.btnPrimary.text = getString(R.string.copy_n_size, qty(R.plurals.files, n), formatBytes(r.newBytes))
                b.btnRecheck.isVisible = true
            }
            fitCount > 0 -> {
                b.rows.addRow(getString(R.string.row_free), formatBytes(st.free))
                b.rows.addRow(getString(R.string.row_fits), formatBytes(fitBytes) + " · " + qty(R.plurals.files, fitCount))
                b.tvFree.setTextColor(color(R.color.danger))
                b.tvFree.text = getString(R.string.space_partial, formatBytes(fitBytes), formatBytes(r.newBytes), qty(R.plurals.files, fitCount))
                b.btnPrimary.text = getString(R.string.copy_partial, formatBytes(fitBytes), formatBytes(r.newBytes))
                b.btnRecheck.isVisible = true
            }
            else -> {
                b.rows.addRow(getString(R.string.row_free), formatBytes(st.free))
                b.tvFree.setTextColor(color(R.color.danger))
                b.tvFree.setText(R.string.space_none)
                b.btnPrimary.setText(R.string.no_space_button)
                b.btnRecheck.isVisible = true
            }
        }
    }

    /** Вкладка «Файлы»: разовое копирование любых файлов с NAS в выбранную папку телефона. */
    private fun renderFilesTab(st: ScreenState) {
        b.btnPrimary.setText(R.string.choose_on_nas)
        when (st) {
            is ScreenState.Copied -> {
                showCopied(st)
                b.btnRecheck.setText(R.string.open_folder)
                b.btnRecheck.isVisible = Prefs.filesTree(this) != null
            }
            is ScreenState.Failed -> showCardMessage(getString(R.string.failed_copy), st.message)
            else -> showCardMessage(getString(R.string.files_title), getString(R.string.files_intro))
        }
        Prefs.filesTree(this)?.let { folderLabel(this, android.net.Uri.parse(it)) }?.let {
            b.tvFree.isVisible = true
            b.tvFree.text = getString(R.string.last_folder, it)
        }
    }

    private fun showCardMessage(label: String, text: String) {
        b.summaryCard.isVisible = true
        b.tvCardLabel.text = label
        b.bigRow.isVisible = false
        b.tvCardText.isVisible = true
        b.tvCardText.text = text
    }

    private fun showCopied(st: ScreenState.Copied) {
        b.summaryCard.isVisible = true
        b.tvCardLabel.setText(if (st.note == null) R.string.copied_done else R.string.copied)
        b.tvBig.text = formatCount(st.copied)
        b.tvBigSub.text = getString(R.string.of_n, formatCount(st.total))
        if (st.errors > 0) b.rows.addRow(getString(R.string.row_errors), formatCount(st.errors))
        st.note?.let { b.tvCardText.isVisible = true; b.tvCardText.text = it }
    }

    private fun renderSegment() {
        fun style(tv: TextView, selected: Boolean) {
            tv.setBackgroundResource(if (selected) R.drawable.bg_segment_selected else 0)
            tv.setTextColor(color(if (selected) R.color.ink else R.color.muted_strong))
            tv.setTypeface(Typeface.DEFAULT, if (selected) Typeface.BOLD else Typeface.NORMAL)
            tv.elevation = if (selected) dp(1).toFloat() else 0f
        }
        style(b.segNas, source == Prefs.SRC_NAS)
        style(b.segPhone, source == Prefs.SRC_PHONE)
        style(b.segFiles, source == Prefs.SRC_FILES)
    }

    private fun showStatus(ok: Boolean, text: String) {
        b.tvStatus.isVisible = true
        b.tvStatus.text = text
        b.tvStatus.setBackgroundResource(if (ok) R.drawable.bg_status_ok else R.drawable.bg_status_bad)
        b.tvStatus.setTextColor(color(if (ok) R.color.success_text else R.color.danger))
        b.tvStatus.setCompoundDrawablesRelativeWithIntrinsicBounds(if (ok) R.drawable.dot_ok else 0, 0, 0, 0)
    }

    /** Прогресс копирования из данных WorkManager. */
    private class Progress(p: Data?) {
        val done = p?.getInt(CopyKeys.DONE, 0) ?: 0
        val total = p?.getInt(CopyKeys.TOTAL, 0) ?: 0
        val bytes = p?.getLong(CopyKeys.BYTES, 0) ?: 0
        val totalBytes = p?.getLong(CopyKeys.TOTAL_BYTES, 0) ?: 0
        val speed = p?.getLong(CopyKeys.SPEED, 0) ?: 0
        val file = p?.getString(CopyKeys.FILE) ?: ""
        val fraction get() = if (totalBytes > 0) bytes.toFloat() / totalBytes else 0f
        val eta get() = if (speed > 0) "~" + formatDuration((totalBytes - bytes).coerceAtLeast(0) / speed) else "—"
    }

    private fun renderProgress(data: Data?) {
        val p = Progress(data)
        b.ring.progress = p.fraction
        if (p.total == 0) {
            b.tvPercent.text = "…"
            b.tvBytes.text = ""
            b.tvCopying.setText(R.string.notif_scanning)
            b.tvFile.text = ""
            b.tvSpeed.text = "—"
            b.tvEta.text = "—"
            return
        }
        b.tvPercent.text = getString(R.string.percent, (p.fraction * 100).toInt())
        b.tvBytes.text = getString(R.string.bytes_of, formatBytes(p.bytes), formatBytes(p.totalBytes))
        b.tvCopying.text = getString(R.string.copying_n_of, p.done + 1, p.total)
        b.tvFile.text = p.file
        b.tvSpeed.text = if (p.speed > 0) formatSpeed(p.speed) else "—"
        b.tvEta.text = p.eta
    }

    // ===================== Источник =====================

    private fun renderSource() {
        if (mode != Prefs.MODE_SOURCE) return
        b.btnSettings.isVisible = true
        b.chipSource.isVisible = false

        val serving = SourceService.serving.value
        if (serving != null) {
            b.btnServe.setBackgroundResource(R.drawable.circle_on)
            b.btnServe.contentDescription = getString(R.string.serve_stop_desc)
            b.tvServeButton.setText(R.string.serve_on_button)
            b.tvServeTitle.setText(R.string.serve_on_title)
            b.tvServeSub.text = getString(R.string.serve_on_sub, SourceService.IDLE_AFTER_SESSION_MIN)
            b.tvAddress.text = serving
        } else {
            b.btnServe.setBackgroundResource(R.drawable.circle_off)
            b.btnServe.contentDescription = getString(R.string.serve_start_desc)
            b.tvServeButton.setText(R.string.serve_off_button)
            b.tvServeTitle.setText(R.string.serve_off_title)
            b.tvServeSub.text = SecurityAlert.text(this, SecurityAlert.SOURCE) ?: getString(R.string.serve_off_sub)
            b.tvAddress.text = Discovery.localIp(this)?.let { "$it:${SourceService.PORT}" } ?: getString(R.string.no_wifi)
        }

        renderSourceCopy()
        renderSession()

        renderPassword()

        val folders = Prefs.sourceFolders(this).map { it.trimEnd('/') }.sorted()
        b.tvFolders.text = if (folders.isEmpty()) getString(R.string.folders_none) else folders.joinToString(", ")
    }

    /** Пароль скрыт (размыт), пока не нажмёшь «Показать». При каждом открытии снова скрыт. */
    private var passwordShown = false

    private fun renderPassword() {
        val pass = Codes.pretty(Prefs.sourcePassword(this))
        b.btnShowPassword.setText(if (passwordShown) R.string.password_hide else R.string.password_show)
        if (android.os.Build.VERSION.SDK_INT >= 31) {
            b.tvPassword.text = pass
            b.tvPassword.setRenderEffect(
                if (passwordShown) null
                else android.graphics.RenderEffect.createBlurEffect(dp(14).toFloat(), dp(14).toFloat(), android.graphics.Shader.TileMode.DECAL)
            )
        } else {
            // Android 11 не умеет размывать: прячем знаками
            b.tvPassword.text = if (passwordShown) pass else "•".repeat(pass.length)
        }
    }

    // ===================== Роль и главный круг =====================

    /** Переключатель ролей в шапке: активная роль подписана и залита своим цветом. */
    private fun renderRole() {
        val src = mode == Prefs.MODE_SOURCE
        fun style(tv: TextView, active: Boolean, bg: Int, icon: Int, label: Int) {
            tv.text = if (active) getString(label) else ""
            tv.contentDescription = getString(label)
            tv.isSelected = active
            if (active) tv.setBackgroundResource(bg) else tv.background = null
            val d = ContextCompat.getDrawable(this, icon)!!.mutate()
            d.setTint(if (active) android.graphics.Color.WHITE else color(R.color.muted))
            d.setBounds(0, 0, dp(18), dp(18))
            tv.setCompoundDrawablesRelative(d, null, null, null)
            tv.compoundDrawablePadding = if (active) dp(6) else 0
        }
        style(b.roleReceiver, !src, R.drawable.bg_role_receiver, R.drawable.ic_download, R.string.role_receiver)
        style(b.roleSource, src, R.drawable.bg_role_source, R.drawable.ic_upload, R.string.role_source)
    }

    /** Смена роли с подтверждением, чтобы случайное касание ничего не переключило. */
    private fun askRole(to: String) {
        if (to == mode) return
        if (copyRunning) { Toast.makeText(this, R.string.role_busy, Toast.LENGTH_SHORT).show(); return }
        val toSource = to == Prefs.MODE_SOURCE
        android.app.AlertDialog.Builder(this)
            .setTitle(if (toSource) R.string.role_to_source_q else R.string.role_to_receiver_q)
            .setMessage(if (toSource) R.string.role_to_source_msg else R.string.role_to_receiver_msg)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.role_change) { _, _ ->
                if (!toSource && SourceService.serving.value != null) SourceService.stop(this)
                Prefs.setMode(this, to)
                mode = to
                WakeBle.apply(this)
                AutoSync.apply(this)
                vm.reset()
                applyMode()
            }
            .show()
    }

    /** Главный круг получателя: что он показывает и что сделает нажатие. */
    private fun renderCircle() {
        if (mode != Prefs.MODE_RECEIVER) return
        b.circleMain.isVisible = !copyRunning
        b.tvRecvTitle.isVisible = !copyRunning
        b.tvRecvSub.isVisible = !copyRunning
        b.rowSchedule.isVisible = !copyRunning && source != Prefs.SRC_FILES && !b.summaryCard.isVisible
        if (copyRunning) return
        renderSchedule()
        val st = vm.state.value ?: ScreenState.Idle
        fun set(bg: Int, icon: Int?, label: String, big: String? = null, small: String? = null) {
            b.circleMain.setBackgroundResource(bg)
            b.circleIcon.isVisible = icon != null
            icon?.let { b.circleIcon.setImageResource(it) }
            b.circleBig.isVisible = big != null
            b.circleBig.text = big
            b.circleSmall.isVisible = small != null
            b.circleSmall.text = small
            b.circleLabel.text = label
            b.circleMain.contentDescription = listOfNotNull(big, small, label).joinToString(" ")
        }
        val name = if (source == Prefs.SRC_PHONE) Prefs.sourceName(this) else "NAS"
        fun texts(title: String, subtitle: Int) { b.tvRecvTitle.text = title; b.tvRecvSub.setText(subtitle) }
        val idleTitle = when {
            source == Prefs.SRC_FILES -> getString(R.string.recv_title_files)
            source == Prefs.SRC_NAS -> getString(R.string.recv_title_nas)
            name != null -> getString(R.string.recv_title_phone_named, name)
            else -> getString(R.string.recv_title_phone)
        }
        when {
            source == Prefs.SRC_FILES -> texts(idleTitle, R.string.recv_sub_choose)
            st is ScreenState.Scanning -> texts(getString(R.string.recv_title_searching, name ?: getString(R.string.tab_phone)), R.string.recv_sub_cancel)
            st is ScreenState.Found -> {
                val n = st.result.newFiles.size
                val (fit, fitBytes) = st.result.fitting(st.free)
                when {
                    n == 0 -> texts(getString(R.string.recv_title_nothing), R.string.recv_sub_again)
                    fit == 0 -> texts(getString(R.string.recv_title_no_space), R.string.recv_sub_no_space)
                    else -> texts(getString(R.string.recv_title_found, qty(R.plurals.files, fit), formatBytes(fitBytes)), R.string.recv_sub_copy)
                }
            }
            st is ScreenState.Failed -> texts(getString(R.string.recv_title_failed), R.string.recv_sub_retry)
            st is ScreenState.Copied -> texts(getString(R.string.recv_title_done, qty(R.plurals.files, st.copied)), R.string.recv_sub_find)
            else -> texts(idleTitle, R.string.recv_sub_find)
        }
        when {
            source == Prefs.SRC_FILES -> set(R.drawable.circle_find, R.drawable.ic_folder, getString(R.string.circle_choose))
            st is ScreenState.Scanning -> set(R.drawable.circle_find, R.drawable.ic_search, getString(R.string.circle_searching))
            st is ScreenState.Found -> {
                val n = st.result.newFiles.size
                val fit = st.result.fitting(st.free).first
                when {
                    n == 0 -> set(R.drawable.circle_on, R.drawable.ic_check, getString(R.string.circle_nothing_new))
                    fit == 0 -> set(R.drawable.circle_off, null, getString(R.string.circle_no_space))
                    else -> set(R.drawable.circle_find, null, getString(R.string.circle_copy),
                        big = formatCount(fit), small = getString(R.string.circle_new))
                }
            }
            st is ScreenState.Failed -> set(R.drawable.circle_find, R.drawable.ic_search, getString(R.string.circle_retry))
            st is ScreenState.Copied -> set(R.drawable.circle_on, R.drawable.ic_check, getString(R.string.circle_done))
            else -> set(R.drawable.circle_find, R.drawable.ic_search, getString(R.string.circle_find))
        }
    }

    /** Карточка «По расписанию» для текущей вкладки. */
    private fun renderSchedule() {
        val (on, time) = if (source == Prefs.SRC_NAS) Prefs.autoSyncNas(this) to Prefs.autoSyncNasTime(this)
        else Prefs.autoSync(this) to Prefs.autoSyncTime(this)
        b.tvSchedule.text = if (on) getString(R.string.schedule_nightly, AutoSync.timeLabel(time)) else getString(R.string.schedule_off)
    }

    /** Строка «Последнее копирование: …» на главном экране. */
    private var tvLastCopy: TextView? = null

    private fun addLastCopyLabel(isSource: Boolean) {
        tvLastCopy?.let { (it.parent as? android.view.ViewGroup)?.removeView(it) }
        val tv = TextView(this).apply {
            setTextColor(color(R.color.muted))
            textSize = 13f
            gravity = android.view.Gravity.CENTER
            isVisible = false
        }
        val lp = android.widget.LinearLayout.LayoutParams(
            android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(10) }
        val anchor: android.view.View = if (isSource) b.tvServeSub else b.tvRecvSub
        val parent = anchor.parent as android.view.ViewGroup
        parent.addView(tv, parent.indexOfChild(anchor) + 1, lp)
        tvLastCopy = tv
    }

    private fun renderLastCopy(key: String, visible: Boolean = true) {
        val tv = tvLastCopy ?: return
        val last = Prefs.lastCopy(this, key)
        tv.isVisible = visible && last != null
        if (last == null) return
        val (at, files) = last
        tv.text = when {
            key == Prefs.LAST_SENT -> getString(R.string.last_sent, whenText(this, at), qty(R.plurals.files, files))
            files == 0 -> getString(R.string.last_check_nothing, whenText(this, at))
            else -> getString(R.string.last_copy, whenText(this, at), qty(R.plurals.files, files))
        }
    }

    /** Карточка «Активная сессия»: кто забирает фото, сколько отправлено, что идёт сейчас. */
    private fun renderSession() {
        renderLastCopy(Prefs.LAST_SENT)
        val s = SessionTracker.session.value
        if (s == null || SourceService.serving.value == null || (s.files == 0 && s.bytes == 0L && s.current == null)) {
            b.sessionCard.isVisible = false
            return
        }
        b.sessionCard.isVisible = true
        val active = SystemClock.elapsedRealtime() - s.lastActivity < 5000
        b.tvSessionTitle.setText(if (active) R.string.session_active else R.string.session_last)
        b.tvSessionTitle.setCompoundDrawablesRelativeWithIntrinsicBounds(if (active) R.drawable.dot_ok else 0, 0, 0, 0)

        b.tvSessionTo.text = getString(R.string.session_to, listOfNotNull(s.device, s.ip).joinToString(" · "))
        val total = s.progress?.substringAfter('/')?.toIntOrNull()
        val count = if (total != null) getString(R.string.n_of_files, s.files, qty(R.plurals.files, total))
        else qty(R.plurals.files, s.files)
        b.tvSessionSent.text = getString(R.string.session_sent, count, formatBytes(s.bytes))
        b.tvSessionNow.isVisible = active && s.current != null
        b.tvSessionNow.text = getString(R.string.session_now, s.current ?: "") +
            if (s.speed > 0) " · " + formatSpeed(s.speed) else ""
    }

    /** Карточка копирования файлов с NAS на экране источника. */
    private fun renderSourceCopy() {
        val card = b.sourceCopyCard
        when {
            copyRunning -> {
                val p = Progress(lastWork?.progress)
                card.isVisible = true
                b.sourceCopyProgress.isVisible = true
                b.sourceCopyProgress.isIndeterminate = p.total == 0
                b.sourceCopyProgress.progress = (p.fraction * 1000).toInt()
                b.tvSourceCopyTitle.text = if (p.total == 0) getString(R.string.source_copy_counting)
                else getString(R.string.source_copy_title, p.done + 1, p.total)
                b.tvSourceCopy.text = if (p.total == 0) "" else
                    getString(R.string.bytes_of, formatBytes(p.bytes), formatBytes(p.totalBytes)) +
                        if (p.speed > 0) " · " + formatSpeed(p.speed) + " · " + p.eta else ""
                b.btnSourceCopy.setText(R.string.action_stop)
                b.btnSourceOpenFolder.isVisible = false
            }
            sourceCopyResult != null -> {
                card.isVisible = true
                b.sourceCopyProgress.isVisible = false
                b.tvSourceCopyTitle.setText(R.string.files_title)
                b.tvSourceCopy.text = sourceCopyResult
                b.btnSourceCopy.setText(R.string.close)
                b.btnSourceOpenFolder.isVisible = Prefs.filesTree(this) != null
            }
            else -> card.isVisible = false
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
            toast(getString(R.string.toast_pick_folder))
            openSettings()
            return
        }
        askNotificationPermission()
        SourceService.start(this)
    }

    // ===================== Общее =====================

    /** Только в сборке для GitHub: раз в 6 часов проверяем новую версию и показываем плашку. */
    private fun checkForUpdate() {
        if (!BuildConfig.GITHUB_UPDATES) return
        UpdateFlow.resume(this)
        if (!Updater.dueForCheck(this)) return
        lifecycleScope.launch {
            val u = withContext(Dispatchers.IO) { runCatching { Updater.check(this@MainActivity) }.getOrNull() }
            if (u != null) UpdateFlow.found(this@MainActivity, u)
        }
    }

    private fun askNotificationPermission() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    /** Открывает экран из сборки для телефонов по имени класса. */
    private fun openPhoneScreen(name: String) {
        runCatching { startActivity(Intent().setClassName(this, MainActivity::class.java.name.substringBeforeLast('.') + "." + name)) }
            .onFailure { e ->
                val msg = getString(R.string.send_open_failed, e.message ?: e.javaClass.simpleName)
                AppLog.add(this, msg)
                android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_LONG).show()
            }
    }

    /** Разрешение на Bluetooth для удалённого включения: спрашиваем один раз, дальше — в настройках. */
    private val btPermission =
        registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) { WakeBle.apply(this) }

    private fun askBluetoothOnce() {
        if (android.os.Build.VERSION.SDK_INT < 31) return
        val perm = when {
            mode == Prefs.MODE_SOURCE && Prefs.wakeListen(this) -> WakeBle.scanPermission
            mode == Prefs.MODE_RECEIVER && Prefs.wakeSend(this) -> WakeBle.advertisePermission
            else -> return
        }
        if (checkSelfPermission(perm) == android.content.pm.PackageManager.PERMISSION_GRANTED) return
        val sp = getSharedPreferences("ui", MODE_PRIVATE)
        if (sp.getBoolean("askedBt_$perm", false)) return
        sp.edit().putBoolean("askedBt_$perm", true).apply()
        btPermission.launch(perm)
    }
}
