package app.nasphotosync

import android.app.DatePickerDialog
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

class SettingsActivity : AppCompatActivity() {

    private val dateFmt = SimpleDateFormat("d MMMM yyyy", Locale("ru"))

    private lateinit var etHost: EditText
    private lateinit var etFolder: EditText
    private lateinit var etUser: EditText
    private lateinit var etPassword: EditText
    private lateinit var tvDate: TextView
    private lateinit var etPhoneAddress: EditText
    private lateinit var etPhonePassword: EditText
    private lateinit var tvFind: TextView
    private lateinit var etSourcePassword: EditText
    private lateinit var foldersContainer: LinearLayout
    private lateinit var tvNoAccess: TextView
    private lateinit var btnPermission: Button
    private lateinit var receiverSettings: View
    private lateinit var sourceSettings: View

    private var nasStartDate = Prefs.startOfToday()

    private val mediaPermission =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { refreshFolders() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)

        etHost = findViewById(R.id.etHost)
        etFolder = findViewById(R.id.etFolder)
        etUser = findViewById(R.id.etUser)
        etPassword = findViewById(R.id.etPassword)
        tvDate = findViewById(R.id.tvDate)
        etPhoneAddress = findViewById(R.id.etPhoneAddress)
        etPhonePassword = findViewById(R.id.etPhonePassword)
        tvFind = findViewById(R.id.tvFind)
        etSourcePassword = findViewById(R.id.etSourcePassword)
        foldersContainer = findViewById(R.id.foldersContainer)
        tvNoAccess = findViewById(R.id.tvNoAccess)
        btnPermission = findViewById(R.id.btnPermission)
        receiverSettings = findViewById(R.id.receiverSettings)
        sourceSettings = findViewById(R.id.sourceSettings)

        findViewById<View>(R.id.btnBack).setOnClickListener { finish() }

        // ---- значения ----
        val nas = Prefs.nas(this)
        etHost.setText(nas.host)
        etFolder.setText(nas.folder)
        etUser.setText(nas.user)
        etPassword.setText(nas.password)
        nasStartDate = nas.startDate
        showDate()

        val phone = Prefs.phone(this)
        etPhoneAddress.setText(phone.address)
        etPhonePassword.setText(phone.password)
        etSourcePassword.setText(Prefs.sourcePassword(this))

        // ---- режим ----
        val rbReceiver = findViewById<RadioButton>(R.id.rbReceiver)
        val rbSource = findViewById<RadioButton>(R.id.rbSource)
        rbReceiver.text = twoLine(this, "Получатель", "Копирует фото к себе")
        rbSource.text = twoLine(this, "Источник", "Раздаёт свои фото по Wi‑Fi")
        (if (Prefs.mode(this) == Prefs.MODE_SOURCE) rbSource else rbReceiver).isChecked = true
        findViewById<RadioGroup>(R.id.rgMode).setOnCheckedChangeListener { _, id ->
            val toSource = id == R.id.rbSource
            if (!toSource && SourceService.serving.value != null) SourceService.stop(this)
            Prefs.setMode(this, if (toSource) Prefs.MODE_SOURCE else Prefs.MODE_RECEIVER)
            applyMode()
        }
        applyMode()

        // ---- получатель ----
        findViewById<View>(R.id.rowDate).setOnClickListener { pickDate() }
        findViewById<Button>(R.id.btnFind).setOnClickListener { findPhone() }

        // ---- источник ----
        btnPermission.setOnClickListener { requestMedia() }

        // ---- прочее ----
        findViewById<View>(R.id.rowLog).setOnClickListener { showLogDialog(this) }
        findViewById<TextView>(R.id.rowUpdate).setOnClickListener { checkUpdate(it as TextView) }
        findViewById<View>(R.id.rowReset).setOnClickListener { confirmReset() }

        val version = runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull() ?: ""
        findViewById<TextView>(R.id.tvVersion).text = "SyncFile $version · файлы копируются в ${Prefs.TARGET_DIR}"
    }

    override fun onResume() {
        super.onResume()
        if (Prefs.mode(this) == Prefs.MODE_SOURCE) refreshFolders()
    }

    override fun onPause() {
        super.onPause()
        save()
    }

    private fun applyMode() {
        val isSource = Prefs.mode(this) == Prefs.MODE_SOURCE
        // NAS нужен и источнику — для вкладки «Файлы». Папка с фото, дата и телефон-источник — только получателю.
        val receiverOnly = if (isSource) View.GONE else View.VISIBLE
        for (id in listOf(R.id.lblFolder, R.id.etFolder, R.id.dividerFolder, R.id.dividerDate, R.id.rowDate,
            R.id.tvPhoneTitle, R.id.phoneCard)) findViewById<View>(id).visibility = receiverOnly
        findViewById<TextView>(R.id.tvNasTitle).text = if (isSource) "NAS — для копирования файлов" else "NAS"
        sourceSettings.visibility = if (isSource) View.VISIBLE else View.GONE
        findViewById<View>(R.id.rowReset).visibility = if (isSource) View.GONE else View.VISIBLE
        findViewById<View>(R.id.dividerReset).visibility = if (isSource) View.GONE else View.VISIBLE
        if (isSource) refreshFolders()
    }

    private fun save() {
        Prefs.saveNas(
            this, NasConfig(
                host = etHost.text.toString(),
                folder = etFolder.text.toString(),
                user = etUser.text.toString(),
                password = etPassword.text.toString(),
                startDate = nasStartDate,
            )
        )
        Prefs.savePhone(this, PhoneConfig(etPhoneAddress.text.toString(), etPhonePassword.text.toString()))
        val sp = etSourcePassword.text.toString().trim()
        if (sp.isNotEmpty()) Prefs.setSourcePassword(this, sp)
    }

    private fun checkUpdate(row: TextView) {
        row.text = "Проверяю…"
        lifecycleScope.launch {
            val res = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { runCatching { Updater.check(this@SettingsActivity) } }
            res.onSuccess { u ->
                if (u == null) {
                    row.text = "Обновлений нет · версия ${Updater.currentVersionName(this@SettingsActivity)}"
                } else {
                    row.text = "Обновить до ${u.versionName}"
                    row.setTextColor(color(R.color.accent))
                    row.setOnClickListener { Updater.runUpdate(this@SettingsActivity, lifecycleScope, u) }
                    Updater.runUpdate(this@SettingsActivity, lifecycleScope, u)
                }
            }.onFailure {
                row.text = "Не удалось проверить: ${it.message ?: "нет сети"}"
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
        tvDate.text = dateFmt.format(Date(nasStartDate))
    }

    private fun findPhone() {
        tvFind.visibility = View.VISIBLE
        tvFind.text = "Ищу источник в сети…"
        lifecycleScope.launch {
            val found = Discovery.find(this@SettingsActivity)
            if (found != null) {
                etPhoneAddress.setText(found)
                Prefs.savePhoneAddress(this@SettingsActivity, found)
                tvFind.text = "Найден: $found"
            } else {
                tvFind.text = "Не найден. Включи раздачу на телефоне-источнике и проверь, что телефоны в одной Wi‑Fi сети. " +
                    "Адрес можно вписать вручную — он показан на экране источника."
            }
        }
    }

    private fun confirmReset() {
        AlertDialog.Builder(this)
            .setTitle("Забыть скопированное?")
            .setMessage(
                "Приложение забудет, какие файлы уже копировало (и с NAS, и с телефона). " +
                    "При следующей проверке они снова станут «новыми» и скопируются повторно — появятся дубликаты."
            )
            .setPositiveButton("Забыть") { _, _ ->
                SyncDb(this).use { it.clear() }
                AppLog.add(this, "Список скопированных файлов очищен")
            }
            .setNegativeButton("Отмена", null)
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
        tvNoAccess.visibility = if (hasAccess) View.GONE else View.VISIBLE
        btnPermission.visibility = if (hasAccess) View.GONE else View.VISIBLE
        foldersContainer.removeAllViews()
        if (!hasAccess) return

        val selected = Prefs.sourceFolders(this)
        val folders = runCatching { MediaLibrary.folders(this) }.getOrDefault(emptyList())
        if (folders.isEmpty()) {
            foldersContainer.addView(TextView(this).apply {
                text = "Фото и видео не найдены"
                setPadding(0, dp(14), 0, dp(14))
                setTextColor(color(R.color.muted))
            })
            return
        }
        folders.forEachIndexed { i, f ->
            if (i > 0) foldersContainer.addView(View(this).apply { setBackgroundColor(color(R.color.divider)) },
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1)))
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                minimumHeight = dp(52)
            }
            val cb = CheckBox(this).apply {
                text = f.path.trimEnd('/')
                textSize = 16f
                setTextColor(color(R.color.ink))
                isChecked = f.path in selected
                setOnCheckedChangeListener { _, checked ->
                    val s = Prefs.sourceFolders(this@SettingsActivity)
                    if (checked) s.add(f.path) else s.remove(f.path)
                    Prefs.setSourceFolders(this@SettingsActivity, s)
                }
            }
            row.addView(cb, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(TextView(this).apply {
                text = formatCount(f.count)
                textSize = 14f
                setTextColor(color(R.color.muted))
            })
            foldersContainer.addView(row)
        }
    }
}
