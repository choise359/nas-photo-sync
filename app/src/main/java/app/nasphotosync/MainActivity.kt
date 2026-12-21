package app.nasphotosync

import android.Manifest
import android.app.DatePickerDialog
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ProgressBar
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

    private lateinit var etHost: EditText
    private lateinit var etShare: EditText
    private lateinit var etPath: EditText
    private lateinit var etUser: EditText
    private lateinit var etPassword: EditText
    private lateinit var etDomain: EditText
    private lateinit var tvDate: TextView
    private lateinit var btnScan: Button
    private lateinit var btnCopy: Button
    private lateinit var btnStop: Button
    private lateinit var tvScan: TextView
    private lateinit var progress: ProgressBar
    private lateinit var tvProgress: TextView
    private lateinit var tvLog: TextView

    private var startDate: Long = Config.startOfToday()
    private var copyRunning = false

    private val notifPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        etHost = findViewById(R.id.etHost)
        etShare = findViewById(R.id.etShare)
        etPath = findViewById(R.id.etPath)
        etUser = findViewById(R.id.etUser)
        etPassword = findViewById(R.id.etPassword)
        etDomain = findViewById(R.id.etDomain)
        tvDate = findViewById(R.id.tvDate)
        btnScan = findViewById(R.id.btnScan)
        btnCopy = findViewById(R.id.btnCopy)
        btnStop = findViewById(R.id.btnStop)
        tvScan = findViewById(R.id.tvScan)
        progress = findViewById(R.id.progress)
        tvProgress = findViewById(R.id.tvProgress)
        tvLog = findViewById(R.id.tvLog)

        if (savedInstanceState == null) fillForm(ConfigStore.load(this))
        else startDate = savedInstanceState.getLong("startDate", startDate)
        showDate()

        findViewById<Button>(R.id.btnDate).setOnClickListener { pickDate() }

        btnScan.setOnClickListener {
            val cfg = readForm()
            cfg.validate()?.let { toast("Не заполнено: $it"); return@setOnClickListener }
            ConfigStore.save(this, cfg)
            vm.scan(cfg)
        }

        btnCopy.setOnClickListener {
            ConfigStore.save(this, readForm())
            askNotificationPermission()
            vm.invalidateScan()
            CopyWorker.start(this)
        }

        btnStop.setOnClickListener { CopyWorker.stop(this) }

        findViewById<Button>(R.id.btnClearLog).setOnClickListener {
            AppLog.clear(this); refreshLog()
        }

        findViewById<Button>(R.id.btnReset).setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("Забыть скопированное?")
                .setMessage(
                    "Приложение забудет, какие файлы уже копировало. При следующем поиске " +
                        "все файлы после выбранной даты снова станут «новыми» и скопируются " +
                        "повторно (появятся дубликаты)."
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

        vm.scanText.observe(this) { tvScan.text = it }
        vm.scanning.observe(this) { updateButtons() }
        vm.readyToCopy.observe(this) { updateButtons() }

        WorkManager.getInstance(this)
            .getWorkInfosForUniqueWorkLiveData(CopyWorker.UNIQUE)
            .observe(this) { infos -> onWorkInfo(infos.lastOrNull()) }
    }

    override fun onResume() {
        super.onResume()
        refreshLog()
    }

    override fun onPause() {
        super.onPause()
        ConfigStore.save(this, readForm())
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putLong("startDate", startDate)
    }

    private fun onWorkInfo(info: WorkInfo?) {
        copyRunning = info != null && !info.state.isFinished
        if (info == null) {
            progress.visibility = View.GONE
            tvProgress.text = ""
        } else if (copyRunning) {
            val done = info.progress.getInt(CopyWorker.P_DONE, 0)
            val total = info.progress.getInt(CopyWorker.P_TOTAL, 0)
            val file = info.progress.getString(CopyWorker.P_FILE)
            progress.visibility = View.VISIBLE
            progress.isIndeterminate = total == 0
            progress.max = maxOf(total, 1)
            progress.progress = done
            tvProgress.text = if (total == 0) "Поиск новых файлов…" else "Копирую ${done + 1} из $total: $file"
        } else {
            progress.visibility = View.GONE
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

    private fun fillForm(c: Config) {
        etHost.setText(c.host)
        etShare.setText(c.share)
        etPath.setText(c.path)
        etUser.setText(c.user)
        etPassword.setText(c.password)
        etDomain.setText(c.domain)
        startDate = c.startDate
    }

    private fun readForm() = Config(
        host = etHost.text.toString(),
        share = etShare.text.toString(),
        path = etPath.text.toString(),
        user = etUser.text.toString(),
        password = etPassword.text.toString(),
        domain = etDomain.text.toString(),
        startDate = startDate,
    )

    private fun pickDate() {
        val cal = Calendar.getInstance().apply { timeInMillis = startDate }
        DatePickerDialog(this, { _, y, m, d ->
            startDate = Calendar.getInstance().apply {
                clear(); set(y, m, d, 0, 0, 0)
            }.timeInMillis
            showDate()
            ConfigStore.save(this, readForm())
            vm.invalidateScan()
        }, cal.get(Calendar.YEAR), cal.get(Calendar.MONTH), cal.get(Calendar.DAY_OF_MONTH)).show()
    }

    private fun showDate() {
        tvDate.text = "Копировать появившиеся на NAS с: ${dateFmt.format(Date(startDate))}"
    }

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
