package app.nasphotosync

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.InputType
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.content.IntentCompat
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import androidx.work.WorkInfo
import androidx.work.WorkManager
import app.nasphotosync.databinding.ActivitySendBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Отправка файлов на телевизор: из «Поделиться» в любом приложении или из SyncFile.
 * Телевизоры находятся сами; код с экрана ТВ вводится один раз.
 */
class SendActivity : BaseActivity() {

    private lateinit var b: ActivitySendBinding
    private var items: List<SendWorker.Item> = emptyList()
    private var searchJob: Job? = null
    private var sawRunning = false

    private val picker = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isEmpty() && items.isEmpty()) { finish(); return@registerForActivityResult }
        // Доступ к выбранным файлам сохраняем, чтобы отправка не оборвалась при выходе с экрана.
        uris.forEach { u -> runCatching { contentResolver.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION) } }
        setItems(uris)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivitySendBinding.inflate(layoutInflater)
        setContentView(b.root)
        b.sendRoot.applySystemBarsPadding()
        b.btnBack.setOnClickListener { finish() }
        b.btnSearch.setOnClickListener { search() }
        b.btnManual.setOnClickListener { askAddress() }

        // Экран открыли, когда отправка уже идёт: показываем её ход
        WorkManager.getInstance(this).getWorkInfosForUniqueWorkLiveData(SendWorker.UNIQUE)
            .observe(this) { list -> list.firstOrNull { !it.state.isFinished }?.let { onWork(it) } }

        try {
            val uris = urisFrom(intent)
            if (uris.isNotEmpty()) setItems(uris)
            else if (savedInstanceState == null && !isSending()) picker.launch(arrayOf("*/*"))
        } catch (e: Exception) {
            val msg = getString(R.string.send_open_failed, e.message ?: e.javaClass.simpleName)
            AppLog.add(this, msg)
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
            finish()
        }
    }

    private fun isSending(): Boolean =
        WorkManager.getInstance(this).getWorkInfosForUniqueWork(SendWorker.UNIQUE).get()
            .any { !it.state.isFinished }

    private fun urisFrom(i: Intent): List<Uri> = when (i.action) {
        Intent.ACTION_SEND -> listOfNotNull(IntentCompat.getParcelableExtra(i, Intent.EXTRA_STREAM, Uri::class.java))
        Intent.ACTION_SEND_MULTIPLE -> IntentCompat.getParcelableArrayListExtra(i, Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
        else -> emptyList()
    }

    private fun setItems(uris: List<Uri>) {
        items = uris.mapNotNull { u ->
            runCatching {
                contentResolver.query(u, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                    if (!c.moveToFirst()) return@use null
                    val name = c.getString(0) ?: u.lastPathSegment ?: "file"
                    var size = if (c.isNull(1)) -1L else c.getLong(1)
                    if (size < 0) size = contentResolver.openAssetFileDescriptor(u, "r")?.use { it.length } ?: -1
                    if (size < 0) null else SendWorker.Item(u.toString(), name, size)
                }
            }.getOrNull()
        }
        if (items.isEmpty()) {
            Toast.makeText(this, R.string.send_no_files, Toast.LENGTH_LONG).show()
            finish()
            return
        }
        b.tvFiles.text = getString(R.string.send_files_summary, qty(R.plurals.files_n, items.size), formatBytes(items.sumOf { it.size }))
        b.tvFileNames.text = items.joinToString(", ") { it.name }
        if (!isSending()) search()
    }

    // ===================== Поиск телевизоров =====================

    private fun search() {
        searchJob?.cancel()
        b.pickBlock.isVisible = true
        b.searching.isVisible = true
        b.tvSearch.setText(R.string.send_searching)
        b.receivers.removeAllViews()
        b.receivers.isVisible = false
        searchJob = lifecycleScope.launch {
            val found = LinkedHashMap<String, ReceiverClient.Info>()
            fun show() {
                b.receivers.removeAllViews()
                b.receivers.isVisible = found.isNotEmpty()
                for (r in found.values) addReceiverRow(r)
                if (found.isNotEmpty()) b.tvSearch.setText(R.string.send_found)
            }
            suspend fun probe(addresses: Collection<String>) = coroutineScope {
                addresses.map { a -> async(Dispatchers.IO) { ReceiverClient.info(a) } }.awaitAll()
                    .filterNotNull().forEach { found.putIfAbsent(it.id, it) }
            }
            // 1) Уже знакомые телевизоры — по последнему адресу
            probe(Prefs.knownReceivers(this@SendActivity).values.map { it.address }.filter { it.isNotEmpty() })
            show()
            // 2) Поиск через mDNS, 3) перебор своей сети
            probe(Discovery.findAll(this@SendActivity, Discovery.TYPE_RX, 2500))
            show()
            probe(Discovery.scanAll(this@SendActivity, Discovery.PORT_RX))
            show()
            b.searching.isVisible = false
            if (found.isEmpty()) b.tvSearch.setText(R.string.send_none)
        }
    }

    private fun addReceiverRow(r: ReceiverClient.Info) {
        val known = Prefs.knownReceivers(this)[r.id]
        val sub = r.address.substringBefore(':') + if (known != null) " · " + getString(R.string.send_paired) else ""
        val row = TextView(this).apply {
            text = twoLine(this@SendActivity, r.name, sub)
            textSize = 16f
            setTextColor(getColor(R.color.ink))
            setPadding(dp(18), dp(14), dp(18), dp(14))
            setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_wifi, 0, R.drawable.ic_chevron, 0)
            compoundDrawablePadding = dp(14)
            isClickable = true
            isFocusable = true
            val tv = android.util.TypedValue()
            theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)
            setBackgroundResource(tv.resourceId)
            setOnClickListener { choose(r) }
        }
        b.receivers.addView(row)
    }

    private fun askAddress() {
        val input = EditText(this).apply {
            hint = getString(R.string.send_manual_hint)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.send_manual)
            .setView(input.withMargins())
            .setPositiveButton(R.string.ok) { _, _ ->
                var a = input.text.toString().trim()
                if (a.isEmpty()) return@setPositiveButton
                if (!a.contains(':')) a += ":${Discovery.PORT_RX}"
                lifecycleScope.launch {
                    val info = withContext(Dispatchers.IO) { ReceiverClient.info(a) }
                    if (info == null) Toast.makeText(this@SendActivity, getString(R.string.send_unreachable, a), Toast.LENGTH_LONG).show()
                    else choose(info)
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun EditText.withMargins(): android.view.View =
        android.widget.FrameLayout(this@SendActivity).apply {
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(this@withMargins)
        }

    // ===================== Код и отправка =====================

    private fun choose(r: ReceiverClient.Info) {
        val known = Prefs.knownReceivers(this)[r.id]
        if (known != null) tryCode(r, known.code, askOnFail = true, saved = true) else askCode(r, null)
    }

    private fun askCode(r: ReceiverClient.Info, error: String?) {
        val input = EditText(this).apply {
            // Обычная клавиатура латиницей, без подсказок и автозамены
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            isSingleLine = true
            hint = "k7m 3xd"
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.send_code_title)
            .setMessage(error ?: getString(R.string.send_code_message))
            .setView(input.withMargins())
            .setPositiveButton(R.string.ok) { _, _ ->
                val code = Codes.normalize(input.text.toString())
                if (code.isNotEmpty()) tryCode(r, code, askOnFail = true)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /** Получатель текущей отправки: если посреди неё сменится код, спросим новый и продолжим. */
    private var target: ReceiverClient.Info? = null

    /** [saved] — пробуем сохранённый код; если он не подошёл, значит, код на устройстве сменили. */
    private fun tryCode(r: ReceiverClient.Info, code: String, askOnFail: Boolean, saved: Boolean = false) {
        lifecycleScope.launch {
            val err = withContext(Dispatchers.IO) {
                try {
                    ReceiverClient.check(r.address, code); null
                } catch (e: ReceiverClient.BadCodeException) {
                    if (saved) {
                        Prefs.forgetReceiver(this@SendActivity, r.id)
                        getString(R.string.send_code_changed)
                    } else getString(R.string.send_code_wrong)
                } catch (e: ReceiverClient.LockedException) {
                    "locked"
                } catch (e: Exception) {
                    getString(R.string.send_unreachable, e.message ?: "")
                }
            }
            when {
                err == null -> {
                    Prefs.saveKnownReceiver(this@SendActivity, Prefs.KnownReceiver(r.id, r.name, code, r.address))
                    searchJob?.cancel()
                    getSharedPreferences("send", MODE_PRIVATE).edit().putString("to", r.name).apply()
                    target = r
                    val id = SendWorker.start(this@SendActivity, items, r.address, code, r.name)
                    // Следим именно за этой отправкой: маленький файл уходит за долю секунды,
                    // и состояние «идёт отправка» можно не застать.
                    sawRunning = true
                    WorkManager.getInstance(this@SendActivity).getWorkInfoByIdLiveData(id)
                        .observe(this@SendActivity) { onWork(it) }
                }
                err == "locked" -> AlertDialog.Builder(this@SendActivity).setMessage(R.string.send_locked)
                    .setPositiveButton(R.string.ok, null).show()
                (err == getString(R.string.send_code_wrong) || err == getString(R.string.send_code_changed)) && askOnFail -> askCode(r, err)
                else -> Toast.makeText(this@SendActivity, err, Toast.LENGTH_LONG).show()
            }
        }
    }

    // ===================== Ход отправки =====================

    private fun onWork(info: WorkInfo?) {
        val running = info != null && !info.state.isFinished
        if (running) {
            sawRunning = true
            b.pickBlock.isVisible = false
            b.progressBlock.isVisible = true
            val p = info!!.progress
            val total = p.getInt(CopyKeys.TOTAL, 0)
            val bytes = p.getLong(CopyKeys.BYTES, 0)
            val totalBytes = p.getLong(CopyKeys.TOTAL_BYTES, 0)
            val speed = p.getLong(CopyKeys.SPEED, 0)
            b.tvSendTitle.text = getString(R.string.send_to, getSharedPreferences("send", MODE_PRIVATE).getString("to", null) ?: "TV")
            b.sendProgress.progress = if (totalBytes > 0) (bytes * 1000 / totalBytes).toInt() else 0
            b.tvSendFile.text = if (total > 0) "${p.getInt(CopyKeys.DONE, 0) + 1}/$total · ${p.getString(CopyKeys.FILE) ?: ""}" else ""
            b.tvSendInfo.text = if (totalBytes > 0)
                "${formatBytes(bytes)} / ${formatBytes(totalBytes)}" + if (speed > 0) " · " + formatSpeed(speed) else ""
            else ""
            b.btnBottom.isVisible = true
            b.btnBottom.setText(R.string.action_stop)
            b.btnBottom.setOnClickListener { SendWorker.stop(this) }
        } else if (sawRunning && info != null && info.outputData.getInt(SendWorker.KEY_CODE_CHANGED_AT, -1) >= 0 && target != null) {
            // Посреди отправки код на устройстве сменили: спрашиваем новый и шлём оставшиеся файлы
            val from = info.outputData.getInt(SendWorker.KEY_CODE_CHANGED_AT, 0)
            val r = target!!
            target = null
            sawRunning = false
            Prefs.forgetReceiver(this, r.id)
            items = items.drop(from)
            b.progressBlock.isVisible = false
            b.btnBottom.isVisible = false
            b.pickBlock.isVisible = true
            askCode(r, getString(R.string.send_code_changed))
        } else if (sawRunning && info != null) {
            b.pickBlock.isVisible = false
            b.progressBlock.isVisible = true
            val out = info.outputData
            b.sendProgress.progress = if (info.state == WorkInfo.State.SUCCEEDED) 1000 else b.sendProgress.progress
            b.tvSendTitle.text = if (info.state == WorkInfo.State.SUCCEEDED) {
                getString(R.string.send_done, out.getString(SendWorker.KEY_RECEIVER) ?: "TV",
                    out.getInt(CopyKeys.DONE, 0), out.getInt(CopyKeys.TOTAL, 0)) +
                    out.getInt(CopyKeys.ERRORS, 0).let { if (it > 0) getString(R.string.send_done_errors, it) else "" }
            } else getString(R.string.send_stopped)
            b.tvSendFile.text = ""
            b.tvSendInfo.text = ""
            b.btnBottom.isVisible = true
            b.btnBottom.setText(R.string.send_close)
            b.btnBottom.setOnClickListener { finish() }
        }
    }
}
