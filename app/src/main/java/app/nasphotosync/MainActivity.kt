package app.nasphotosync

import android.Manifest
import android.app.DatePickerDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.work.WorkInfo
import androidx.work.WorkManager
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private val vm: MainViewModel by viewModels()
    private val dateFmt = SimpleDateFormat("dd.MM.yyyy", Locale.getDefault())

    // Получатель
    private lateinit var receiverPanel: View
    private lateinit var nasPanel: View
    private lateinit var phonePanel: View
    private lateinit var etHost: EditText
    private lateinit var etFolder: EditText
    private lateinit var etUser: EditText
    private lateinit var etPassword: EditText
    private lateinit var etPhoneAddress: EditText
    private lateinit var etPhonePassword: EditText
    private lateinit var tvFind: TextView
    private lateinit var tvDate: TextView
    private lateinit var btnScan: Button
    private lateinit var btnCopy: Button
    private lateinit var btnStop: Button
    private lateinit var tvScan: TextView
    private lateinit var progress: ProgressBar
    private lateinit var tvProgress: TextView
    private lateinit var tvSpeed: TextView

    // Источник
    private lateinit var sourcePanel: View
    private lateinit var tvServe: TextView
    private lateinit var btnServe: Button
    private lateinit var etSourcePassword: EditText
    private lateinit var btnPermission: Button
    private lateinit var foldersContainer: LinearLayout

    private lateinit var tvLog: TextView

    private var nasStartDate = Prefs.startOfToday()
    private var phoneStartDate = Prefs.startOfToday()
    private var source = Prefs.SRC_NAS
    private var copyRunning = false

    private val notifPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    private val mediaPermission =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            refreshSourcePanel()
            if (!MediaLibrary.hasReadAccess(this)) {
                toast("Без доступа к фото раздавать нечего. Разреши «Все фото» в настройках приложения.")
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        bindViews()

        // ---- начальные значения ----
        val nas = Prefs.nas(this)
        etHost.setText(nas.host)
        etFolder.setText(nas.folder)
        etUser.setText(nas.user)
        etPassword.setText(nas.password)
        nasStartDate = nas.startDate

        val phone = Prefs.phone(this)
        etPhoneAddress.setText(phone.address)
        etPhonePassword.setText(phone.password)
        phoneStartDate = phone.startDate

        source = Prefs.receiverSource(this)
        findViewById<RadioButton>(if (source == Prefs.SRC_PHONE) R.id.rbPhone else R.id.rbNas).isChecked = true
        findViewById<RadioButton>(
            if (Prefs.mode(this) == Prefs.MODE_SOURCE) R.id.rbSource else R.id.rbReceiver
        ).isChecked = true

        etSourcePassword.setText(Prefs.sourcePassword(this))

        // ---- переключатели ----
        findViewById<RadioGroup>(R.id.rgMode).setOnCheckedChangeListener { _, id ->
            saveForms()
            Prefs.setMode(this, if (id == R.id.rbSource) Prefs.MODE_SOURCE else Prefs.MODE_RECEIVER)
            applyMode()
        }
        findViewById<RadioGroup>(R.id.rgSource).setOnCheckedChangeListener { _, id ->
            saveForms()
            source = if (id == R.id.rbPhone) Prefs.SRC_PHONE else Prefs.SRC_NAS
            Prefs.setReceiverSource(this, source)
            vm.invalidateScan()
            tvScan.text = ""
            applySource()
        }

        // ---- получатель ----
        findViewById<Button>(R.id.btnDate).setOnClickListener { pickDate() }
        findViewById<Button>(R.id.btnFind).setOnClickListener { saveForms(); vm.findPhone() }

        btnScan.setOnClickListener {
            saveForms()
            val err = if (source == Prefs.SRC_PHONE) Prefs.phone(this).validate() else Prefs.nas(this).validate()
            if (err != null) { toast("Не заполнено: $err"); return@setOnClickListener }
            vm.scan(source)
        }

        btnCopy.setOnClickListener {
            saveForms()
            askNotificationPermission()
            vm.invalidateScan()
            CopyWorker.start(this, source)
        }

        btnStop.setOnClickListener { CopyWorker.stop(this) }

        findViewById<Button>(R.id.btnFreeSpace).setOnClickListener { openGooglePhotos() }

        // ---- источник ----
        btnServe.setOnClickListener {
            if (SourceService.serving.value != null) {
                SourceService.stop(this)
            } else {
                saveSourcePassword()
                if (!MediaLibrary.hasReadAccess(this)) {
                    mediaPermission.launch(MediaLibrary.readPermissions()); return@setOnClickListener
                }
                if (Prefs.sourceFolders(this).isEmpty()) {
                    toast("Отметь хотя бы одну папку"); return@setOnClickListener
                }
                askNotificationPermission()
                SourceService.start(this)
            }
        }
        btnPermission.setOnClickListener {
            if (shouldOpenSettings()) {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
            } else {
                mediaPermission.launch(MediaLibrary.readPermissions())
            }
        }

        // ---- журнал ----
        findViewById<Button>(R.id.btnClearLog).setOnClickListener { AppLog.clear(this); refreshLog() }
        findViewById<Button>(R.id.btnReset).setOnClickListener { confirmReset() }

        // ---- наблюдатели ----
        vm.scanText.observe(this) { tvScan.text = it }
        vm.scanning.observe(this) { updateButtons() }
        vm.readyToCopy.observe(this) { updateButtons() }
        vm.findText.observe(this) { tvFind.text = it }
        vm.addressFound.observe(this) { a -> if (!a.isNullOrEmpty()) etPhoneAddress.setText(a) }
        SourceService.serving.observe(this) { refreshServeStatus(it); refreshLog() }
        WorkManager.getInstance(this)
            .getWorkInfosForUniqueWorkLiveData(CopyWorker.UNIQUE)
            .observe(this) { infos -> onWorkInfo(infos.lastOrNull()) }

        applyMode()
        applySource()
    }

    override fun onResume() {
        super.onResume()
        refreshLog()
        if (Prefs.mode(this) == Prefs.MODE_SOURCE) refreshSourcePanel()
    }

    override fun onPause() {
        super.onPause()
        saveForms()
    }

    private fun bindViews() {
        receiverPanel = findViewById(R.id.receiverPanel)
        nasPanel = findViewById(R.id.nasPanel)
        phonePanel = findViewById(R.id.phonePanel)
        etHost = findViewById(R.id.etHost)
        etFolder = findViewById(R.id.etFolder)
        etUser = findViewById(R.id.etUser)
        etPassword = findViewById(R.id.etPassword)
        etPhoneAddress = findViewById(R.id.etPhoneAddress)
        etPhonePassword = findViewById(R.id.etPhonePassword)
        tvFind = findViewById(R.id.tvFind)
        tvDate = findViewById(R.id.tvDate)
        btnScan = findViewById(R.id.btnScan)
        btnCopy = findViewById(R.id.btnCopy)
        btnStop = findViewById(R.id.btnStop)
        tvScan = findViewById(R.id.tvScan)
        progress = findViewById(R.id.progress)
        tvProgress = findViewById(R.id.tvProgress)
        tvSpeed = findViewById(R.id.tvSpeed)
        sourcePanel = findViewById(R.id.sourcePanel)
        tvServe = findViewById(R.id.tvServe)
        btnServe = findViewById(R.id.btnServe)
        etSourcePassword = findViewById(R.id.etSourcePassword)
        btnPermission = findViewById(R.id.btnPermission)
        foldersContainer = findViewById(R.id.foldersContainer)
        tvLog = findViewById(R.id.tvLog)
    }

    // ================= Режимы =================

    private fun applyMode() {
        val isSource = Prefs.mode(this) == Prefs.MODE_SOURCE
        receiverPanel.visibility = if (isSource) View.GONE else View.VISIBLE
        sourcePanel.visibility = if (isSource) View.VISIBLE else View.GONE
        findViewById<Button>(R.id.btnReset).visibility = if (isSource) View.GONE else View.VISIBLE
        if (isSource) refreshSourcePanel()
    }

    private fun applySource() {
        val isPhone = source == Prefs.SRC_PHONE
        nasPanel.visibility = if (isPhone) View.GONE else View.VISIBLE
        phonePanel.visibility = if (isPhone) View.VISIBLE else View.GONE
        showDate()
    }

    // ================= Получатель =================

    private fun saveForms() {
        Prefs.saveNas(
            this, NasConfig(
                host = etHost.text.toString(),
                folder = etFolder.text.toString(),
                user = etUser.text.toString(),
                password = etPassword.text.toString(),
                startDate = nasStartDate,
            )
        )
        Prefs.savePhone(
            this, PhoneConfig(
                address = etPhoneAddress.text.toString(),
                password = etPhonePassword.text.toString(),
                startDate = phoneStartDate,
            )
        )
        if (Prefs.mode(this) == Prefs.MODE_SOURCE) saveSourcePassword()
    }

    private fun onWorkInfo(info: WorkInfo?) {
        copyRunning = info != null && !info.state.isFinished
        if (info == null) {
            progress.visibility = View.GONE
            tvProgress.text = ""
            tvSpeed.text = ""
        } else if (copyRunning) {
            val p = info.progress
            val done = p.getInt(CopyWorker.P_DONE, 0)
            val total = p.getInt(CopyWorker.P_TOTAL, 0)
            val file = p.getString(CopyWorker.P_FILE) ?: ""
            val bytes = p.getLong(CopyWorker.P_BYTES, 0)
            val totalBytes = p.getLong(CopyWorker.P_TOTAL_BYTES, 0)
            val speed = p.getLong(CopyWorker.P_SPEED, 0)

            progress.visibility = View.VISIBLE
            progress.isIndeterminate = total == 0
            progress.progress = if (totalBytes > 0) (bytes * 1000 / totalBytes).toInt() else 0

            tvProgress.text = if (total == 0) "Поиск новых файлов…" else "Копирую ${done + 1} из $total: $file"
            tvSpeed.text = if (total == 0) "" else buildString {
                append("${formatBytes(bytes)} из ${formatBytes(totalBytes)}")
                if (speed > 0) {
                    append("  ·  ${formatBytes(speed)}/с")
                    val left = (totalBytes - bytes).coerceAtLeast(0)
                    append("  ·  осталось ~${formatDuration(left / speed)}")
                }
            }
        } else {
            progress.visibility = View.GONE
            tvSpeed.text = ""
            tvProgress.text = when (info.state) {
                WorkInfo.State.CANCELLED -> "Копирование остановлено"
                else -> info.outputData.getString(CopyWorker.P_MESSAGE) ?: ""
            }
            refreshLog()
        }
        updateButtons()
    }

    private fun updateButtons() {
        val scanning = vm.scanning.value == true
        btnScan.isEnabled = !scanning && !copyRunning
        btnCopy.isEnabled = !scanning && !copyRunning && vm.readyToCopy.value == true
        btnStop.visibility = if (copyRunning) View.VISIBLE else View.GONE
    }

    private fun pickDate() {
        val current = if (source == Prefs.SRC_PHONE) phoneStartDate else nasStartDate
        val cal = Calendar.getInstance().apply { timeInMillis = current }
        DatePickerDialog(this, { _, y, m, d ->
            val picked = Calendar.getInstance().apply { clear(); set(y, m, d, 0, 0, 0) }.timeInMillis
            if (source == Prefs.SRC_PHONE) phoneStartDate = picked else nasStartDate = picked
            showDate()
            saveForms()
            vm.invalidateScan()
        }, cal.get(Calendar.YEAR), cal.get(Calendar.MONTH), cal.get(Calendar.DAY_OF_MONTH)).show()
    }

    private fun showDate() {
        val isPhone = source == Prefs.SRC_PHONE
        val d = if (isPhone) phoneStartDate else nasStartDate
        val where = if (isPhone) "на Pixel 8" else "на NAS"
        tvDate.text = "Копировать появившиеся $where с: ${dateFmt.format(Date(d))}"
    }

    private fun openGooglePhotos() {
        val intent = packageManager.getLaunchIntentForPackage("com.google.android.apps.photos")
        if (intent == null) {
            toast("Google Фото не установлено")
            return
        }
        // Прямой ссылки на этот раздел Google не даёт: открываем приложение и подсказываем путь.
        Toast.makeText(
            this,
            "Нажми на значок профиля вверху справа → «Освободить место на устройстве»",
            Toast.LENGTH_LONG
        ).show()
        startActivity(intent)
    }

    private fun confirmReset() {
        AlertDialog.Builder(this)
            .setTitle("Забыть скопированное?")
            .setMessage(
                "Приложение забудет, какие файлы уже копировало (и с NAS, и с Pixel 8). " +
                    "При следующем поиске все файлы после выбранной даты снова станут «новыми» " +
                    "и скопируются повторно (появятся дубликаты)."
            )
            .setPositiveButton("Забыть") { _, _ ->
                SyncDb(this).use { it.clear() }
                AppLog.add(this, "Список скопированных файлов очищен")
                vm.invalidateScan()
                tvScan.text = ""
                refreshLog()
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    // ================= Источник =================

    private fun saveSourcePassword() {
        val p = etSourcePassword.text.toString().trim()
        if (p.isNotEmpty()) Prefs.setSourcePassword(this, p)
        else etSourcePassword.setText(Prefs.sourcePassword(this))
    }

    private fun refreshServeStatus(address: String?) {
        if (address != null) {
            tvServe.text = "● Раздача включена\n$address"
            btnServe.text = "Остановить раздачу"
        } else {
            tvServe.text = "○ Раздача выключена"
            btnServe.text = "Начать раздачу"
        }
    }

    private fun refreshSourcePanel() {
        refreshServeStatus(SourceService.serving.value)
        val hasAccess = MediaLibrary.hasReadAccess(this)
        btnPermission.visibility = if (hasAccess) View.GONE else View.VISIBLE
        foldersContainer.removeAllViews()
        if (!hasAccess) return

        val selected = Prefs.sourceFolders(this)
        val folders = try { MediaLibrary.folders(this) } catch (e: Exception) { emptyList() }
        if (folders.isEmpty()) {
            foldersContainer.addView(TextView(this).apply { text = "Фото и видео не найдены" })
            return
        }
        for (f in folders) {
            foldersContainer.addView(CheckBox(this).apply {
                text = "${f.path.trimEnd('/')}  (${f.count})"
                isChecked = f.path in selected
                setOnCheckedChangeListener { _, checked ->
                    val s = Prefs.sourceFolders(this@MainActivity)
                    if (checked) s.add(f.path) else s.remove(f.path)
                    Prefs.setSourceFolders(this@MainActivity, s)
                }
            })
        }
    }

    /** Если пользователь уже отказал дважды, Android больше не покажет запрос: ведём в настройки. */
    private fun shouldOpenSettings(): Boolean {
        val asked = getPreferences(MODE_PRIVATE).getBoolean("askedMedia", false)
        getPreferences(MODE_PRIVATE).edit().putBoolean("askedMedia", true).apply()
        return asked && MediaLibrary.readPermissions().none { shouldShowRequestPermissionRationale(it) }
    }

    // ================= Общее =================

    private fun refreshLog() {
        tvLog.text = AppLog.read(this).ifEmpty { "пусто" }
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
