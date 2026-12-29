package app.nasphotosync

import android.content.Intent
import android.os.Bundle
import android.provider.DocumentsContract
import android.text.format.DateFormat
import android.widget.TextView
import androidx.core.view.isVisible
import app.nasphotosync.databinding.ActivityReceiveBinding

/** Телефон: приём файлов с компьютера, ТВ или другого телефона. Включается кнопкой. */
class ReceiveActivity : BaseActivity() {

    private lateinit var b: ActivityReceiveBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityReceiveBinding.inflate(layoutInflater)
        setContentView(b.root)
        b.rxRoot.applySystemBarsPadding()
        b.btnBack.setOnClickListener { finish() }
        b.btnToggle.setOnClickListener {
            if (ReceiveService.running) ReceiveService.stop(this) else ReceiveService.start(this)
        }
        b.btnOpenFolder.setOnClickListener { openDownloads() }
        ReceiveState.listening.observe(this) { render() }
        ReceiveState.transfer.observe(this) { render() }
        ReceiveState.recent.observe(this) { renderRecent() }
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 1)
        // Открыли экран — значит, хотят принимать: включаем сразу.
        // Но не после трёх неверных кодов: тогда приём включают только кнопкой.
        if (savedInstanceState == null && !ReceiveService.running && SecurityAlert.text(this, SecurityAlert.RECEIVE) == null) ReceiveService.start(this)
    }

    private fun render() {
        val address = ReceiveState.listening.value
        val t = ReceiveState.transfer.value
        val on = address != null
        b.tvStatus.setText(
            when {
                t != null -> R.string.rx_status_busy
                on -> R.string.rx_status_on
                else -> R.string.rx_status_off
            }
        )
        b.dot.setBackgroundResource(if (on) R.drawable.dot_ok else R.drawable.circle_off)
        b.codeCard.isVisible = on
        val alert = if (on) null else SecurityAlert.text(this, SecurityAlert.RECEIVE)
        b.tvAuto.isVisible = (on && t == null) || alert != null
        b.tvAuto.text = alert ?: getString(R.string.rx_autostop, ReceiveService.PHONE_IDLE_MIN)
        b.tvAuto.setTextColor(getColor(if (alert != null) R.color.danger else R.color.muted))
        b.tvCode.text = Codes.pretty(Prefs.receiveCode(this))
        b.tvName.text = getString(R.string.tv_name_address, ReceiveService.deviceName(this), address ?: "—")
        b.btnToggle.setText(if (on) R.string.rx_off else R.string.rx_on)
        b.btnToggle.setBackgroundResource(if (on) R.drawable.bg_btn_outline else R.drawable.bg_btn_primary)
        b.btnToggle.setTextColor(getColor(if (on) R.color.ink else android.R.color.white))
        val busy = t != null
        b.progress.isVisible = busy
        b.tvFile.isVisible = busy
        b.tvFileInfo.isVisible = busy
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
        val fmt = DateFormat.getTimeFormat(this)
        if (list.isEmpty()) {
            b.recent.addView(TextView(this).apply {
                text = getString(R.string.tv_recent_empty); textSize = 14f
                setTextColor(getColor(R.color.muted)); setPadding(0, dp(8), 0, dp(8))
            })
        }
        for (r in list) {
            b.recent.addView(TextView(this).apply {
                text = twoLine(this@ReceiveActivity, r.name, getString(R.string.tv_recent_row, fmt.format(r.time), formatBytes(r.size), r.device))
                textSize = 15f
                setTextColor(getColor(R.color.ink))
                setPadding(0, dp(8), 0, dp(8))
            })
        }
    }

    /** Открывает «Загрузки» в системном файловом менеджере. */
    private fun openDownloads() {
        val uri = DocumentsContract.buildRootUri("com.android.providers.downloads.documents", "downloads")
        runCatching {
            startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, DocumentsContract.Root.MIME_TYPE_ITEM)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        }.onFailure { runCatching { startActivity(Intent(android.app.DownloadManager.ACTION_VIEW_DOWNLOADS)) } }
    }
}
