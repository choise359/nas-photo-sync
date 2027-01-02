package app.nasphotosync

import android.app.DatePickerDialog
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import app.nasphotosync.databinding.ActivitySettingsBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Calendar
import java.util.Date

class SettingsActivity : BaseActivity() {

    private lateinit var b: ActivitySettingsBinding
    private var shownPassword = ""
    private var nasStartDate = Prefs.startOfToday()

    private val mediaPermission =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { refreshFolders() }

    /** Разрешение на Bluetooth для удалённого включения раздачи (Android 12+). */
    private val btPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
            if (!ok) android.widget.Toast.makeText(this, R.string.bt_needed, android.widget.Toast.LENGTH_LONG).show()
            WakeBle.apply(this)
        }

    private fun needBt(perm: String) {
        if (android.os.Build.VERSION.SDK_INT >= 31 && checkSelfPermission(perm) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            btPermission.launch(perm)
        }
    }

    /** Пояснение под «Только в часы синхронизации»: какое сейчас окно. */
    private fun renderWakeWindow() {
        b.swWakeWindow.isEnabled = b.swWakeListen.isChecked
        val peer = Prefs.peerSyncMinute(this)
        b.tvWakeWindow.text = when {
            !b.swWakeWindow.isChecked -> getString(R.string.wake_window_hint)
            peer == Prefs.PEER_NO_SCHEDULE -> getString(R.string.wake_window_no_schedule)
            peer < 0 -> getString(R.string.wake_window_unknown)
            else -> WakeBle.window(this)!!.let { (a, z) ->
                getString(R.string.wake_window_known, AutoSync.timeLabel(a), AutoSync.timeLabel(z), AutoSync.timeLabel(peer))
            }
        }
    }

    /** Переключатели пробуждения по Bluetooth и ночной синхронизации. */
    private fun setupWake() {
        b.swWakeListen.isChecked = Prefs.wakeListen(this)
        b.swWakeListen.setOnCheckedChangeListener { _, on ->
            Prefs.setWakeListen(this, on)
            if (on) needBt(WakeBle.scanPermission)
            WakeBle.apply(this)
            renderWakeWindow()
        }
        b.swWakeWindow.isChecked = Prefs.wakeWindowOnly(this)
        b.swWakeWindow.setOnCheckedChangeListener { _, on ->
            Prefs.setWakeWindowOnly(this, on)
            WakeBle.apply(this)
            renderWakeWindow()
        }
        renderWakeWindow()
        b.swWakeSend.isChecked = Prefs.wakeSend(this)
        b.swWakeSend.setOnCheckedChangeListener { _, on ->
            Prefs.setWakeSend(this, on)
            if (on) needBt(WakeBle.advertisePermission)
        }
        b.swAutoSync.isChecked = Prefs.autoSync(this)
        b.rowAutoTime.isVisible = Prefs.autoSync(this)
        b.rowAutoTime.text = getString(R.string.autosync_time, AutoSync.timeLabel(Prefs.autoSyncTime(this)))
        b.swAutoSync.setOnCheckedChangeListener { _, on ->
            Prefs.setAutoSync(this, on)
            b.rowAutoTime.isVisible = on
            if (on && Prefs.wakeSend(this)) needBt(WakeBle.advertisePermission)
            AutoSync.apply(this)
        }
        b.rowAutoTime.setOnClickListener {
            val t = Prefs.autoSyncTime(this)
            android.app.TimePickerDialog(this, { _, h, m ->
                Prefs.setAutoSyncTime(this, h * 60 + m)
                b.rowAutoTime.text = getString(R.string.autosync_time, AutoSync.timeLabel(h * 60 + m))
                AutoSync.apply(this)
            }, t / 60, t % 60, true).show()
        }
        // Расписание NAS — своё, независимое
        b.swAutoSyncNas.isChecked = Prefs.autoSyncNas(this)
        b.rowAutoTimeNas.isVisible = Prefs.autoSyncNas(this)
        b.rowAutoTimeNas.text = getString(R.string.autosync_time, AutoSync.timeLabel(Prefs.autoSyncNasTime(this)))
        b.swAutoSyncNas.setOnCheckedChangeListener { _, on ->
            Prefs.setAutoSyncNas(this, on)
            b.rowAutoTimeNas.isVisible = on
            AutoSync.apply(this)
        }
        b.rowAutoTimeNas.setOnClickListener {
            val t = Prefs.autoSyncNasTime(this)
            android.app.TimePickerDialog(this, { _, h, m ->
                Prefs.setAutoSyncNasTime(this, h * 60 + m)
                b.rowAutoTimeNas.text = getString(R.string.autosync_time, AutoSync.timeLabel(h * 60 + m))
                AutoSync.apply(this)
            }, t / 60, t % 60, true).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(b.root)
        b.root.applySystemBarsPadding()
        b.btnBack.setOnClickListener { finish() }

        // ---- значения ----
        val nas = Prefs.nas(this)
        b.etHost.setText(nas.host)
        b.etFolder.setText(nas.folder)
        b.etUser.setText(nas.user)
        b.etPassword.setText(nas.password)
        nasStartDate = nas.startDate
        showDate()

        val phone = Prefs.phone(this)
        b.etPhoneAddress.setText(phone.address)
        b.etPhonePassword.setText(phone.password)
        shownPassword = Prefs.sourcePassword(this)
        b.etSourcePassword.setText(shownPassword)

        // ---- режим ----
        b.rbReceiver.text = twoLine(this, getString(R.string.mode_receiver), getString(R.string.mode_receiver_sub))
        b.rbSource.text = twoLine(this, getString(R.string.mode_source), getString(R.string.mode_source_sub))
        (if (Prefs.mode(this) == Prefs.MODE_SOURCE) b.rbSource else b.rbReceiver).isChecked = true
        b.rgMode.setOnCheckedChangeListener { _, id ->
            val toSource = id == R.id.rbSource
            if (!toSource && SourceService.serving.value != null) SourceService.stop(this)
            Prefs.setMode(this, if (toSource) Prefs.MODE_SOURCE else Prefs.MODE_RECEIVER)
            applyMode()
        }
        applyMode()

        // ---- получатель ----
        b.rowDate.setOnClickListener { pickDate() }
        b.btnFind.setOnClickListener { findPhone() }

        // ---- источник ----
        b.btnPermission.setOnClickListener { requestMedia() }

        // ---- прочее ----
        b.rowDonate.isVisible = Donations.available
        b.dividerDonate.isVisible = Donations.available
        b.rowDonate.setOnClickListener { Donations.show(this) }
        b.rowUpdate.isVisible = BuildConfig.GITHUB_UPDATES
        b.dividerUpdate.isVisible = BuildConfig.GITHUB_UPDATES
        b.rowUpdate.setOnClickListener {
            if (UpdateFlow.text(UpdateFlow.state.value) == null) checkUpdate() else UpdateFlow.tap(this)
        }
        UpdateFlow.state.observe(this) { s ->
            UpdateFlow.text(s)?.let { b.rowUpdate.text = it; b.rowUpdate.setTextColor(color(R.color.accent)) }
        }
        b.rowLang.text = getString(R.string.language_row, Lang.label(this))
        b.rowLang.setOnClickListener { save(); Lang.choose(this) }
        b.rowPaired.isVisible = !BuildConfig.IS_TV
        b.rowPaired.setOnClickListener { showPaired() }
        setupWake()
        b.rowLog.setOnClickListener { showLogDialog(this) }
        b.rowReset.setOnClickListener { confirmReset() }

        b.tvVersion.text = getString(R.string.version_footer, Updater.currentVersionName(this), Prefs.TARGET_DIR)
    }

    override fun onResume() {
        super.onResume()
        if (BuildConfig.GITHUB_UPDATES) UpdateFlow.resume(this)
        if (Prefs.mode(this) == Prefs.MODE_SOURCE) refreshFolders()
    }

    override fun onPause() {
        super.onPause()
        save()
    }

    private fun applyMode() {
        val isSource = Prefs.mode(this) == Prefs.MODE_SOURCE
        // NAS нужен и источнику — для вкладки «Файлы». Папка с фото, дата и телефон-источник — только получателю.
        for (v in listOf(b.lblFolder, b.etFolder, b.dividerFolder, b.dividerDate, b.rowDate, b.tvPhoneTitle, b.phoneCard)) {
            v.isVisible = !isSource
        }
        b.tvNasTitle.setText(if (isSource) R.string.nas_for_files else R.string.nas)
        b.sourceSettings.isVisible = isSource
        b.rowReset.isVisible = !isSource
        b.dividerReset.isVisible = !isSource
        if (isSource) refreshFolders()
    }

    private fun save() {
        Prefs.saveNas(
            this, NasConfig(
                host = b.etHost.text.toString(),
                folder = b.etFolder.text.toString(),
                user = b.etUser.text.toString(),
                password = b.etPassword.text.toString(),
                startDate = nasStartDate,
            )
        )
        Prefs.savePhone(this, PhoneConfig(b.etPhoneAddress.text.toString(), b.etPhonePassword.text.toString()))
        val sp = b.etSourcePassword.text.toString().trim()
        // Только если пароль правили здесь: иначе можно вернуть старый поверх сменённого защитой
        if (sp.isNotEmpty() && sp != shownPassword) { Prefs.setSourcePassword(this, sp); shownPassword = sp }
        // Режим мог смениться: включаем то, что нужно именно ему
        WakeBle.apply(this)
        AutoSync.apply(this)
    }

    private fun checkUpdate() {
        val row = b.rowUpdate
        row.setText(R.string.checking)
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) { runCatching { Updater.check(this@SettingsActivity) } }
            res.onSuccess { u ->
                if (u == null) {
                    row.text = getString(R.string.update_none, Updater.currentVersionName(this@SettingsActivity))
                } else {
                    UpdateFlow.found(this@SettingsActivity, u)
                }
            }.onFailure {
                row.text = getString(R.string.update_failed, it.message ?: "")
            }
        }
    }

    // ---------- получатель ----------

    private fun pickDate() {
        val cal = Calendar.getInstance().apply { timeInMillis = nasStartDate }
        DatePickerDialog(this, { _, y, m, d ->
            nasStartDate = Calendar.getInstance().apply { clear(); set(y, m, d, 0, 0, 0) }.timeInMillis
            showDate()
            save()
        }, cal.get(Calendar.YEAR), cal.get(Calendar.MONTH), cal.get(Calendar.DAY_OF_MONTH)).show()
    }

    private fun showDate() {
        b.tvDate.text = DateFormat.getDateInstance(DateFormat.LONG).format(Date(nasStartDate))
    }

    private fun findPhone() {
        b.tvFind.isVisible = true
        b.tvFind.setText(R.string.finding_source)
        lifecycleScope.launch {
            val found = Discovery.find(this@SettingsActivity, 4_000) ?: Discovery.scan(this@SettingsActivity)
            if (found != null) {
                b.etPhoneAddress.setText(found)
                Prefs.savePhoneAddress(this@SettingsActivity, found)
                b.tvFind.text = getString(R.string.found_at, found)
            } else {
                b.tvFind.setText(R.string.source_not_found_hint)
            }
        }
    }

    private fun confirmReset() {
        AlertDialog.Builder(this)
            .setTitle(R.string.reset_title)
            .setMessage(R.string.reset_text)
            .setPositiveButton(R.string.reset_confirm) { _, _ ->
                SyncDb(this).use { it.clear() }
                AppLog.add(this, getString(R.string.log_reset))
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    // ---------- источник ----------

    private fun requestMedia() {
        val prefs = getPreferences(MODE_PRIVATE)
        val askedBefore = prefs.getBoolean("askedMedia", false)
        prefs.edit().putBoolean("askedMedia", true).apply()
        // Android больше не показывает запрос после двух отказов: тогда ведём в настройки приложения.
        if (askedBefore && MediaLibrary.readPermissions().none { shouldShowRequestPermissionRationale(it) }) {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
        } else {
            mediaPermission.launch(MediaLibrary.readPermissions())
        }
    }

    private fun refreshFolders() {
        val hasAccess = MediaLibrary.hasReadAccess(this)
        b.tvNoAccess.isVisible = !hasAccess
        b.btnPermission.isVisible = !hasAccess
        val container = b.foldersContainer
        container.removeAllViews()
        if (!hasAccess) return

        val selected = Prefs.sourceFolders(this)
        val folders = runCatching { MediaLibrary.folders(this) }.getOrDefault(emptyList())
        if (folders.isEmpty()) {
            container.addView(TextView(this).apply {
                setText(R.string.no_media_found)
                setPadding(0, dp(14), 0, dp(14))
                setTextColor(color(R.color.muted))
            })
            return
        }
        folders.forEachIndexed { i, f ->
            if (i > 0) container.addView(View(this).apply { setBackgroundColor(color(R.color.divider)) },
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1)))
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(52)
            }
            row.addView(CheckBox(this).apply {
                text = f.path.trimEnd('/')
                textSize = 16f
                setTextColor(color(R.color.ink))
                isChecked = f.path in selected
                setOnCheckedChangeListener { _, checked ->
                    val s = Prefs.sourceFolders(this@SettingsActivity)
                    if (checked) s.add(f.path) else s.remove(f.path)
                    Prefs.setSourceFolders(this@SettingsActivity, s)
                }
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(TextView(this).apply {
                text = formatCount(f.count)
                textSize = 14f
                setTextColor(color(R.color.muted))
            })
            container.addView(row)
        }
    }

    /** Устройства, к которым сохранён код; любое можно забыть — тогда код спросят заново. */
    private fun showPaired() {
        val list = Prefs.knownReceivers(this).values.sortedBy { it.name.lowercase() }
        if (list.isEmpty()) {
            androidx.appcompat.app.AlertDialog.Builder(this).setTitle(R.string.paired_title)
                .setMessage(R.string.paired_empty).setPositiveButton(R.string.ok, null).show()
            return
        }
        val names = list.map { "${it.name}  ·  ${it.address.substringBefore(':')}" }.toTypedArray()
        val checked = BooleanArray(list.size)
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(R.string.paired_title)
            .setMultiChoiceItems(names, checked) { _, i, on -> checked[i] = on }
            .setPositiveButton(R.string.paired_forget) { _, _ ->
                list.forEachIndexed { i, k -> if (checked[i]) Prefs.forgetReceiver(this, k.id) }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
        android.widget.Toast.makeText(this, R.string.paired_hint, android.widget.Toast.LENGTH_LONG).show()
    }
}
