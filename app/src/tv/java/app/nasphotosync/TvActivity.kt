package app.nasphotosync

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.text.format.DateFormat
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import android.widget.Toast
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import app.nasphotosync.databinding.ActivityTvBinding

/** Экран телевизора: состояние приёма, код для телефона, недавние файлы. */
class TvActivity : BaseActivity() {

    private lateinit var b: ActivityTvBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // ТВ-сборку поставили на телефон: подсказываем, какой файл нужен, и ничего не запускаем.
        if (!packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)) {
            AlertDialog.Builder(this)
                .setMessage(R.string.tv_on_phone)
                .setPositiveButton(R.string.tv_on_phone_download) { _, _ ->
                    openUrl(this, "https://github.com/choise359/nas-photo-sync/releases/download/latest/SyncFile.apk")
                    finish()
                }
                .setOnCancelListener { finish() }
                .show()
            return
        }
        b = ActivityTvBinding.inflate(layoutInflater)
        setContentView(b.root)

        b.btnToggle.setOnClickListener {
            val on = !Prefs.receiveEnabled(this)
            Prefs.setReceiveEnabled(this, on)
            if (on) ReceiveService.start(this) else ReceiveService.stop(this)
            render()
        }
        b.btnNewCode.setOnClickListener {
            AlertDialog.Builder(this)
                .setMessage(R.string.tv_new_code_confirm)
                .setPositiveButton(R.string.ok) { _, _ -> Prefs.newReceiveCode(this); render() }
                .setNegativeButton(R.string.cancel, null)
                .show()
        }
        b.btnLang.setOnClickListener { Lang.choose(this) }
        b.btnLog.setOnClickListener { showTvLog() }
        b.btnGoToFiles.setOnClickListener { openFiles() }
        b.btnUpdate.setOnClickListener { downloadUpdate() }
        b.tvVersion.text = getString(R.string.tv_version, Updater.currentVersionName(this))

        ReceiveState.listening.observe(this) { render() }
        ReceiveState.transfer.observe(this) { render() }
        ReceiveState.recent.observe(this) { renderRecent() }

        // Android 9: файлы пишутся напрямую в «Загрузки», нужно разрешение на память.
        if (Build.VERSION.SDK_INT < 29 &&
            checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), 1)
        }
        ReceiveService.start(this)
        b.btnToggle.requestFocus()
        checkUpdate()
    }

    /**
     * Журнал для пульта: текст нельзя выделять (иначе стрелки двигают курсор по тексту),
     * стрелки вверх/вниз прокручивают, а внизу фокус уходит на кнопки.
     */
    private fun showTvLog() {
        val text = TextView(this).apply {
            text = AppLog.read(this@TvActivity, 300).ifEmpty { getString(R.string.log_empty) }
            textSize = 15f
            typeface = android.graphics.Typeface.MONOSPACE
            setTextColor(getColor(R.color.ink))
            setPadding(dp(24), dp(8), dp(24), dp(8))
        }
        val scroll = android.widget.ScrollView(this).apply {
            isFocusable = true
            isFocusableInTouchMode = true
            addView(text)
            // Видно, что журнал сейчас прокручивается пультом
            setOnFocusChangeListener { v, has -> v.setBackgroundColor(if (has) getColor(R.color.accent_soft) else 0) }
        }
        val d = AlertDialog.Builder(this)
            .setTitle(R.string.log)
            .setView(scroll)
            .setPositiveButton(R.string.close, null)
            .setNeutralButton(R.string.clear) { _, _ -> AppLog.clear(this) }
            .create()
        d.setOnShowListener { scroll.requestFocus() }
        d.show()
    }

    // ===================== Обновление =====================

    private var update: Updater.Update? = null
    private var downloaded: java.io.File? = null
    private var downloading = false

    private fun checkUpdate() {
        lifecycleScope.launch {
            val u = withContext(Dispatchers.IO) { runCatching { Updater.check(this@TvActivity) }.getOrNull() }
            update = u
            b.btnUpdate.isVisible = u != null
            if (u != null) b.btnUpdate.text = getString(R.string.tv_update_to, u.versionName)
        }
    }

    private fun downloadUpdate() {
        val u = update ?: return
        downloaded?.takeIf { it.exists() }?.let { f ->
            if (!ApkInstaller.install(this, f)) Toast.makeText(this, R.string.tv_update_allow, Toast.LENGTH_LONG).show()
            return
        }
        if (downloading) return
        downloading = true
        lifecycleScope.launch {
            val f = withContext(Dispatchers.IO) {
                runCatching {
                    ApkInstaller.download(this@TvActivity, u.url) { pct ->
                        runOnUiThread { b.btnUpdate.text = getString(R.string.tv_update_downloading, pct) }
                    }
                }
            }
            downloading = false
            f.onSuccess { file ->
                downloaded = file
                b.btnUpdate.text = getString(R.string.tv_update_to, u.versionName)
                if (!ApkInstaller.install(this@TvActivity, file)) {
                    Toast.makeText(this@TvActivity, R.string.tv_update_allow, Toast.LENGTH_LONG).show()
                }
            }.onFailure { e ->
                b.btnUpdate.text = getString(R.string.tv_update_to, u.versionName)
                Toast.makeText(this@TvActivity, getString(R.string.tv_update_failed, e.message ?: ""), Toast.LENGTH_LONG).show()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (!::b.isInitialized) return
        ReceiveService.start(this)
        render()
    }

    private fun render() {
        val enabled = Prefs.receiveEnabled(this)
        val address = ReceiveState.listening.value
        val t = ReceiveState.transfer.value
        b.btnToggle.setText(if (enabled) R.string.tv_turn_off else R.string.tv_turn_on)
        b.tvCode.text = Codes.pretty(Prefs.receiveCode(this))
        b.tvName.text = getString(R.string.tv_name_address, ReceiveService.deviceName(this), address ?: "—")

        val receiving = t != null
        b.tvStatus.setText(
            when {
                receiving -> R.string.tv_receiving
                address != null -> R.string.tv_ready
                else -> R.string.tv_off
            }
        )
        b.dot.setBackgroundResource(if (address != null) R.drawable.dot_ok else R.drawable.circle_off)
        b.progress.isVisible = receiving
        b.tvFile.isVisible = receiving
        b.tvFileInfo.isVisible = receiving
        val alert = SecurityAlert.text(this, SecurityAlert.RECEIVE)
        b.tvHint.isVisible = !receiving
        b.tvHint.text = alert ?: getString(R.string.tv_autostart)
        b.tvHint.setTextColor(getColor(if (alert != null) R.color.danger else R.color.muted))
        if (t != null) {
            b.progress.progress = if (t.total > 0) (t.bytes * 1000 / t.total).toInt() else 0
            b.tvFile.text = t.name
            b.tvFileInfo.text = getString(
                R.string.tv_progress_info, formatBytes(t.bytes), formatBytes(t.total),
                if (t.speed > 0) formatSpeed(t.speed) else "—", t.device,
            )
        }
    }

    /**
     * Открывает «Загрузки» в файловом менеджере телевизора. На многих ТВ его нет —
     * тогда подсказываем, где лежат файлы.
     */
    private fun openFiles() {
        // Свой экран со списком файлов: на ТВ часто нет файлового менеджера
        startActivity(android.content.Intent(this, TvFilesActivity::class.java))
    }

    @Suppress("unused")
    private fun openFilesExternal() {
        val tries = listOf(
            android.content.Intent(android.content.Intent.ACTION_VIEW).setDataAndType(
                android.provider.DocumentsContract.buildRootUri("com.android.providers.downloads.documents", "downloads"),
                android.provider.DocumentsContract.Root.MIME_TYPE_ITEM,
            ),
            android.content.Intent(android.app.DownloadManager.ACTION_VIEW_DOWNLOADS),
            android.content.Intent(android.content.Intent.ACTION_VIEW).setDataAndType(
                android.net.Uri.parse("file://" + android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS) + "/" + TvSaver.DIR),
                "resource/folder",
            ),
        )
        for (i in tries) {
            if (runCatching { startActivity(i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess) return
        }
        Toast.makeText(this, R.string.tv_saved_to, Toast.LENGTH_LONG).show()
    }

    private fun renderRecent() {
        val list = ReceiveState.recent.value.orEmpty()
        b.recent.removeAllViews()
        if (list.isEmpty()) {
            b.recent.addView(row(getString(R.string.tv_recent_empty), ""))
            return
        }
        val fmt = DateFormat.getTimeFormat(this)
        for (r in list) {
            b.recent.addView(row(r.name, getString(R.string.tv_recent_row, fmt.format(r.time), formatBytes(r.size), r.device)))
        }
    }

    private fun row(title: String, sub: String): android.view.View {
        val box = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(0, dp(8), 0, dp(8))
        }
        box.addView(TextView(this).apply {
            text = title
            textSize = 17f
            setTextColor(getColor(R.color.ink))
            isSingleLine = true
            ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
        })
        if (sub.isNotEmpty()) box.addView(TextView(this).apply {
            text = sub
            textSize = 14f
            setTextColor(getColor(R.color.muted))
        })
        return box
    }
}
