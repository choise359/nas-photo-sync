package app.nasphotosync

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.viewModelScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/** Обзор NAS для режима «Файлы»: папки, галочки, выбор папки на телефоне и запуск копирования. */
class BrowseViewModel(app: Application) : AndroidViewModel(app) {

    /** Один поток для всех обращений к SMB-сессии. */
    private val smb = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private var browser: SmbBrowser? = null

    /** Текущая папка: "" — список общих папок, иначе "share/dir/…". */
    var path = ""
        private set
    val items = MutableLiveData<List<SmbBrowser.Item>>(emptyList())
    val loading = MutableLiveData(false)
    val error = MutableLiveData<String?>(null)
    /** Сервер не отдал список общих папок: предлагаем ввести имя. */
    val sharesUnavailable = MutableLiveData(false)

    /** Выбранные файлы и папки: путь → элемент. */
    val selected = LinkedHashMap<String, SmbBrowser.Item>()
    val selectionVersion = MutableLiveData(0)

    fun open(p: String) {
        path = p
        load()
    }

    fun load() {
        loading.value = true
        error.value = null
        sharesUnavailable.value = false
        val target = path
        viewModelScope.launch {
            val result = withContext(smb) {
                runCatching {
                    val b = browser ?: SmbBrowser(Prefs.nas(getApplication())).also { browser = it }
                    if (target.isEmpty()) {
                        val names = b.listShares().ifEmpty {
                            // Не удалось перечислить: хотя бы папка из настроек синхронизации
                            listOf(Prefs.nas(getApplication()).share).filter { it.isNotEmpty() && b.canOpenShare(it) }
                        }
                        names.map { SmbBrowser.Item(it, it, true, 0, 0) } to names.isEmpty()
                    } else {
                        b.list(target) to false
                    }
                }
            }
            if (target != path) return@launch
            loading.value = false
            result.onSuccess { (list, noShares) ->
                items.value = list
                sharesUnavailable.value = noShares
            }.onFailure { e ->
                runCatching { browser?.close() }
                browser = null
                items.value = emptyList()
                error.value = friendly(e)
            }
        }
    }

    /** На уровень вверх. false — уже в корне. */
    fun up(): Boolean {
        if (path.isEmpty()) return false
        open(if (path.contains('/')) path.substringBeforeLast('/') else "")
        return true
    }

    /** Выбрана ли папка выше: тогда всё внутри уже входит в выбор. */
    fun coveredByParent(p: String): Boolean = selected.keys.any { p.startsWith("$it/") }

    fun toggle(item: SmbBrowser.Item) {
        if (coveredByParent(item.path)) return
        if (selected.remove(item.path) == null) {
            // Выбрали папку: всё, что было выбрано внутри неё, уже входит в неё.
            if (item.isDir) selected.keys.removeAll { it.startsWith(item.path + "/") }
            selected[item.path] = item
        }
        selectionVersion.value = (selectionVersion.value ?: 0) + 1
    }

    /** Полный размер выбранного: папки обходим на сервере. null — отменено или ошибка. */
    fun measure(isCancelled: () -> Boolean, onDone: (Long?) -> Unit) {
        val picks = selected.values.toList()
        viewModelScope.launch {
            val total = withContext(smb) {
                runCatching {
                    val b = browser ?: SmbBrowser(Prefs.nas(getApplication())).also { browser = it }
                    var sum = 0L
                    for (p in picks) {
                        if (isCancelled()) break
                        if (p.isDir) b.walk(p.path, isCancelled) { sum += it.size } else sum += p.size
                    }
                    sum
                }.getOrNull()
            }
            onDone(if (isCancelled()) null else total)
        }
    }

    private fun friendly(e: Throwable): String {
        val msg = e.message ?: e.javaClass.simpleName
        return when {
            msg.contains("STATUS_LOGON_FAILURE") -> str(R.string.err_nas_logon_settings)
            msg.contains("STATUS_ACCESS_DENIED") -> str(R.string.err_nas_access)
            msg.contains("STATUS_BAD_NETWORK_NAME") -> str(R.string.err_nas_share_missing)
            else -> str(R.string.err_nas_connect, msg)
        }
    }

    override fun onCleared() {
        val b = browser
        browser = null
        Executors.newSingleThreadExecutor().execute { runCatching { b?.close() } }
        smb.close()
    }
}

class BrowseActivity : AppCompatActivity() {

    private val vm: BrowseViewModel by viewModels()
    private val dateFmt = SimpleDateFormat("dd.MM.yyyy", Locale.getDefault())

    private lateinit var tvTitle: TextView
    private lateinit var tvPath: TextView
    private lateinit var list: RecyclerView
    private lateinit var emptyBox: View
    private lateinit var progress: ProgressBar
    private lateinit var tvEmpty: TextView
    private lateinit var btnRetry: Button
    private lateinit var btnOpenShare: Button
    private lateinit var tvSelected: TextView
    private lateinit var tvDest: TextView
    private lateinit var btnCopy: Button
    private val adapter = Adapter()

    private var copyAfterPick = false

    private val pickFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            contentResolver.takePersistableUriPermission(
                uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
            Prefs.setFilesTree(this, uri.toString())
            showDest()
            if (copyAfterPick) startCopy()
        }
        copyAfterPick = false
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_browse)
        findViewById<View>(R.id.browseRoot).applySystemBarsPadding()
        tvTitle = findViewById(R.id.tvTitle)
        tvPath = findViewById(R.id.tvPath)
        list = findViewById(R.id.list)
        emptyBox = findViewById(R.id.emptyBox)
        progress = findViewById(R.id.progress)
        tvEmpty = findViewById(R.id.tvEmpty)
        btnRetry = findViewById(R.id.btnRetry)
        btnOpenShare = findViewById(R.id.btnOpenShare)
        tvSelected = findViewById(R.id.tvSelected)
        tvDest = findViewById(R.id.tvDest)
        btnCopy = findViewById(R.id.btnCopy)

        list.layoutManager = LinearLayoutManager(this)
        list.adapter = adapter

        findViewById<View>(R.id.btnBack).setOnClickListener { goBack() }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = goBack()
        })
        btnRetry.setOnClickListener { vm.load() }
        btnOpenShare.setOnClickListener { askShareName() }
        findViewById<View>(R.id.rowDest).setOnClickListener { pickFolder.launch(currentTree()) }
        btnCopy.setOnClickListener {
            if (currentTree() == null) {
                copyAfterPick = true
                pickFolder.launch(null)
            } else {
                startCopy()
            }
        }

        if (Prefs.nas(this).validateConnection() != null) {
            Toast.makeText(this, R.string.toast_fill_nas, Toast.LENGTH_LONG).show()
            startActivity(Intent(this, SettingsActivity::class.java))
            finish()
            return
        }

        vm.items.observe(this) { renderList() }
        vm.loading.observe(this) { renderList() }
        vm.error.observe(this) { renderList() }
        vm.sharesUnavailable.observe(this) { renderList() }
        vm.selectionVersion.observe(this) { renderSelection(); adapter.notifyDataSetChanged() }

        if (savedInstanceState == null) vm.open("")
        showDest()
    }

    private fun goBack() {
        if (!vm.up()) finish()
    }

    private fun renderList() {
        val path = vm.path
        tvTitle.text = if (path.isEmpty()) getString(R.string.tab_nas) else path.substringAfterLast('/')
        tvPath.text = if (path.isEmpty()) getString(R.string.shared_folders) else "/" + path
        tvPath.visibility = View.VISIBLE

        val loading = vm.loading.value == true
        val err = vm.error.value
        val items = vm.items.value.orEmpty()
        adapter.submit(items)

        val showBox = loading || err != null || items.isEmpty()
        emptyBox.visibility = if (showBox) View.VISIBLE else View.GONE
        progress.visibility = if (loading) View.VISIBLE else View.GONE
        btnRetry.visibility = if (!loading && err != null) View.VISIBLE else View.GONE
        btnOpenShare.visibility = if (!loading && path.isEmpty() && (vm.sharesUnavailable.value == true || err == null && items.isEmpty())) View.VISIBLE else View.GONE
        tvEmpty.text = when {
            loading -> getString(R.string.loading)
            err != null -> err
            items.isEmpty() && path.isEmpty() -> getString(R.string.no_shares)
            items.isEmpty() -> getString(R.string.folder_empty)
            else -> ""
        }
        renderSelection()
    }

    private fun renderSelection() {
        val sel = vm.selected.values
        val dirs = sel.count { it.isDir }
        val files = sel.size - dirs
        tvSelected.text = if (sel.isEmpty()) getString(R.string.pick_items) else {
            val parts = ArrayList<String>()
            if (dirs > 0) parts.add(qty(R.plurals.folders, dirs))
            if (files > 0) parts.add(qty(R.plurals.files, files))
            val bytes = sel.filter { !it.isDir }.sumOf { it.size }
            getString(R.string.selected, parts.joinToString(", ")) +
                (if (files > 0) " · " + formatBytes(bytes) + (if (dirs > 0) getString(R.string.plus_folders) else "") else "") +
                (if (bytes > Storage.freeBytes() - Storage.RESERVE) getString(R.string.selected_too_big) else "")
        }
        // Размер выбранных папок заранее неизвестен: если места не хватит, копирование остановится само.
        tvSelected.setTextColor(color(
            if (sel.filter { !it.isDir }.sumOf { it.size } > Storage.freeBytes() - Storage.RESERVE) R.color.danger else R.color.ink
        ))
        btnCopy.isEnabled = sel.isNotEmpty()
        btnCopy.text = if (sel.isEmpty()) getString(R.string.copy) else getString(R.string.copy_count, sel.size)
    }

    private fun currentTree(): Uri? {
        val s = Prefs.filesTree(this) ?: return null
        val uri = Uri.parse(s)
        val ok = contentResolver.persistedUriPermissions.any { it.uri == uri && it.isWritePermission }
        return if (ok) uri else null
    }

    private fun showDest() {
        val uri = currentTree()
        tvDest.text = getString(R.string.dest_free, if (uri == null) getString(R.string.dest_none) else getString(R.string.dest, folderLabel(this, uri)), formatBytes(Storage.freeBytes()))
    }

    /** Перед копированием считаем полный размер и предупреждаем, если места не хватит. */
    private fun startCopy() {
        if (vm.selected.isEmpty()) return
        var cancelled = false
        val wait = AlertDialog.Builder(this)
            .setMessage(R.string.measuring)
            .setNegativeButton(R.string.cancel) { _, _ -> cancelled = true }
            .setOnCancelListener { cancelled = true }
            .show()
        vm.measure({ cancelled }) { total ->
            if (cancelled || isFinishing) return@measure
            wait.dismiss()
            val free = Storage.freeBytes()
            val room = free - Storage.RESERVE
            when {
                total == null || total <= room -> launchCopy()
                room <= 0 -> AlertDialog.Builder(this)
                    .setTitle(R.string.space_files_title)
                    .setMessage(getString(R.string.space_files_none, formatBytes(total), formatBytes(free)))
                    .setPositiveButton(R.string.free_space_gp) { _, _ -> openGooglePhotos(this) }
                    .setNegativeButton(R.string.cancel, null)
                    .show()
                else -> AlertDialog.Builder(this)
                    .setTitle(R.string.space_files_title)
                    .setMessage(getString(R.string.space_files_text, formatBytes(total), formatBytes(free), formatBytes(room)))
                    .setPositiveButton(R.string.copy_anyway) { _, _ -> launchCopy() }
                    .setNegativeButton(R.string.cancel, null)
                    .show()
            }
        }
    }

    private fun launchCopy() {
        val tree = currentTree() ?: return
        val picks = vm.selected.values.map { FileCopyWorker.Pick(it.path, it.isDir, it.size) }
        if (picks.isEmpty()) return
        FileCopyWorker.start(this, picks, tree)
        // На получателе после запуска показываем вкладку «Файлы»; у источника своя карточка прогресса.
        if (Prefs.mode(this) == Prefs.MODE_RECEIVER) Prefs.setReceiverSource(this, Prefs.SRC_FILES)
        Toast.makeText(this, R.string.toast_copy_started, Toast.LENGTH_SHORT).show()
        finish()
    }

    private fun askShareName() {
        val et = EditText(this).apply {
            hint = getString(R.string.share_name_hint)
            inputType = InputType.TYPE_CLASS_TEXT
        }
        val box = LinearLayout(this).apply {
            setPadding(dp(24), dp(8), dp(24), 0)
            addView(et, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.share_name_title)
            .setView(box)
            .setPositiveButton(R.string.open) { _, _ ->
                val name = et.text.toString().trim().trim('/', '\\')
                if (name.isNotEmpty()) vm.open(name)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    // ---------------- Список ----------------

    private inner class Holder(val row: LinearLayout) : RecyclerView.ViewHolder(row) {
        val icon = ImageView(this@BrowseActivity)
        val name = TextView(this@BrowseActivity)
        val sub = TextView(this@BrowseActivity)
        val check = CheckBox(this@BrowseActivity)

        init {
            row.orientation = LinearLayout.HORIZONTAL
            row.gravity = Gravity.CENTER_VERTICAL
            row.minimumHeight = dp(60)
            row.setPadding(dp(12), dp(6), dp(4), dp(6))
            row.setBackgroundResource(R.drawable.bg_card_small)
            row.foreground = getDrawable(android.R.drawable.list_selector_background)
            row.layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { bottomMargin = dp(8) }

            row.addView(icon, LinearLayout.LayoutParams(dp(28), dp(28)))
            val texts = LinearLayout(this@BrowseActivity).apply { orientation = LinearLayout.VERTICAL }
            name.textSize = 16f
            name.setTextColor(color(R.color.ink))
            name.maxLines = 2
            sub.textSize = 13f
            sub.setTextColor(color(R.color.muted))
            texts.addView(name)
            texts.addView(sub)
            row.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(14)
            })
            row.addView(check)
        }
    }

    private inner class Adapter : RecyclerView.Adapter<Holder>() {
        private var data: List<SmbBrowser.Item> = emptyList()

        fun submit(items: List<SmbBrowser.Item>) {
            data = items
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = Holder(LinearLayout(parent.context))
        override fun getItemCount() = data.size

        override fun onBindViewHolder(h: Holder, position: Int) {
            val item = data[position]
            val isShare = vm.path.isEmpty()
            h.name.text = item.name
            h.icon.setImageResource(if (isShare) R.drawable.ic_share else if (item.isDir) R.drawable.ic_folder else R.drawable.ic_file)
            h.sub.text = when {
                isShare -> getString(R.string.shared_folder)
                item.isDir -> getString(R.string.folder)
                else -> "${formatBytes(item.size)} · ${dateFmt.format(Date(item.modified))}"
            }
            // Общие папки целиком не выбираем — только открываем.
            h.check.visibility = if (isShare) View.GONE else View.VISIBLE
            h.check.setOnCheckedChangeListener(null)
            val covered = vm.coveredByParent(item.path)
            h.check.isChecked = covered || vm.selected.containsKey(item.path)
            h.check.isEnabled = !covered
            h.check.contentDescription = getString(R.string.select_item, item.name)
            h.check.setOnCheckedChangeListener { _, _ -> vm.toggle(item) }
            h.row.setOnClickListener {
                if (item.isDir) vm.open(item.path) else if (!covered) vm.toggle(item)
            }
        }
    }
}
