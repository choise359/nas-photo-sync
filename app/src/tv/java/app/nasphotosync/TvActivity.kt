package app.nasphotosync

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.text.format.DateFormat
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import app.nasphotosync.databinding.ActivityTvBinding

/** Экран телевизора: состояние приёма, код для телефона, недавние файлы. */
class TvActivity : AppCompatActivity() {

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
        b.btnLog.setOnClickListener { showLogDialog(this) }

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
        b.tvCode.text = Prefs.receiveCode(this).chunked(3).joinToString(" ")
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
        b.tvHint.isVisible = !receiving
        if (t != null) {
            b.progress.progress = if (t.total > 0) (t.bytes * 1000 / t.total).toInt() else 0
            b.tvFile.text = t.name
            b.tvFileInfo.text = getString(
                R.string.tv_progress_info, formatBytes(t.bytes), formatBytes(t.total),
                if (t.speed > 0) formatSpeed(t.speed) else "—", t.device,
            )
        }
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
